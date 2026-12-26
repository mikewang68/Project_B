package com.bproject.ehm.caseflow.adapter.in.web;

import com.bproject.ehm.caseflow.application.CaseAiAnalysisService;
import com.bproject.ehm.platform.audit.adapter.in.web.IamAuditIdentityFilter;
import com.bproject.ehm.platform.security.EhmOperationIdentity;
import com.bproject.ehm.platform.security.EhmSsoSessions;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("server")
@RequestMapping("/api/ehm/v1/alarms/{alarmNo}/case/ai-analysis")
public class CaseAiAnalysisController {
    private final CaseAiAnalysisService service;

    public CaseAiAnalysisController(CaseAiAnalysisService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<CaseAiAnalysisService.Analysis> analyze(@PathVariable("alarmNo") String alarmNo,
                                                  @RequestBody CaseAiAnalysisService.Request body,
                                                  HttpServletRequest request) {
        EhmOperationIdentity.require(request);
        if (IamAuditIdentityFilter.actor(request) instanceof EhmSsoSessions.Actor actor && actor.context() == null)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "AI 故障辅助需要经过验证的单区域 IAM 作用域");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.analyze(alarmNo, body));
    }
}
