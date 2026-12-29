package com.bproject.safety.module.platform;

import com.bproject.iam.context.UserContext;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsLocalPolicy;
import com.bproject.safety.config.ScsMachineRegistry;
import com.bproject.safety.config.ScsRequestActor;
import com.bproject.safety.config.SecurityInterceptor;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 第 26 次组会契约二：TaskID 操作日志非阻塞异步批量上报组件（{@code POST /api/v1/sys/logs/task-events}）。
 *
 * <p>严格遵循以下设计与安全红线：</p>
 * <ul>
 *   <li>顶层请求体为 {@code {"events":[...]}}（单批 1~100 条），操作人字段 {@code actorUserId / username / roleCode}
 *       放在事件顶层（严禁放进 {@code params}）；</li>
 *   <li>无关联工单时 {@code taskId} 诚实传 {@code null}，绝不伪造工单号；</li>
 *   <li>{@code params} 执行敏感键名黑名单脱敏/剔除，且总 JSON 长度严格限制在 4000 字符以内；</li>
 *   <li>有界内存队列防 OOM + 后台定时/满批刷新 + 单次 HTTP 超时 ≤ 1500ms + 有限重试，绝不阻塞业务主事务；</li>
 *   <li>本地 {@code safety.audit_event} 不可篡改哈希链保持双轨并行不变。</li>
 * </ul>
 */
@Service
public class SysTaskEventReporter {

    private static final Logger log = LoggerFactory.getLogger(SysTaskEventReporter.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter ISO_OFFSET = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final DateTimeFormatter COMPACT_TS = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS");
    public static final String DEFAULT_ENDPOINT = "/api/v1/sys/logs/task-events";
    public static final String ACTION_TYPE_BIZ_STEP = "BIZ_STEP";
    public static final String ACTION_TYPE_EXCEPTION = "EXCEPTION";
    public static final String SOURCE_KIND_BIZ_BACKEND = "BIZ_BACKEND";
    public static final int MAX_PARAMS_JSON_CHARS = 4000;
    public static final int MAX_BATCH_SIZE = 100;

    private static final Set<String> SENSITIVE_KEY_TOKENS = Set.of(
            "password", "passwd", "pwd", "token", "secret", "key",
            "authorization", "cookie", "session", "credential");
    private static final Set<String> FORBIDDEN_ACTOR_PARAM_KEYS = Set.of(
            "actoruserid", "username", "rolecode", "actor_user_id", "role_code");

    /** 业务侧提交的轻量事件草稿。 */
    public record EventInput(
            String clientEventId,
            String taskId,
            String projectId,
            String regionId,
            String actionType,
            String actionCode,
            String objectType,
            String objectId,
            String deviceCode,
            String locationCode,
            String statusCode,
            String outcomeSummary,
            Long durationMs,
            String explicitOperator,
            Map<String, Object> params) {
    }

    /** 严格对齐契约二的顶层事件载荷（{@code taskId} 显式允许序列化为 null）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TaskEventPayload(
            String clientEventId,
            @JsonInclude(JsonInclude.Include.ALWAYS) String taskId,
            String traceId,
            String eventTime,
            String actorUserId,
            String username,
            String roleCode,
            String projectId,
            String regionId,
            String subsystemCode,
            String actionType,
            String actionCode,
            String objectType,
            String objectId,
            String deviceCode,
            String locationCode,
            String statusCode,
            String outcomeSummary,
            Long durationMs,
            String sourceKind,
            Map<String, Object> params) {
    }

    private record ActorSnapshot(String actorUserId, String username, String roleCode) {
    }

    private final boolean enabled;
    private final String baseUrl;
    private final String endpoint;
    private final String serviceToken;
    private final String subsystemCode;
    private final Duration timeout;
    private final int batchSize;
    private final int maxRetries;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final HttpClient http;
    private final ArrayBlockingQueue<TaskEventPayload> queue;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean immediateFlushScheduled = new AtomicBoolean(false);
    private final AtomicLong sentCount = new AtomicLong(0);
    private final AtomicLong droppedCount = new AtomicLong(0);
    private final AtomicLong failedBatchCount = new AtomicLong(0);
    private final AtomicLong succeededBatchCount = new AtomicLong(0);
    private volatile Instant lastAttemptAt;
    private volatile Long lastLatencyMs;

    @Autowired
    public SysTaskEventReporter(
            @Value("${app.sys.task-events.enabled:true}") boolean enabled,
            @Value("${app.sys.base-url:}") String baseUrl,
            @Value("${app.sys.task-events.endpoint:" + DEFAULT_ENDPOINT + "}") String endpoint,
            @Value("${app.sys.service-token:}") String sysServiceToken,
            @Value("${app.security.iam-service-token:}") String legacyIamServiceToken,
            @Value("${app.sys.subsystem-code:SCS}") String subsystemCode,
            @Value("${app.sys.task-events.timeout-ms:1500}") long timeoutMs,
            @Value("${app.sys.task-events.queue-capacity:1000}") int queueCapacity,
            @Value("${app.sys.task-events.batch-size:50}") int batchSize,
            @Value("${app.sys.task-events.flush-interval-ms:2000}") long flushIntervalMs,
            @Value("${app.sys.task-events.max-retries:2}") int maxRetries,
            ObjectMapper mapper,
            Clock clock) {
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.enabled = enabled && !this.baseUrl.isEmpty();
        this.endpoint = normalizeEndpoint(endpoint);
        this.serviceToken = resolveServiceToken(sysServiceToken, legacyIamServiceToken);
        this.subsystemCode = (subsystemCode == null || subsystemCode.isBlank()) ? "SCS" : subsystemCode.trim();
        this.timeout = Duration.ofMillis(Math.max(200L, Math.min(timeoutMs, 1500L)));
        this.batchSize = Math.max(1, Math.min(batchSize, MAX_BATCH_SIZE));
        this.maxRetries = Math.max(0, Math.min(maxRetries, 5));
        this.mapper = mapper;
        this.clock = clock == null ? Clock.system(SHANGHAI) : clock;
        int cap = Math.max(16, Math.min(queueCapacity, 10_000));
        this.queue = new ArrayBlockingQueue<>(cap);
        this.http = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        if (this.enabled) {
            long interval = Math.max(100L, Math.min(flushIntervalMs, 60_000L));
            this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sys-task-event-reporter");
                t.setDaemon(true);
                return t;
            });
            this.executor.scheduleWithFixedDelay(this::safeFlushTick, interval, interval, TimeUnit.MILLISECONDS);
        } else {
            this.executor = null;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int pendingCount() {
        return queue.size();
    }

    public long sentEventCount() {
        return sentCount.get();
    }

    public long droppedEventCount() {
        return droppedCount.get();
    }

    public long failedBatchCount() {
        return failedBatchCount.get();
    }

    public long succeededBatchCount() {
        return succeededBatchCount.get();
    }

    public Instant lastAttemptAt() {
        return lastAttemptAt;
    }

    public Long lastLatencyMs() {
        return lastLatencyMs;
    }

    /**
     * 在当前调用线程捕获真实操作人、租户作用域与 traceId，若处于活跃事务则等提交成功后入队，
     * 否则立即非阻塞入队；任何异常绝不影响业务主事务。
     */
    public void reportAfterCommit(EventInput input) {
        if (!enabled || input == null) {
            return;
        }
        try {
            TaskEventPayload payload = buildPayload(input);
            if (TransactionSynchronizationManager.isActualTransactionActive()
                    && TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        enqueuePayload(payload);
                    }
                });
            } else {
                enqueuePayload(payload);
            }
        } catch (RuntimeException ex) {
            log.debug("构造 TaskID 上报事件失败（已忽略，不阻塞业务）action={}: {}",
                    input.actionCode(), ex.getMessage());
        }
    }

    /** 立即在调用线程同步构造并入队（非阻塞）。 */
    public void report(EventInput input) {
        if (!enabled || input == null) {
            return;
        }
        try {
            enqueuePayload(buildPayload(input));
        } catch (RuntimeException ex) {
            log.debug("TaskID 上报入队失败（已忽略）action={}: {}", input.actionCode(), ex.getMessage());
        }
    }

    /** 主动同步刷空当前队列（供关闭钩子与自动化测试使用）。 */
    public int flushNow() {
        if (!enabled) {
            return 0;
        }
        int totalSent = 0;
        while (!queue.isEmpty()) {
            List<TaskEventPayload> batch = new ArrayList<>(batchSize);
            queue.drainTo(batch, batchSize);
            if (batch.isEmpty()) {
                break;
            }
            if (sendBatchWithRetry(batch)) {
                totalSent += batch.size();
            } else {
                failedBatchCount.incrementAndGet();
                // 避免不可达时死循环反复消费
                break;
            }
        }
        return totalSent;
    }

    @PreDestroy
    public void shutdown() {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!queue.isEmpty()) {
                flushNow();
            }
            if (!executor.awaitTermination(1500, TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        } catch (RuntimeException ex) {
            executor.shutdownNow();
        }
    }

    private void enqueuePayload(TaskEventPayload payload) {
        if (!queue.offer(payload)) {
            long dropped = droppedCount.incrementAndGet();
            if (dropped == 1 || dropped % 100 == 0) {
                log.warn("SYS TaskID 上报队列已满（capacity={}），已累计丢弃 {} 条事件以保护业务内存",
                        queue.size(), dropped);
            }
            return;
        }
        if (executor != null && queue.size() >= batchSize && immediateFlushScheduled.compareAndSet(false, true)) {
            try {
                executor.execute(() -> {
                    try {
                        safeFlushTick();
                    } finally {
                        immediateFlushScheduled.set(false);
                    }
                });
            } catch (RuntimeException ignored) {
                immediateFlushScheduled.set(false);
            }
        }
    }

    private void safeFlushTick() {
        try {
            flushNow();
        } catch (Throwable ex) {
            log.debug("SYS TaskID 后台批量上报异常: {}", ex.getMessage());
        }
    }

    private boolean sendBatchWithRetry(List<TaskEventPayload> batch) {
        String url = buildTargetUrl();
        String body;
        try {
            body = mapper.writeValueAsString(Map.of("events", batch));
        } catch (Exception ex) {
            log.warn("序列化 SYS TaskID 批量事件失败（size={}）: {}", batch.size(), ex.getMessage());
            return false;
        }

        int attempts = maxRetries + 1;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(timeout)
                        .header("Content-Type", "application/json; charset=UTF-8")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
                if (!serviceToken.isEmpty()) {
                    req.header("X-SSO-Service-Token", serviceToken);
                }
                long startNs = System.nanoTime();
                HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                this.lastLatencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                this.lastAttemptAt = Instant.now();
                int status = resp.statusCode();
                if (status >= 200 && status < 300) {
                    if (isBusinessSuccessResponse(resp.body())) {
                        sentCount.addAndGet(batch.size());
                        succeededBatchCount.incrementAndGet();
                        return true;
                    }
                    log.warn("SYS TaskID 上报业务返回非 0 状态（第 {}/{} 次，batch={}）", attempt, attempts, batch.size());
                } else if (status >= 400 && status < 500 && status != 429) {
                    log.warn("SYS TaskID 上报被拒绝 HTTP {}（不再重试，batch={}）", status, batch.size());
                    return false;
                } else {
                    log.debug("SYS TaskID 上报暂时失败 HTTP {}（第 {}/{} 次，batch={}）", status, attempt, attempts, batch.size());
                }
            } catch (Exception ex) {
                this.lastAttemptAt = Instant.now();
                log.debug("SYS TaskID 上报网络异常（第 {}/{} 次，batch={}）: {}", attempt, attempts, batch.size(), ex.getMessage());
            }
            if (attempt < attempts) {
                try {
                    Thread.sleep(Math.min(300L, 100L * attempt));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /** 构造标准化事件（公开 package-private 便于单测直接断言契约形态与脱敏逻辑）。 */
    TaskEventPayload buildPayload(EventInput input) {
        OffsetDateTime now = OffsetDateTime.now(clock.withZone(SHANGHAI)).truncatedTo(ChronoUnit.MILLIS);
        String eventTime = ISO_OFFSET.format(now);

        UserContext ctx = ScsCentralScope.current();
        ScsMachineRegistry.Binding machine = ScsMachineRegistry.current();
        ActorSnapshot actor = captureActor(ctx, machine, input.explicitOperator());

        String projectId = firstNonBlank(input.projectId(), resolveProjectId(ctx, machine));
        String regionId = firstNonBlank(input.regionId(), resolveRegionId(ctx, machine));
        String taskId = cleanNullable(input.taskId(), 64);
        String traceId = firstNonBlank(MDC.get("traceId"), UUID.randomUUID().toString());
        String actionType = normalizeActionType(input.actionType());
        String actionCode = clip(firstNonBlank(input.actionCode(), "SCS_ACTION"), 64);
        String objectType = clip(firstNonBlank(input.objectType(), "SAFETY_EVENT"), 64);
        String objectId = clip(firstNonBlank(input.objectId(), "unknown"), 128);
        String deviceCode = cleanNullable(
                com.bproject.safety.module.alert.model.DeviceCodeNormalizer.normalize(input.deviceCode()), 64);
        String locationCode = cleanNullable(input.locationCode(), 64);
        String statusCode = clip(firstNonBlank(input.statusCode(), "SUCCESS"), 32);
        String outcomeSummary = clip(firstNonBlank(input.outcomeSummary(), actionCode + " " + objectId), 500);
        Long durationMs = input.durationMs() == null ? null : Math.max(0L, input.durationMs());

        String clientEventId = sanitizeClientEventId(
                input.clientEventId(), taskId, actionCode, objectId, now);

        Map<String, Object> safeParams = sanitizeParams(input.params());

        return new TaskEventPayload(
                clientEventId,
                taskId,
                clip(traceId, 128),
                eventTime,
                clip(actor.actorUserId(), 64),
                clip(actor.username(), 64),
                clip(actor.roleCode(), 64),
                cleanNullable(projectId, 64),
                cleanNullable(regionId, 64),
                subsystemCode,
                actionType,
                actionCode,
                objectType,
                objectId,
                deviceCode,
                locationCode,
                statusCode,
                outcomeSummary,
                durationMs,
                SOURCE_KIND_BIZ_BACKEND,
                safeParams.isEmpty() ? null : safeParams);
    }

    private ActorSnapshot captureActor(UserContext ctx, ScsMachineRegistry.Binding machine, String explicitOperator) {
        ScsLocalPolicy.Actor ssoActor = null;
        String reqSub = null;
        String reqRole = null;
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            var req = attrs.getRequest();
            if (req.getAttribute("SCS_ACTOR") instanceof ScsLocalPolicy.Actor a) {
                ssoActor = a;
            }
            if (req.getAttribute(SecurityInterceptor.ATTR_USER_SUB) instanceof String s && !s.isBlank()) {
                reqSub = s.trim();
            }
            if (req.getAttribute(SecurityInterceptor.ATTR_USER_ROLES) instanceof Collection<?> roles) {
                for (Object r : roles) {
                    if (r != null && !String.valueOf(r).isBlank()) {
                        reqRole = String.valueOf(r).trim();
                        break;
                    }
                }
            }
        }

        String actorUserId = firstNonBlank(
                ctx == null ? null : ctx.userId(),
                ssoActor == null ? null : ssoActor.subject(),
                reqSub,
                ScsRequestActor.subject().orElse(null),
                machine == null ? null : "machine-" + machine.id(),
                explicitOperator,
                "system");

        String username = firstNonBlank(
                ctx == null ? null : ctx.username(),
                ssoActor == null ? null : ssoActor.username(),
                ScsRequestActor.displayName().orElse(null),
                explicitOperator,
                actorUserId);

        String ssoRole = null;
        if (ssoActor != null && ssoActor.roles() != null && !ssoActor.roles().isEmpty()) {
            ssoRole = ssoActor.roles().iterator().next();
        }
        String roleCode = firstNonBlank(
                ctx == null ? null : ctx.adminLevel(),
                ssoRole,
                reqRole,
                machine != null ? "ROLE_SCOPED_MACHINE" : null,
                "SCS_OPERATOR");

        return new ActorSnapshot(actorUserId, username, roleCode);
    }

    /** 敏感键剔除 + 禁止顶层操作人字段进入 params + JSON 总长度 ≤ 4000 字符。 */
    Map<String, Object> sanitizeParams(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> cleaned = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String key = e.getKey();
            Object val = e.getValue();
            if (key == null || key.isBlank() || val == null) {
                continue;
            }
            if (isForbiddenParamKey(key)) {
                continue;
            }
            Object safeVal = sanitizeParamValue(val, 0);
            if (safeVal != null) {
                cleaned.put(key.trim(), safeVal);
            }
        }
        return enforceParamsSizeCap(cleaned);
    }

    private Object sanitizeParamValue(Object val, int depth) {
        if (val == null || depth > 3) {
            return null;
        }
        if (val instanceof String s) {
            return s.length() <= 512 ? s : s.substring(0, 512);
        }
        if (val instanceof Number || val instanceof Boolean) {
            return val;
        }
        if (val instanceof Map<?, ?> nested) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : nested.entrySet()) {
                String k = entry.getKey() == null ? null : String.valueOf(entry.getKey());
                if (k == null || k.isBlank() || isForbiddenParamKey(k)) {
                    continue;
                }
                Object v = sanitizeParamValue(entry.getValue(), depth + 1);
                if (v != null) {
                    out.put(k.trim(), v);
                }
            }
            return out.isEmpty() ? null : out;
        }
        if (val instanceof Collection<?> col) {
            List<Object> out = new ArrayList<>();
            int count = 0;
            for (Object item : col) {
                if (count >= 20) break;
                Object v = sanitizeParamValue(item, depth + 1);
                if (v != null) {
                    out.add(v);
                    count++;
                }
            }
            return out;
        }
        String text = String.valueOf(val);
        return text.length() <= 256 ? text : text.substring(0, 256);
    }

    private Map<String, Object> enforceParamsSizeCap(Map<String, Object> params) {
        if (params.isEmpty()) {
            return params;
        }
        if (serializedLength(params) <= MAX_PARAMS_JSON_CHARS) {
            return params;
        }
        // 第一步：压缩超长字符串值
        Map<String, Object> trimmed = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : params.entrySet()) {
            Object v = e.getValue();
            if (v instanceof String s && s.length() > 128) {
                trimmed.put(e.getKey(), s.substring(0, 128));
            } else {
                trimmed.put(e.getKey(), v);
            }
        }
        if (serializedLength(trimmed) <= MAX_PARAMS_JSON_CHARS) {
            return trimmed;
        }
        // 第二步：逐项保留直至接近 4000 字符上限
        Map<String, Object> bounded = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : trimmed.entrySet()) {
            bounded.put(e.getKey(), e.getValue());
            if (serializedLength(bounded) > MAX_PARAMS_JSON_CHARS - 32) {
                bounded.remove(e.getKey());
                bounded.put("truncated", true);
                break;
            }
        }
        if (serializedLength(bounded) > MAX_PARAMS_JSON_CHARS) {
            return Map.of("truncated", true);
        }
        return bounded;
    }

    private int serializedLength(Map<String, Object> map) {
        try {
            return mapper.writeValueAsString(map).length();
        } catch (Exception ex) {
            return MAX_PARAMS_JSON_CHARS + 1;
        }
    }

    private static boolean isForbiddenParamKey(String key) {
        String lower = key.trim().toLowerCase(Locale.ROOT);
        if (FORBIDDEN_ACTOR_PARAM_KEYS.contains(lower)) {
            return true;
        }
        for (String token : SENSITIVE_KEY_TOKENS) {
            if (lower.contains(token)) {
                return true;
            }
        }
        return false;
    }

    static String sanitizeClientEventId(String explicit, String taskId, String actionCode,
                                        String objectId, OffsetDateTime now) {
        String base;
        if (explicit != null && !explicit.isBlank()) {
            base = explicit.trim();
        } else {
            String taskPart = (taskId != null && !taskId.isBlank()) ? taskId : "NOTASK";
            String objPart = (objectId != null && !objectId.isBlank()) ? objectId : "OBJ";
            String tsPart = COMPACT_TS.format(now);
            String rand = UUID.randomUUID().toString().substring(0, 6);
            base = "SCS-" + taskPart + "-" + actionCode + "-" + objPart + "-" + tsPart + "-" + rand;
        }
        String sanitized = base.replaceAll("[^A-Za-z0-9_.:-]", "-");
        if (sanitized.length() < 4) {
            sanitized = "SCS-" + UUID.randomUUID().toString().substring(0, 8);
        }
        if (sanitized.length() > 128) {
            String suffix = "-" + UUID.randomUUID().toString().substring(0, 8);
            sanitized = sanitized.substring(0, 128 - suffix.length()) + suffix;
        }
        return sanitized;
    }

    private String buildTargetUrl() {
        if (baseUrl.endsWith("/api/v1/sys") && endpoint.startsWith("/api/v1/sys/")) {
            return baseUrl + endpoint.substring("/api/v1/sys".length());
        }
        return baseUrl + endpoint;
    }

    private boolean isBusinessSuccessResponse(String respBody) {
        if (respBody == null || respBody.isBlank()) {
            return true;
        }
        try {
            var root = mapper.readTree(respBody);
            if (root == null || !root.isObject()) {
                return true;
            }
            return !root.has("code") || root.path("code").asInt(0) == 0;
        } catch (Exception ex) {
            log.debug("解析 SYS TaskID 上报响应 JSON 失败: {}", ex.getMessage());
            return false;
        }
    }

    private static String resolveProjectId(UserContext ctx, ScsMachineRegistry.Binding machine) {
        if (ctx != null) {
            if (ctx.activeScope() != null && ctx.activeScope().size() == 1) {
                return ctx.activeScope().get(0).projectId();
            }
            if (!ctx.global() && ctx.activeScope() != null && !ctx.activeScope().isEmpty()) {
                return ctx.activeScope().get(0).projectId();
            }
            if (ctx.projectId() != null && !ctx.projectId().isBlank()) return ctx.projectId().trim();
        }
        if (machine != null && machine.scope() != null) {
            return machine.scope().projectId();
        }
        return null;
    }

    private static String resolveRegionId(UserContext ctx, ScsMachineRegistry.Binding machine) {
        if (ctx != null) {
            if (ctx.activeScope() != null && ctx.activeScope().size() == 1) {
                return ctx.activeScope().get(0).regionId();
            }
            if (!ctx.global() && ctx.activeScope() != null && !ctx.activeScope().isEmpty()) {
                return ctx.activeScope().get(0).regionId();
            }
            if (ctx.regionId() != null && !ctx.regionId().isBlank()) return ctx.regionId().trim();
        }
        if (machine != null && machine.scope() != null) {
            return machine.scope().regionId();
        }
        return null;
    }

    private static String normalizeActionType(String raw) {
        if (raw == null || raw.isBlank()) {
            return ACTION_TYPE_BIZ_STEP;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (Set.of("BIZ_STEP", "EXCEPTION", "CLICK", "AUTH").contains(upper)) {
            return upper;
        }
        return ACTION_TYPE_BIZ_STEP;
    }

    private static String resolveServiceToken(String primary, String legacy) {
        if (primary != null && !primary.isBlank()) {
            return primary.trim();
        }
        return legacy == null ? "" : legacy.trim();
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        return raw.trim().replaceAll("/+$", "");
    }

    private static String normalizeEndpoint(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_ENDPOINT;
        String t = raw.trim();
        return t.startsWith("/") ? t : "/" + t;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static String cleanNullable(String v, int maxLen) {
        if (v == null || v.isBlank()) return null;
        String t = v.trim();
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }

    private static String clip(String v, int maxLen) {
        if (v == null) return null;
        String t = v.trim();
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }
}
