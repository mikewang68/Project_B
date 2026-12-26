package com.bproject.ehm.processflow.adapter.in.web;

import com.bproject.ehm.platform.audit.adapter.in.web.IamAuditIdentityFilter;
import com.bproject.ehm.platform.security.EhmOperationIdentity;
import com.bproject.ehm.platform.security.EhmSsoSessions;
import com.bproject.ehm.processflow.application.ProcessCheck.*;
import com.bproject.ehm.processflow.application.ProcessCheckService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Set;

@RestController
@Profile("server")
@ConditionalOnProperty(name = "ehm.process-check.enabled", havingValue = "true")
@RequestMapping("/api/ehm/v1/process-checks")
public class ProcessCheckController {
    private static final Set<String> FIELDS =
            Set.of("requestId", "line", "node", "taskRef", "assetCode", "vehicleRef", "inspection", "observedAt", "note");
    private final ProcessCheckService service;
    private final ObjectMapper json;

    public ProcessCheckController(ProcessCheckService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @GetMapping
    public ResponseEntity<List<Result>> history(@RequestParam Line line, @RequestParam String taskRef,
                                @RequestParam(defaultValue = "30") int limit, HttpServletRequest request) {
        requireScopedIdentity(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.recent(line, taskRef, limit));
    }

    @PostMapping
    public ResponseEntity<Result> record(@RequestBody JsonNode body, HttpServletRequest request) {
        requireScopedIdentity(request);
        String actor = EhmOperationIdentity.require(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.record(command(body), actor));
    }

    private Submission command(JsonNode body) {
        if (!body.isObject()) throw invalid();
        var fields = body.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if (!FIELDS.contains(field.getKey()) || !(field.getValue().isNull() || field.getValue().isTextual()))
                throw invalid();
        }
        try { return json.treeToValue(body, Submission.class); }
        catch (JsonProcessingException ex) { throw invalid(); }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求包含未知字段，或字段格式不正确");
    }

    private static void requireScopedIdentity(HttpServletRequest request) {
        var actor = IamAuditIdentityFilter.actor(request);
        if (actor == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        if (actor instanceof EhmSsoSessions.Actor sso && sso.context() == null)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "工艺记录需要经过验证的单区域 IAM 作用域");
    }
}
