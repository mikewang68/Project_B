package com.bproject.safety.module.platform;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * SYS 平台统一大模型运行时 15 秒热同步客户端（{@code GET /api/v1/sys/internal/ai-runtime}）。
 *
 * <p>严格对齐平台实证契约与 SCS 安全红线：</p>
 * <ul>
 *   <li>仅携带 {@code X-SSO-Service-Token} 与 {@code Accept: application/json}，严禁携带
 *       {@code Authorization} 或 {@code Cookie}（SYS 内部专口明确返回 403 拒绝浏览器会话/用户 JWT）；</li>
 *   <li>支持 {@code sinceVersion} 增量轮询：{@code changed=false} 时保留内存已有密钥与配置，减少明文传输；</li>
 *   <li>密钥零泄漏：明文 {@code apiKey} 仅存于包级私有不可变内存快照 {@link RuntimeCredentials}，
 *       不暴露公开 getter、{@code toString()} 强制脱敏、标记 {@code @JsonIgnore}、绝不落盘或打印日志；</li>
 *   <li>热路径 O(1) 非阻塞读取：所有后台轮询运行在独立守护线程，SYS 超时/5xx/非法 URL 时保留最近一次有效快照
 *       （{@code source="CACHE"}）并记录脱敏失败原因，绝不阻塞业务或应用启动；</li>
 *   <li>URL/SSRF 防护：默认放行受控内网代理白名单（如 {@code ai-model-proxy.bpoc-cloud.svc.cluster.local}）
 *       与公网 HTTPS，拦截云元数据、内嵌凭据、非 http(s) 协议及未授权私有地址。</li>
 * </ul>
 */
@Service
public class SysAiRuntimeClient {
    private static final Logger log = LoggerFactory.getLogger(SysAiRuntimeClient.class);

    public static final String DEFAULT_ENDPOINT = "/api/v1/sys/internal/ai-runtime";
    public static final String DEFAULT_ALLOWED_INTERNAL_HOSTS =
            "ai-model-proxy,ai-model-proxy.bpoc-cloud.svc.cluster.local,"
                    + "wms-agent-model-proxy,wms-agent-model-proxy.bpoc-cloud.svc.cluster.local";
    public static final String SOURCE_SYS = "SYS";
    public static final String SOURCE_CACHE = "CACHE";
    public static final String SOURCE_DISABLED = "DISABLED";

    private static final Pattern SCOPE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern IPV4_LITERAL_PATTERN = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern BEARER_REDACT_PATTERN = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._\\-+/=]{4,}");
    private static final Pattern SK_KEY_REDACT_PATTERN = Pattern.compile("sk-[A-Za-z0-9_\\-]{4,}");
    private static final Set<String> METADATA_HOSTS = Set.of(
            "169.254.169.254", "100.100.100.200", "metadata.google.internal", "fd00:ec2::254");
    private static final Set<String> LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "::1", "[::1]");

    /**
     * 包级私有不可变运行时凭据快照：仅允许同包 {@link AiModelProxyClient} 读取 {@code apiKey}；
     * {@code toString()} 与 Jackson 序列化均强制屏蔽明文密钥。
     */
    record RuntimeCredentials(
            boolean enabled,
            String provider,
            String baseUrl,
            String model,
            @JsonIgnore String apiKey,
            boolean apiKeyConfigured,
            String apiKeyMasked,
            String apiKeyLast4,
            double temperature,
            int maxTokens,
            int timeoutMs,
            String systemPrompt,
            long version,
            String updatedAt,
            String effectiveScope,
            String source,
            Instant syncedAt) {

        boolean isReady() {
            return enabled
                    && apiKeyConfigured
                    && apiKey != null && !apiKey.isBlank()
                    && baseUrl != null && !baseUrl.isBlank()
                    && model != null && !model.isBlank();
        }

        RuntimeCredentials withSource(String nextSource, String nextUpdatedAt, String nextScope, Instant nextSyncedAt) {
            return new RuntimeCredentials(
                    enabled, provider, baseUrl, model, apiKey, apiKeyConfigured, apiKeyMasked, apiKeyLast4,
                    temperature, maxTokens, timeoutMs, systemPrompt, version,
                    nextUpdatedAt != null ? nextUpdatedAt : updatedAt,
                    nextScope != null ? nextScope : effectiveScope,
                    nextSource,
                    nextSyncedAt != null ? nextSyncedAt : syncedAt);
        }

        @Override
        public String toString() {
            return "RuntimeCredentials{"
                    + "enabled=" + enabled
                    + ", provider='" + provider + '\''
                    + ", baseUrl='" + baseUrl + '\''
                    + ", model='" + model + '\''
                    + ", apiKey='[REDACTED]'"
                    + ", apiKeyConfigured=" + apiKeyConfigured
                    + ", apiKeyMasked='" + apiKeyMasked + '\''
                    + ", apiKeyLast4='" + apiKeyLast4 + '\''
                    + ", temperature=" + temperature
                    + ", maxTokens=" + maxTokens
                    + ", timeoutMs=" + timeoutMs
                    + ", version=" + version
                    + ", effectiveScope='" + effectiveScope + '\''
                    + ", source='" + source + '\''
                    + ", syncedAt=" + syncedAt
                    + '}';
        }
    }

    /** 对外公开的完全脱敏运行时状态视图（不包含任何 {@code apiKey} 字段）。 */
    public record AiRuntimeStatus(
            boolean configured,
            boolean enabled,
            boolean ready,
            String provider,
            String baseUrl,
            String model,
            boolean apiKeyConfigured,
            String apiKeyMasked,
            String apiKeyLast4,
            Double temperature,
            Integer maxTokens,
            Integer timeoutMs,
            long version,
            String effectiveScope,
            String updatedAt,
            String source,
            Instant lastSyncedAt,
            Instant lastCheckedAt,
            Long lastLatencyMs,
            long syncSuccessCount,
            long syncFailureCount,
            String lastError) {
    }

    private final boolean featureEnabled;
    private final String sysBaseUrl;
    private final String serviceToken;
    private final String endpoint;
    private final String projectId;
    private final String regionId;
    private final String subsystemCode;
    private final long pollIntervalMs;
    private final Duration timeout;
    private final boolean allowLoopbackHttp;
    private final Set<String> allowedInternalHosts;
    private final boolean autoStart;
    private final ObjectMapper mapper;
    private final HttpClient http;

    private final Object syncLock = new Object();
    private final AtomicBoolean asyncInFlight = new AtomicBoolean(false);
    private final AtomicLong syncSuccessCount = new AtomicLong(0);
    private final AtomicLong syncFailureCount = new AtomicLong(0);

    private volatile RuntimeCredentials current;
    private volatile Instant lastCheckedAt;
    private volatile Long lastLatencyMs;
    private volatile String lastError;
    private volatile ScheduledExecutorService scheduler;

    @Autowired
    public SysAiRuntimeClient(
            @Value("${app.sys.ai-runtime.enabled:true}") boolean featureEnabled,
            @Value("${app.sys.base-url:}") String sysBaseUrl,
            @Value("${app.sys.service-token:}") String sysServiceToken,
            @Value("${app.security.iam-service-token:}") String legacyIamServiceToken,
            @Value("${app.sys.ai-runtime.endpoint:" + DEFAULT_ENDPOINT + "}") String endpoint,
            @Value("${app.sys.ai-runtime.project-id:PROJECT_B}") String projectId,
            @Value("${app.sys.ai-runtime.region-id:SHEN_TIE}") String regionId,
            @Value("${app.sys.subsystem-code:SCS}") String subsystemCode,
            @Value("${app.sys.ai-runtime.poll-interval-ms:15000}") long pollIntervalMs,
            @Value("${app.sys.ai-runtime.timeout-ms:3000}") long timeoutMs,
            @Value("${app.sys.ai-runtime.allow-loopback-http:false}") boolean allowLoopbackHttp,
            @Value("${app.sys.ai-runtime.allowed-internal-hosts:" + DEFAULT_ALLOWED_INTERNAL_HOSTS + "}")
            String allowedInternalHostsRaw,
            ObjectMapper mapper) {
        this(featureEnabled, sysBaseUrl, resolveServiceToken(sysServiceToken, legacyIamServiceToken),
                endpoint, projectId, regionId, subsystemCode, pollIntervalMs, timeoutMs,
                allowLoopbackHttp, allowedInternalHostsRaw, true, mapper);
    }

    /** 供单元测试精确控制轮询周期、本地回环白名单与后台线程启停的构造方法。 */
    public SysAiRuntimeClient(
            boolean featureEnabled,
            String sysBaseUrl,
            String serviceToken,
            String endpoint,
            String projectId,
            String regionId,
            String subsystemCode,
            long pollIntervalMs,
            long timeoutMs,
            boolean allowLoopbackHttp,
            String allowedInternalHostsRaw,
            boolean autoStart,
            ObjectMapper mapper) {
        this.featureEnabled = featureEnabled;
        this.sysBaseUrl = normalizeBaseUrl(sysBaseUrl);
        this.serviceToken = serviceToken == null ? "" : serviceToken.trim();
        this.endpoint = normalizeEndpoint(endpoint);
        this.projectId = cleanScopeId(projectId);
        this.regionId = cleanScopeId(regionId);
        this.subsystemCode = (subsystemCode == null || subsystemCode.isBlank())
                ? "SCS" : subsystemCode.trim().toUpperCase(Locale.ROOT);
        this.pollIntervalMs = Math.max(50L, Math.min(pollIntervalMs, 300_000L));
        this.timeout = Duration.ofMillis(Math.max(300L, Math.min(timeoutMs, 15_000L)));
        this.allowLoopbackHttp = allowLoopbackHttp;
        this.allowedInternalHosts = parseHostSet(allowedInternalHostsRaw);
        this.autoStart = autoStart;
        this.mapper = mapper != null ? mapper : new ObjectMapper();
        this.http = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    @PostConstruct
    public void startBackgroundSync() {
        if (!isConfigured() || !autoStart) {
            return;
        }
        synchronized (syncLock) {
            if (scheduler != null && !scheduler.isShutdown()) {
                return;
            }
            ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sys-ai-runtime-sync");
                t.setDaemon(true);
                return t;
            });
            exec.scheduleWithFixedDelay(this::safeRefresh, 0L, pollIntervalMs, TimeUnit.MILLISECONDS);
            this.scheduler = exec;
        }
    }

    @PreDestroy
    public void shutdown() {
        ScheduledExecutorService exec = this.scheduler;
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    /** 仅当功能开关开启、SYS 基址与内部服务令牌均非空时启用热同步（fail-closed）。 */
    public boolean isConfigured() {
        return featureEnabled && !sysBaseUrl.isEmpty() && !serviceToken.isEmpty();
    }

    /** O(1) 纯内存只读脱敏状态快照，绝不发起任何外部网络请求。 */
    public AiRuntimeStatus status() {
        if (!isConfigured()) {
            return new AiRuntimeStatus(
                    false, false, false, null, null, null, false, "", "",
                    null, null, null, 0L, null, null, SOURCE_DISABLED,
                    null, lastCheckedAt, lastLatencyMs,
                    syncSuccessCount.get(), syncFailureCount.get(), lastError);
        }
        RuntimeCredentials snap = this.current;
        if (snap == null) {
            return new AiRuntimeStatus(
                    true, false, false, null, null, null, false, "", "",
                    null, null, null, 0L, null, null, SOURCE_DISABLED,
                    null, lastCheckedAt, lastLatencyMs,
                    syncSuccessCount.get(), syncFailureCount.get(), lastError);
        }
        return new AiRuntimeStatus(
                true,
                snap.enabled(),
                snap.isReady(),
                snap.provider(),
                snap.baseUrl(),
                snap.model(),
                snap.apiKeyConfigured(),
                snap.apiKeyMasked(),
                snap.apiKeyLast4(),
                snap.temperature(),
                snap.maxTokens(),
                snap.timeoutMs(),
                snap.version(),
                snap.effectiveScope(),
                snap.updatedAt(),
                snap.source(),
                snap.syncedAt(),
                lastCheckedAt,
                lastLatencyMs,
                syncSuccessCount.get(),
                syncFailureCount.get(),
                lastError);
    }

    /** 包级私有：仅供同包 {@link AiModelProxyClient} 读取当前内存凭据快照（O(1) 非阻塞）。 */
    RuntimeCredentials currentCredentials() {
        if (!isConfigured()) {
            return null;
        }
        return this.current;
    }

    /** 非阻塞触发一次后台异步热同步（若后台线程未启动或已有同步在途则立即返回，绝不阻塞调用方）。 */
    public void triggerAsyncRefresh() {
        ScheduledExecutorService exec = this.scheduler;
        if (!isConfigured() || exec == null || exec.isShutdown()) {
            return;
        }
        if (asyncInFlight.compareAndSet(false, true)) {
            try {
                exec.execute(() -> {
                    try {
                        safeRefresh();
                    } finally {
                        asyncInFlight.set(false);
                    }
                });
            } catch (RuntimeException ignored) {
                asyncInFlight.set(false);
            }
        }
    }

    /** 同步执行一次热同步刷新（供后台定时任务与单元测试调用）。 */
    public AiRuntimeStatus refreshNow() {
        if (!isConfigured()) {
            return status();
        }
        synchronized (syncLock) {
            RuntimeCredentials prev = this.current;
            long startNs = System.nanoTime();
            String candidateSecret = null;
            try {
                String url = buildRuntimeUrl(prev == null ? null : prev.version());
                // 严格仅发送 X-SSO-Service-Token，绝不附带 Authorization 或 Cookie
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(timeout)
                        .header("Accept", "application/json")
                        .header("X-SSO-Service-Token", serviceToken)
                        .GET()
                        .build();

                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                this.lastLatencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                this.lastCheckedAt = Instant.now();

                int code = resp.statusCode();
                if (code != 200) {
                    recordFailure(prev, "SYS 运行时专口返回 HTTP " + code);
                    return status();
                }

                JsonNode root = mapper.readTree(resp.body());
                if (root == null || !root.isObject()) {
                    recordFailure(prev, "SYS 运行时响应不是合法 JSON 对象");
                    return status();
                }
                if (root.has("code") && root.path("code").asInt(0) != 0) {
                    String bizMsg = root.path("message").asText("SYS 拒绝内部同步请求");
                    recordFailure(prev, "SYS 业务拒绝：" + sanitizeSecrets(bizMsg, serviceToken));
                    return status();
                }

                JsonNode data = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
                Instant now = Instant.now();

                // 增量跳过：changed=false 时保留已有内存快照与密钥，仅刷新元数据与同步时间
                if (data.has("changed") && !data.path("changed").asBoolean(true) && prev != null) {
                    String updatedAt = textOr(data, "updatedAt", prev.updatedAt());
                    String effectiveScope = textOr(data, "effectiveScope", prev.effectiveScope());
                    this.current = prev.withSource(SOURCE_SYS, updatedAt, effectiveScope, now);
                    this.lastError = null;
                    this.syncSuccessCount.incrementAndGet();
                    return status();
                }

                boolean enabled = data.path("enabled").asBoolean(true);
                String provider = textOr(data, "provider", "openai-compatible");
                String rawBaseUrl = textOr(data, "baseUrl", "");
                String baseUrl = normalizeBaseUrl(rawBaseUrl);
                String model = textOr(data, "model", "");
                String apiKey = textOr(data, "apiKey", "");
                candidateSecret = apiKey;

                boolean keyConfigured = data.path("apiKeyConfigured").asBoolean(!apiKey.isBlank()) && !apiKey.isBlank();
                String apiKeyLast4 = textOr(data, "apiKeyLast4", "");
                if (apiKeyLast4.isBlank() && keyConfigured && apiKey.length() >= 4) {
                    apiKeyLast4 = apiKey.substring(apiKey.length() - 4);
                }
                String apiKeyMasked = textOr(data, "apiKeyMasked", "");
                if (apiKeyMasked.isBlank() && keyConfigured) {
                    apiKeyMasked = apiKeyLast4.isBlank() ? "****" : "****" + apiKeyLast4;
                }

                double temperature = parseBoundedDouble(data.get("temperature"), 0.2, 0.0, 2.0);
                int maxTokens = parseBoundedInt(data.get("maxTokens"), 1000, 64, 131_072);
                int timeoutMs = resolveTimeoutMs(data);
                String systemPrompt = clip(textOr(data, "systemPrompt", ""), 4000);
                long version = data.path("version").asLong(0L);
                String updatedAt = textOr(data, "updatedAt", null);
                String effectiveScope = textOr(data, "effectiveScope", "GLOBAL");

                // 仅当 enabled=true 且存在 baseUrl 时执行严格 URL/SSRF 校验；非法地址拒绝覆盖旧快照
                if (enabled && !baseUrl.isEmpty()) {
                    validateModelBaseUrl(baseUrl);
                }

                boolean retainKey = enabled && keyConfigured;
                this.current = new RuntimeCredentials(
                        enabled,
                        provider,
                        baseUrl,
                        model,
                        retainKey ? apiKey : "",
                        keyConfigured,
                        keyConfigured ? apiKeyMasked : "",
                        keyConfigured ? apiKeyLast4 : "",
                        temperature,
                        maxTokens,
                        timeoutMs,
                        systemPrompt,
                        version,
                        updatedAt,
                        effectiveScope,
                        SOURCE_SYS,
                        now);
                this.lastError = null;
                this.syncSuccessCount.incrementAndGet();
                if (prev == null || prev.version() != version || prev.enabled() != enabled) {
                    log.info("SYS AI 运行时热同步更新成功: version={}, scope={}, enabled={}, model={}, keyLast4={}",
                            version, effectiveScope, enabled, model, keyConfigured ? apiKeyLast4 : "none");
                }
                return status();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                this.lastLatencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                this.lastCheckedAt = Instant.now();
                recordFailure(prev, "SYS 热同步线程被中断");
                return status();
            } catch (IllegalArgumentException urlErr) {
                this.lastLatencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                this.lastCheckedAt = Instant.now();
                recordFailure(prev, sanitizeSecrets(urlErr.getMessage(), candidateSecret, serviceToken));
                return status();
            } catch (Exception ex) {
                this.lastLatencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                this.lastCheckedAt = Instant.now();
                String msg = ex.getClass().getSimpleName() + ": " + (ex.getMessage() == null ? "sync failed" : ex.getMessage());
                recordFailure(prev, sanitizeSecrets(msg, candidateSecret, serviceToken));
                return status();
            }
        }
    }

    /** URL / SSRF 安全校验：允许受控内网代理白名单与公网 HTTPS，拦截非法协议、元数据、内嵌账密及未授权私网。 */
    void validateModelBaseUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("模型代理地址不能为空");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > 512) {
            throw new IllegalArgumentException("模型代理地址长度超出限制");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("模型代理地址 URI 格式非法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("模型代理地址仅允许 http 或 https 协议");
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isBlank()) {
            throw new IllegalArgumentException("模型代理地址禁止内嵌账号或密钥");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("模型代理基址不允许包含查询参数或锚点");
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException("模型代理地址缺少有效主机名");
        }
        String host = stripIpv6Brackets(rawHost.trim().toLowerCase(Locale.ROOT));
        if (METADATA_HOSTS.contains(host)) {
            throw new IllegalArgumentException("模型代理地址命中云元数据保护黑名单");
        }
        if (allowedInternalHosts.contains(host)) {
            return;
        }
        if (allowLoopbackHttp && LOOPBACK_HOSTS.contains(host)) {
            return;
        }
        if (LOOPBACK_HOSTS.contains(host) || host.endsWith(".local") || host.endsWith(".internal")
                || host.endsWith(".svc") || (!host.contains(".") && !host.contains(":"))) {
            throw new IllegalArgumentException("模型代理地址未在允许的内网代理白名单中: " + host);
        }
        if (isIpLiteral(host)) {
            if (isNonPublicIpLiteral(host)) {
                throw new IllegalArgumentException("禁止访问未授权的私网或本地 IP 代理地址");
            }
            if (!"https".equals(scheme)) {
                throw new IllegalArgumentException("非白名单外部代理地址必须使用 HTTPS");
            }
            return;
        }
        if (!"https".equals(scheme)) {
            throw new IllegalArgumentException("非白名单外部模型代理地址必须使用 HTTPS");
        }
    }

    private void safeRefresh() {
        try {
            refreshNow();
        } catch (Throwable ex) {
            log.debug("SYS AI 运行时后台热同步异常: {}", sanitizeSecrets(ex.getMessage(), serviceToken));
        }
    }

    private void recordFailure(RuntimeCredentials prev, String sanitizedReason) {
        this.syncFailureCount.incrementAndGet();
        this.lastError = clip(sanitizedReason, 200);
        if (prev != null) {
            this.current = prev.withSource(SOURCE_CACHE, prev.updatedAt(), prev.effectiveScope(), prev.syncedAt());
        }
        log.debug("SYS AI 运行时热同步失败（保留旧快照={}）: {}", prev != null, this.lastError);
    }

    private String buildRuntimeUrl(Long sinceVersion) {
        String target;
        if (sysBaseUrl.endsWith("/api/v1/sys") && endpoint.startsWith("/api/v1/sys/")) {
            target = sysBaseUrl + endpoint.substring("/api/v1/sys".length());
        } else {
            target = sysBaseUrl + endpoint;
        }
        StringBuilder sb = new StringBuilder(target)
                .append("?subsystemCode=")
                .append(URLEncoder.encode(subsystemCode, StandardCharsets.UTF_8));
        if (projectId != null) {
            sb.append("&projectId=").append(URLEncoder.encode(projectId, StandardCharsets.UTF_8));
        }
        if (regionId != null) {
            sb.append("&regionId=").append(URLEncoder.encode(regionId, StandardCharsets.UTF_8));
        }
        if (sinceVersion != null && sinceVersion > 0L) {
            sb.append("&sinceVersion=").append(sinceVersion);
        }
        return sb.toString();
    }

    static String sanitizeSecrets(String raw, String... secrets) {
        String out = raw == null ? "" : raw;
        if (secrets != null) {
            for (String secret : secrets) {
                if (secret != null && !secret.isBlank()) {
                    out = out.replace(secret, "[REDACTED]");
                }
            }
        }
        out = BEARER_REDACT_PATTERN.matcher(out).replaceAll("Bearer [REDACTED]");
        out = SK_KEY_REDACT_PATTERN.matcher(out).replaceAll("sk-[REDACTED]");
        return clip(out, 200);
    }

    private static int resolveTimeoutMs(JsonNode data) {
        JsonNode msNode = data.get("timeoutMs");
        if (msNode != null && msNode.isNumber()) {
            return clampInt(msNode.asInt(55_000), 3_000, 300_000);
        }
        JsonNode secNode = data.get("timeoutSeconds");
        if (secNode != null && secNode.isNumber()) {
            return clampInt(secNode.asInt(55) * 1000, 3_000, 300_000);
        }
        return 55_000;
    }

    private static double parseBoundedDouble(JsonNode node, double def, double min, double max) {
        if (node == null || !node.isNumber()) {
            return def;
        }
        double v = node.asDouble(def);
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return def;
        }
        return Math.max(min, Math.min(max, v));
    }

    private static int parseBoundedInt(JsonNode node, int def, int min, int max) {
        if (node == null || !node.isNumber()) {
            return def;
        }
        return clampInt(node.asInt(def), min, max);
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static boolean isIpLiteral(String host) {
        return IPV4_LITERAL_PATTERN.matcher(host).matches() || host.contains(":");
    }

    private static boolean isNonPublicIpLiteral(String host) {
        try {
            InetAddress addr = InetAddress.getByName(host);
            if (addr.isAnyLocalAddress()
                    || addr.isLoopbackAddress()
                    || addr.isLinkLocalAddress()
                    || addr.isSiteLocalAddress()
                    || addr.isMulticastAddress()) {
                return true;
            }
            byte[] bytes = addr.getAddress();
            if (bytes.length == 4) {
                int b0 = bytes[0] & 0xFF;
                int b1 = bytes[1] & 0xFF;
                // 100.64.0.0/10 (CGNAT / 云内网) 或 0.0.0.0/8
                if (b0 == 0 || (b0 == 100 && b1 >= 64 && b1 <= 127)) {
                    return true;
                }
            } else if (bytes.length == 16) {
                // IPv6 ULA fc00::/7
                if ((bytes[0] & 0xFE) == 0xFC) {
                    return true;
                }
            }
            return false;
        } catch (Exception ex) {
            return true;
        }
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static Set<String> parseHostSet(String raw) {
        Set<String> set = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        for (String token : raw.split("[,;]")) {
            String h = stripIpv6Brackets(token.trim().toLowerCase(Locale.ROOT));
            if (!h.isEmpty()) {
                set.add(h);
            }
        }
        return Set.copyOf(set);
    }

    private static String resolveServiceToken(String primary, String legacy) {
        if (primary != null && !primary.isBlank()) {
            return primary.trim();
        }
        return legacy == null ? "" : legacy.trim();
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().replaceAll("/+$", "");
    }

    private static String normalizeEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_ENDPOINT;
        }
        String t = raw.trim();
        return t.startsWith("/") ? t : "/" + t;
    }

    private static String cleanScopeId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.trim();
        return SCOPE_ID_PATTERN.matcher(t).matches() ? t : null;
    }

    private static String textOr(JsonNode node, String field, String fallback) {
        JsonNode child = node == null ? null : node.get(field);
        if (child == null || child.isNull() || child.isMissingNode()) {
            return fallback;
        }
        String s = child.asText();
        return s == null ? fallback : s.trim();
    }

    private static String clip(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen);
    }
}
