package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.*;

import com.bproject.safety.common.error.ApiError;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.web.TraceIdFilter;
import com.bproject.safety.config.JwtVerifier;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.validation.Validator;
import java.io.IOException;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/safety", headers = "!X-SCS-Simulation-Run")
@Profile(PROFILE)
class PsmsPilotController {
    private final PsmsPermitService service;
    private final JwtVerifier verifier;
    private final ObjectMapper mapper;
    private final Validator validator;

    PsmsPilotController(PsmsPermitService service, JwtVerifier psmsPilotJwt, ObjectMapper mapper, Validator validator) {
        this.service = service;
        this.verifier = psmsPilotJwt;
        this.mapper = mapper;
        this.validator = validator;
    }

    @PutMapping("/tasks/{taskId}")
    ObjectNode register(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                        @PathVariable String taskId, @RequestBody JsonNode body) {
        authorize(auth, PSMS);
        verifyScope(body);
        requireInteger(body, "task_revision");
        requireTimestamp(body.path("zone_state_signal"), "requested_at");
        return service.register(identifier(taskId), decode(body, TaskInput.class), body, trace());
    }

    @PostMapping("/permit-requests")
    ObjectNode request(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                       @RequestBody JsonNode body) {
        authorize(auth, PSMS);
        verifyScope(body);
        requireInteger(body, "task_revision");
        requireTimestamp(body, "requested_time");
        return service.request(decode(body, PermitInput.class), body, trace());
    }

    @GetMapping("/permits/{permitId}")
    ObjectNode permit(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                      @PathVariable String permitId, @RequestParam("project_id") String project,
                      @RequestParam("region_id") String region, @RequestParam("site_id") String site,
                      @RequestParam(value = "zone_id", required = false) String zone) {
        authorize(auth, PSMS);
        verifyScope(project, region, site, zone);
        return service.lookupPermit(identifier(permitId), trace());
    }

    @GetMapping("/tasks/{taskId}/timeline")
    ObjectNode timeline(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                        @PathVariable String taskId, @RequestParam("project_id") String project,
                        @RequestParam("region_id") String region, @RequestParam("site_id") String site,
                        @RequestParam(value = "zone_id", required = false) String zone,
                        @RequestParam(value = "include_psms", defaultValue = "false") boolean includePsms) {
        authorize(auth, PSMS);
        verifyScope(project, region, site, zone);
        return service.timeline(identifier(taskId), trace(), includePsms);
    }

    @PostMapping("/reconciliations")
    ObjectNode reconcile(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                         @RequestBody JsonNode body) {
        authorize(auth, PSMS);
        verifyScope(body);
        requireInteger(body, "task_revision");
        if (body.hasNonNull("permit_revision")) requireInteger(body, "permit_revision");
        return service.reconcile(decode(body, ReconcileInput.class), body, trace());
    }

    @PostMapping("/acknowledgements")
    ObjectNode acknowledge(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                           @RequestBody JsonNode body) {
        authorize(auth, PSMS);
        verifyScope(body);
        requireInteger(body, "permit_revision");
        requireTimestamp(body, "received_at");
        return service.acknowledge(decode(body, AckInput.class), body, trace());
    }

    @PostMapping("/facts/batch")
    ObjectNode facts(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                     @RequestBody JsonNode body) {
        authorize(auth, FACILITY);
        verifyScope(body);
        FactsInput facts = decode(body, FactsInput.class);
        for (JsonNode event : body.path("events")) {
            requireInteger(event, "seq");
            requireTimestamp(event, "ts_event");
        }
        return service.reportFacts(facts, body, trace());
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ApiError> storeUnavailable(RuntimeException ex) {
        LoggerFactory.getLogger(PsmsPilotController.class).warn("工艺仿真联锁数据库操作失败", ex);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiError.of("INTERLOCK_UNAVAILABLE", "联锁服务暂不可用", trace(), null));
    }

    private <T> T decode(JsonNode raw, Class<T> type) {
        try {
            T value = mapper.readerFor(type).with(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                    .readValue(raw.traverse(mapper));
            var violations = validator.validate(value);
            if (!violations.isEmpty()) {
                String field = violations.iterator().next().getPropertyPath().toString();
                throw ApiException.badRequest("接口字段不合法 " + field);
            }
            return value;
        } catch (IOException e) {
            throw ApiException.badRequest("报文与接口字段类型不符");
        }
    }

    private void authorize(String authorization, String subject) {
        authorize(verifier, authorization, subject);
    }

    static JsonNode authorize(JwtVerifier verifier, String authorization, String subject) {
        if (authorization == null || !authorization.startsWith("Bearer ")) throw unauthorized();
        JsonNode claims;
        try {
            claims = verifier.verify(authorization.substring(7));
        } catch (JwtVerifier.InvalidTokenException e) {
            throw unauthorized();
        }
        if (!subject.equals(claims.path("sub").asText()) || (!audience(claims, "scs") && !audience(claims, "safety"))) {
            throw PsmsPermitService.forbidden();
        }
        return claims;
    }

    static boolean audience(JsonNode claims, String expected) {
        JsonNode aud = claims.path("aud");
        if (expected.equals(aud.asText())) return true;
        if (aud.isArray()) {
            for (JsonNode element : aud) if (expected.equals(element.asText())) return true;
        }
        return false;
    }

    static void verifyScope(JsonNode body) {
        verifyScope(body.path("project_id").textValue(), body.path("region_id").textValue(), body.path("site_id").textValue(),
                body.path("zone_id").textValue());
        if (body.has("zone_id") && !body.path("zone_id").isTextual()) throw ApiException.badRequest("作业区编码须为字符串");
    }

    static void verifyScope(String project, String region, String site, String zone) {
        if (project == null || project.isBlank() || region == null || region.isBlank() || site == null || site.isBlank()) {
            throw ApiException.badRequest("须提供项目、区域和场站编码");
        }
        if (!PROJECT.equals(project) || !REGION.equals(region) || !SITE.equals(site) || (zone != null && !ZONE.equals(zone))) {
            throw PsmsPermitService.forbidden();
        }
    }

    private static void requireInteger(JsonNode body, String key) {
        if (!body.path(key).isIntegralNumber()) throw ApiException.badRequest("接口字段须为整数 " + key);
    }

    private static void requireTimestamp(JsonNode body, String key) {
        if (!body.path(key).isTextual()) throw ApiException.badRequest("接口字段须为 RFC 3339 时间字符串 " + key);
    }

    private static String identifier(String id) {
        if (id.isBlank() || id.length() > 128) throw ApiException.badRequest("标识长度超出允许范围");
        return id;
    }

    private static ApiException unauthorized() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "缺少有效的服务身份令牌");
    }

    static String trace() { return MDC.get(TraceIdFilter.MDC_KEY); }
}
