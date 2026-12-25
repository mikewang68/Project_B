package com.bproject.safety.module.ops.service;

import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsRequestActor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 写操作审计拦截器：自动把已鉴权的非 ingest 写操作记入防篡改审计哈希链。
 *
 * <p>审计写入在请求完成后执行，失败仅记日志、绝不反向阻断业务主链路。</p>
 */
@Component
public class AuditWriteInterceptor implements HandlerInterceptor {

    private static final Set<String> AUDITED_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    /** 默认设备编码正则：覆盖 CRANE/CR/TIP/VEH/CAM/EDGE/BS/BC/EQ/RTG/PLC/UWB/RADAR/DEV 等通用工业设备编码。 */
    public static final String DEFAULT_DEVICE_PATTERN =
            "\\b((?:G-)?(?:CRANE|CR|TIP|VEH|CAM|EDGE|BS|BC|EQ|RTG|PLC|UWB|RADAR|DEV)-[A-Za-z0-9_-]+)\\b";
    private static final Pattern STRUCTURED_DEVICE_ROUTE = Pattern.compile(
            "^/api/v1/(?:collision/devices|ops/devices|ops/edge-nodes)/([A-Za-z0-9][A-Za-z0-9_.:-]{1,63})(?:/|$)");

    private final AuditLogService auditLogService;
    private final Pattern devicePattern;

    @Autowired
    public AuditWriteInterceptor(AuditLogService auditLogService,
                                 @Value("${app.audit.device-code-pattern:" + DEFAULT_DEVICE_PATTERN + "}") String devicePatternRaw) {
        this.auditLogService = auditLogService;
        this.devicePattern = compileSafePattern(devicePatternRaw);
    }

    /** 兼容单参测试构造。 */
    public AuditWriteInterceptor(AuditLogService auditLogService) {
        this(auditLogService, DEFAULT_DEVICE_PATTERN);
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        String method = request.getMethod();
        if (!AUDITED_METHODS.contains(method)) return;
        String path = request.getRequestURI();
        if (path == null || !path.startsWith("/api/v1/")) return;
        if (ScsCentralScope.readOnlyQuery(method, path)
                || path.startsWith("/api/v1/ingest/") || path.startsWith("/api/v1/ai-events/ingest")
                || path.startsWith("/api/v1/auth/") || path.startsWith("/api/v1/ops/audit-logs")
                || path.equals("/api/v1/edge/reconcile/simulate")) {
            return;
        }
        // 仅记录已鉴权到达业务层的请求（排除 401/403 未鉴权噪音，但记录业务失败 4xx/5xx 便于追溯）
        int status = response.getStatus();
        if (status == HttpServletResponse.SC_UNAUTHORIZED || status == HttpServletResponse.SC_FORBIDDEN) return;

        try {
            String actorId = ScsRequestActor.displayName().orElse(
                    ScsRequestActor.subject().orElseGet(() ->
                            request.getAttribute("SCS_AUTHORIZATION_VERSION") != null ? "authenticated-user" : "anonymous-dev"));
            String action = actionCodeFor(method, path);
            String entityType = entityTypeFor(path);
            String entityId = extractEntityId(path, action);
            String device = extractDevice(path, devicePattern);
            String trace = MDC.get("traceId");
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("method", method);
            detail.put("path", path);
            detail.put("http_status", status);
            detail.put("result", status >= 200 && status < 300 ? "SUCCESS" : "FAILED");
            detail.put("summary", method + " " + path + (status >= 200 && status < 300 ? "（成功）" : "（HTTP " + status + "）"));
            String actorType = com.bproject.safety.config.ScsMachineRegistry.current() != null ? "DEVICE" : "USER";
            auditLogService.appendBusinessAudit(actorType, actorId, actorType.equals("DEVICE") ? "MACHINE_SOURCE" : "BUSINESS_USER", action,
                    entityType, entityId, device, request.getHeader("Idempotency-Key"), trace, detail);
        } catch (Exception ignored) {
            // 审计绝不影响响应
        }
    }

    static String actionCodeFor(String method, String path) {
        String p = path.length() > 8 ? path.substring(8) : path;
        String suffix = p.contains("/") ? p.substring(p.lastIndexOf('/') + 1) : "";
        String upperSuffix = suffix.replace('-', '_').toUpperCase();
        if (Set.of("CONFIRM", "REVIEW", "ASSIGN", "START", "TREATMENT", "LINKAGE", "TAKEOVER", "ESCALATE",
                "PUBLISH", "ENABLE", "DISABLE", "CLOSE", "SIMULATE").contains(upperSuffix)) {
            return upperSuffix;
        }
        return switch (method) {
            case "POST" -> "CREATE_OR_ACTION";
            case "PUT", "PATCH" -> "UPDATE";
            case "DELETE" -> "DELETE_REQUEST";
            default -> method;
        };
    }

    static String entityTypeFor(String path) {
        if (path.startsWith("/api/v1/alerts/")) return "ALERT";
        if (path.startsWith("/api/v1/fences/")) return "FENCE";
        if (path.startsWith("/api/v1/rules/")) return "RULE";
        if (path.startsWith("/api/v1/collision/")) return "DEVICE";
        if (path.startsWith("/api/v1/ai-events/")) return "AI_EVENT";
        if (path.startsWith("/api/v1/psms/")) return "PSMS_PERMIT";
        if (path.startsWith("/api/v1/personnel/")) return "PERSONNEL";
        if (path.startsWith("/api/v1/ops/") || path.startsWith("/api/v1/edge/")) return "OPS";
        if (path.startsWith("/api/v1/interlock-nodes")) return "INTERLOCK_NODE";
        return "API_RESOURCE";
    }

    static String extractEntityId(String path, String action) {
        String p = path.startsWith("/api/v1/") ? path.substring(8) : path;
        String[] parts = p.split("/");
        if (parts.length >= 2) {
            String candidate = parts[1];
            if (!candidate.isBlank() && !candidate.equals(action.toLowerCase().replace('_', '-'))
                    && !Set.of("simulate", "export").contains(candidate)) {
                return candidate;
            }
        }
        return p;
    }

    static String extractDevice(String path) {
        return extractDevice(path, Pattern.compile(DEFAULT_DEVICE_PATTERN));
    }

    static String extractDevice(String path, Pattern customPattern) {
        if (path == null || path.isBlank()) return null;
        Matcher routeMatch = STRUCTURED_DEVICE_ROUTE.matcher(path);
        if (routeMatch.find()) {
            return routeMatch.group(1);
        }
        Pattern pat = customPattern == null ? Pattern.compile(DEFAULT_DEVICE_PATTERN) : customPattern;
        Matcher m = pat.matcher(path);
        if (!m.find()) return null;
        return m.groupCount() >= 1 ? m.group(1) : m.group(0);
    }

    private static Pattern compileSafePattern(String raw) {
        if (raw == null || raw.isBlank()) return Pattern.compile(DEFAULT_DEVICE_PATTERN);
        try {
            return Pattern.compile(raw.trim());
        } catch (Exception ignored) {
            return Pattern.compile(DEFAULT_DEVICE_PATTERN);
        }
    }
}
