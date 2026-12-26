package com.bproject.ehm.health.adapter.in.web;

import com.bproject.ehm.health.application.DeviceAiAnalysisService;
import com.bproject.ehm.health.application.DeviceAiAnalysisService.*;
import com.bproject.ehm.platform.audit.adapter.in.web.IamAuditIdentityFilter;
import com.bproject.ehm.platform.security.EhmOperationIdentity;
import com.bproject.ehm.platform.security.EhmSsoSessions;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("server")
@RequestMapping("/api/ehm/v1/devices/{code}")
public class DeviceAiAnalysisController {
    private final DeviceAiAnalysisService service;

    public DeviceAiAnalysisController(DeviceAiAnalysisService service) {
        this.service = service;
    }

    @PostMapping("/ai-health")
    public ResponseEntity<Result> health(@PathVariable("code") String code, HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.health(code, access(request)));
    }

    @PostMapping("/ai-diagnosis")
    public ResponseEntity<Result> diagnosis(@PathVariable("code") String code, @RequestBody Request body,
                                            HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.diagnosis(code, body, access(request)));
    }

    private Access access(HttpServletRequest request) {
        EhmOperationIdentity.require(request);
        var principal = IamAuditIdentityFilter.actor(request);
        if (principal instanceof EhmSsoSessions.Actor actor) {
            if (actor.context() == null)
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,"设备辅助分析需要经过验证的单区域 IAM 作用域");
            return Access.iam(actor);
        }
        return Access.local();
    }
}
