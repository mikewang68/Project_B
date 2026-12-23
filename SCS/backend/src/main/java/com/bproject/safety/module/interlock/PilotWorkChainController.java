package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.*;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.JwtVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/safety", headers = "X-SCS-Simulation-Run")
@Profile(PROFILE)
final class PilotWorkChainController {
    private final PilotWorkChains chains;
    private final JwtVerifier verifier;

    PilotWorkChainController(PilotWorkChains chains, JwtVerifier psmsPilotJwt) {
        this.chains = chains;
        this.verifier = psmsPilotJwt;
    }

    @PutMapping({"/tasks/{taskId}", "/sites/{siteId}/observations/{observation}"})
    ResponseEntity<JsonNode> put(HttpServletRequest request, @RequestBody JsonNode body) {
        return route(request, body);
    }

    @PostMapping({"/permit-requests", "/acknowledgements", "/facts/batch", "/action-events", "/reconciliations",
            "/permits/{permitId}/start", "/tasks/{taskId}/silo-switch", "/simulation/clock", "/sites/{siteId}/recoveries",
            "/sites/{siteId}/visits/{kind}/{operation}", "/sites/{siteId}/quarantine/review"})
    ResponseEntity<JsonNode> post(HttpServletRequest request, @RequestBody JsonNode body) {
        return route(request, body);
    }

    @GetMapping({"/permits/{permitId}", "/tasks/{taskId}/timeline", "/sites/{siteId}/timeline", "/simulation/state"})
    ResponseEntity<JsonNode> get(HttpServletRequest request) {
        PsmsPilotController.verifyScope(request.getParameter("project_id"), request.getParameter("region_id"),
                request.getParameter("site_id"), request.getParameter("zone_id"));
        return route(request, JsonNodeFactory.instance.objectNode());
    }

    private ResponseEntity<JsonNode> route(HttpServletRequest request, JsonNode body) {
        String source = authenticate(request.getHeader(HttpHeaders.AUTHORIZATION));
        String run = request.getHeader("X-SCS-Simulation-Run");
        String chain = request.getHeader("X-SCS-Simulation-Chain");
        if (run == null || !run.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || chain == null || !chain.matches("[GTBCS]")) {
            throw ApiException.badRequest("仿真会话或作业链编号无效");
        }
        if (!"GET".equals(request.getMethod())) {
            PsmsPilotController.verifyScope(body);
            if (!body.path("simulated").isBoolean() || !body.path("simulated").booleanValue()) {
                throw ApiException.badRequest("作业链仿真须使用模拟报文");
            }
        }
        String path = request.getRequestURI();
        if (path.equals("/api/v1/safety/facts/batch")) {
            JsonNode events = body.path("events");
            if (!events.isArray() || events.isEmpty() || events.size() > 32) throw ApiException.badRequest("仿真事实批次长度无效");
            for (JsonNode event : events) {
                if (!SITE.equals(event.path("site_id").textValue())) throw PsmsPermitService.forbidden();
            }
        }
        boolean station = path.startsWith("/api/v1/safety/sites/");
        boolean clock = path.equals("/api/v1/safety/simulation/clock");
        if ((station && !path.startsWith("/api/v1/safety/sites/" + SITE + "/"))
                || (!clock && station != chain.equals("S")) || (clock && !FACILITY.equals(source))) {
            throw PsmsPermitService.forbidden();
        }
        return chains.exchange(run, chain, request.getMethod(), path, source, body, PsmsPilotController.trace());
    }

    private String authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) throw unauthorized();
        try {
            JsonNode claims = verifier.verify(authorization.substring(7));
            String subject = claims.path("sub").asText();
            if ((!PsmsPilotController.audience(claims, "scs") && !PsmsPilotController.audience(claims, "safety"))
                    || !(PSMS.equals(subject) || FACILITY.equals(subject)
                         || (!"sim-psms".equals(subject) && subject.matches("sim-[a-z0-9-]{1,63}")))) {
                throw PsmsPermitService.forbidden();
            }
            return subject;
        } catch (JwtVerifier.InvalidTokenException e) {
            throw unauthorized();
        }
    }

    private static ApiException unauthorized() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "缺少有效的作业链仿真身份令牌");
    }
}
