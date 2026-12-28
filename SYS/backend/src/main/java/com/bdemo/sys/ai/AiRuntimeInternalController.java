package com.bdemo.sys.ai;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.common.R;
import com.bdemo.sys.security.JwtAuthFilter;
import com.bdemo.sys.security.SysSsoSessions;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 子系统后端机器同步专口：GET /api/v1/sys/internal/ai-runtime
 *
 * 三重安全隔离：
 * 1. 网关层（HAProxy + 公网 Nginx）硬拒 /api/v1/sys/internal/，仅 K8s 集群内网可达；
 * 2. 控制器显式拒绝任何浏览器 Cookie 会话或用户 Bearer JWT（返回 403）；
 * 3. 仅允许携带有效 X-SSO-Service-Token 的后端机器调用，且响应强制 Cache-Control: no-store。
 */
@RestController
@RequestMapping("/internal/ai-runtime")
public class AiRuntimeInternalController {

    private final AiCredentialService service;
    @Autowired(required = false)
    private SysSsoSessions ssoSessions;

    public AiRuntimeInternalController(AiCredentialService service) {
        this.service = service;
    }

    @GetMapping
    public R<Map<String, Object>> runtime(
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestParam(required = false) String subsystemCode,
            @RequestParam(required = false) Long sinceVersion,
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request,
            HttpServletResponse response) {
        if (response != null) {
            response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate");
            response.setHeader("Pragma", "no-cache");
            response.setHeader("X-Content-Type-Options", "nosniff");
        }
        // 明确拒绝浏览器会话（Cookie/JSESSIONID）与用户 JWT（Authorization: Bearer）
        if (JwtAuthFilter.currentUser() != null
                || (request != null && request.getSession(false) != null)
                || (request != null && request.getHeader("Cookie") != null && !request.getHeader("Cookie").isBlank())
                || (authorization != null && !authorization.isBlank())) {
            throw BizException.forbidden("内部 AI 运行时同步专口禁止浏览器会话或用户令牌访问");
        }
        if (ssoSessions == null || serviceToken == null || serviceToken.isBlank()) {
            throw BizException.unauthorized("需要有效的内部服务令牌（X-SSO-Service-Token）");
        }
        ssoSessions.authorizeService(serviceToken);
        return R.ok(service.resolveInternalRuntime(projectId, regionId, subsystemCode, sinceVersion));
    }
}
