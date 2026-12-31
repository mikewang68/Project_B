package com.bproject.safety.module.ops.service;

import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsRequestActor;
import com.bproject.safety.module.alert.model.TaskIdResolver;
import com.bproject.safety.module.alert.repository.AlertRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 写操作审计拦截器：自动把已鉴权的非 ingest 写操作记入防篡改审计哈希链。
 *
 * <p>审计写入在请求完成后执行，失败仅记日志、绝不反向阻断业务主链路。</p>
 */
@Component
public class AuditWriteInterceptor implements HandlerInterceptor {

    public static final String ATTR_AUDIT_TASK_ID = "SCS_AUDIT_TASK_ID";
    private static final Set<String> AUDITED_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    /** 默认设备编码正则：覆盖 CRANE/CR/TIP/VEH/CAM/EDGE/BS/BC/EQ/RTG/PLC/UWB/RADAR/DEV 等通用工业设备编码。 */
    public static final String DEFAULT_DEVICE_PATTERN =
            "\\b((?:G-)?(?:CRANE|CR|TIP|VEH|CAM|EDGE|BS|BC|EQ|RTG|PLC|UWB|RADAR|DEV)-[A-Za-z0-9_-]+)\\b";
    private static final Pattern STRUCTURED_DEVICE_ROUTE = Pattern.compile(
            "^/api/v1/(?:collision/devices|ops/devices|ops/edge-nodes)/([A-Za-z0-9][A-Za-z0-9_.:-]{1,63})(?:/|$)");
    private static final Pattern MOBILE_INCIDENT_ROUTE = Pattern.compile(
            "^/api/v1/mobile/incidents/([^/]+)(?:/|$)");

    private final AuditLogService auditLogService;
    private final Pattern devicePattern;
    @Autowired(required = false)
    private AlertRepository alertRepository;

    /**
     * 在当前 HTTP 请求作用域绑定关联工单号（TaskID），供 {@link #afterCompletion} 冗余写入
     * {@code safety.audit_event.detail.task_id}，与 {@code GET /api/v1/ops/audit-logs/integrity?taskId=}
     * 过滤口径对齐。无 HTTP 请求上下文或 taskId 为空时静默跳过。
     */
    public static void bindTaskId(String taskId) {
        String normalized = normalizeTaskId(taskId);
        if (normalized == null) {
            return;
        }
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
                HttpServletRequest req = attrs.getRequest();
                Object existing = req.getAttribute(ATTR_AUDIT_TASK_ID);
                if (!(existing instanceof String s) || s.isBlank()) {
                    req.setAttribute(ATTR_AUDIT_TASK_ID, normalized);
                }
            }
        } catch (RuntimeException ignored) {
            // 审计辅助绑定绝不影响业务主链路
        }
    }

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
                || ScsCentralScope.isReadOnlyAdvisoryPost(method, path)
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
            String taskId = resolveAuditTaskId(request, path, entityType, entityId);
            if (taskId != null) {
                detail.put("task_id", taskId);
            }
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
                "PUBLISH", "ENABLE", "DISABLE", "CLOSE", "SIMULATE", "ADVICE", "SUMMARY").contains(upperSuffix)) {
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
        if (path.startsWith("/api/v1/ai-assistant/")) return "AI_ADVISORY";
        if (path.startsWith("/api/v1/psms/")) return "PSMS_PERMIT";
        if (path.startsWith("/api/v1/personnel/")) return "PERSONNEL";
        if (path.startsWith("/api/v1/ops/") || path.startsWith("/api/v1/edge/")) return "OPS";
        if (path.startsWith("/api/v1/interlock-nodes")) return "INTERLOCK_NODE";
        return "API_RESOURCE";
    }

    static String extractEntityId(String path, String action) {
        String p = path.startsWith("/api/v1/") ? path.substring(8) : path;
        String[] parts = p.split("/");
        if (parts.length >= 3 && "ai-assistant".equals(parts[0]) && !parts[2].isBlank()) {
            return parts[2];
        }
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

    private String resolveAuditTaskId(HttpServletRequest request, String path, String entityType, String entityId) {
        Object bound = request.getAttribute(ATTR_AUDIT_TASK_ID);
        if (bound instanceof String s) {
            String clean = normalizeTaskId(s);
            if (clean != null) {
                return clean;
            }
        }
        Optional<String> fromPath = TaskIdResolver.parse(path);
        if (fromPath.isPresent()) {
            return normalizeTaskId(fromPath.get());
        }
        for (String paramName : new String[]{"taskId", "task_id"}) {
            String rawParam = request.getParameter(paramName);
            if (rawParam != null && !rawParam.isBlank()) {
                Optional<String> parsed = TaskIdResolver.parse(rawParam);
                if (parsed.isPresent()) {
                    return normalizeTaskId(parsed.get());
                }
            }
        }
        if (alertRepository != null) {
            String alertId = null;
            if ("ALERT".equals(entityType) && entityId != null && !entityId.isBlank()) {
                alertId = entityId;
            } else if (path != null) {
                Matcher mobileMatcher = MOBILE_INCIDENT_ROUTE.matcher(path);
                if (mobileMatcher.find()) {
                    alertId = mobileMatcher.group(1);
                }
            }
            if (alertId != null && !alertId.isBlank()) {
                try {
                    return alertRepository.findById(alertId)
                            .flatMap(TaskIdResolver::resolve)
                            .map(AuditWriteInterceptor::normalizeTaskId)
                            .orElse(null);
                } catch (RuntimeException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static String normalizeTaskId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 128) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                return null;
            }
        }
        return trimmed;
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
