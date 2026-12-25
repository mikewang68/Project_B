package com.bproject.safety.module.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * SYS 分层生效配置客户端（V2.2：消费 {@code GET /api/v1/sys/configs/effective}）。
 *
 * <p>遵循 {@code REGION_SYSTEM > PROJECT > GLOBAL} 继承规则；当 SYS 地址未配置、
 * 鉴权暂未放通或网络超时时无痛回退至 SCS 本地默认值，绝不阻塞主业务链路。</p>
 */
@Service
public class SysEffectiveConfigClient {
    private static final Logger log = LoggerFactory.getLogger(SysEffectiveConfigClient.class);
    private static final int MAX_CACHE_ENTRIES = 64;
    private static final String ID_REGEX = "^[A-Za-z0-9_-]{1,64}$";

    public static final String KEY_HEARTBEAT_MS = "monitor.heartbeat.intervalMs";
    public static final String KEY_REFRESH_MS = "monitor.refresh.intervalMs";
    public static final String KEY_OFFLINE_TIMEOUT_MS = "monitor.device.offlineTimeoutMs";
    public static final String KEY_SLOW_THRESHOLD_MS = "monitor.request.slowThresholdMs";
    /** 防碰撞预警距离阈值（米），默认 10.0。 */
    public static final String KEY_COLLISION_WARNING_M = "collision.distance.warningThresholdM";
    /** 防碰撞严重距离阈值（米），默认 6.0。 */
    public static final String KEY_COLLISION_SEVERE_M = "collision.distance.severeThresholdM";
    /** 防碰撞紧急距离阈值（米），默认 3.0。 */
    public static final String KEY_COLLISION_URGENT_M = "collision.distance.urgentThresholdM";
    /** 无规则命中时的防撞严重告警兜底距离阈值（米），默认 5.4。 */
    public static final String KEY_COLLISION_SEVERE_ALERT_M = "collision.distance.severeAlertThresholdM";
    /** 人员实时位置有效期（秒），默认 30。 */
    public static final String KEY_PERSONNEL_POSITION_TTL_S = "personnel.position.ttlSeconds";

    public static final double DEFAULT_COLLISION_WARNING_M = 10.0;
    public static final double DEFAULT_COLLISION_SEVERE_M = 6.0;
    public static final double DEFAULT_COLLISION_URGENT_M = 3.0;
    public static final double DEFAULT_COLLISION_SEVERE_ALERT_M = 5.4;
    public static final long DEFAULT_PERSONNEL_POSITION_TTL_S = 30L;

    private static final Map<String, String> LOCAL_DEFAULTS;

    static {
        Map<String, String> defaults = new LinkedHashMap<>();
        defaults.put(KEY_HEARTBEAT_MS, "5000");
        defaults.put(KEY_REFRESH_MS, "15000");
        defaults.put(KEY_OFFLINE_TIMEOUT_MS, "30000");
        defaults.put(KEY_SLOW_THRESHOLD_MS, "3000");
        defaults.put(KEY_COLLISION_WARNING_M, "10.0");
        defaults.put(KEY_COLLISION_SEVERE_M, "6.0");
        defaults.put(KEY_COLLISION_URGENT_M, "3.0");
        defaults.put(KEY_COLLISION_SEVERE_ALERT_M, "5.4");
        defaults.put(KEY_PERSONNEL_POSITION_TTL_S, "30");
        LOCAL_DEFAULTS = Collections.unmodifiableMap(defaults);
    }

    public record EffectiveConfigSnapshot(
            String projectId,
            String regionId,
            String subsystemCode,
            String source,
            Map<String, String> values,
            String refreshedAt) {
    }

    private record CacheEntry(EffectiveConfigSnapshot snapshot, long expiresAtMillis, boolean negative) {
    }

    private final String baseUrl;
    private final String serviceToken;
    private final String subsystemCode;
    private final Duration timeout;
    private final long cacheTtlMillis;
    private final long negativeCacheTtlMillis;
    private final ObjectMapper mapper;
    private final HttpClient http;
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, EffectiveConfigSnapshot> lastKnownGood = new ConcurrentHashMap<>();
    /** 记录每次 SYS 成功响应实际下发的键集合，防止 SYS 未预置某键时被 LOCAL_DEFAULTS 反杀本地配置。 */
    private final ConcurrentHashMap<String, java.util.Set<String>> remoteKeysByScope = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<EffectiveConfigSnapshot>> inflight = new ConcurrentHashMap<>();
    private final ExecutorService refreshExecutor;

    @Autowired
    public SysEffectiveConfigClient(
            @Value("${app.sys.base-url:}") String baseUrl,
            @Value("${app.security.iam-service-token:}") String serviceToken,
            @Value("${app.sys.subsystem-code:SCS}") String subsystemCode,
            @Value("${app.sys.timeout-ms:2000}") long timeoutMs,
            @Value("${app.sys.cache-ttl-seconds:30}") long cacheTtlSeconds,
            @Value("${app.sys.negative-cache-ttl-seconds:10}") long negativeCacheTtlSeconds,
            ObjectMapper mapper) {
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.serviceToken = serviceToken == null ? "" : serviceToken.trim();
        this.subsystemCode = (subsystemCode == null || subsystemCode.isBlank()) ? "SCS" : subsystemCode.trim();
        this.timeout = Duration.ofMillis(Math.max(300, Math.min(timeoutMs, 10_000)));
        this.cacheTtlMillis = Math.max(0L, cacheTtlSeconds) * 1000L;
        this.negativeCacheTtlMillis = Math.max(0L, Math.min(negativeCacheTtlSeconds, 300L)) * 1000L;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.refreshExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "sys-config-refresh");
            t.setDaemon(true);
            return t;
        });
    }

    /** 兼容旧 6 参构造（失败负缓存默认 10s）。 */
    public SysEffectiveConfigClient(
            String baseUrl,
            String serviceToken,
            String subsystemCode,
            long timeoutMs,
            long cacheTtlSeconds,
            ObjectMapper mapper) {
        this(baseUrl, serviceToken, subsystemCode, timeoutMs, cacheTtlSeconds, 10L, mapper);
    }

    @PreDestroy
    public void shutdown() {
        refreshExecutor.shutdownNow();
    }

    public boolean isConfigured() {
        return !baseUrl.isEmpty();
    }

    public void evictCache() {
        cache.clear();
        lastKnownGood.clear();
        remoteKeysByScope.clear();
    }

    /**
     * 热路径读取慢请求阈值：仅查已命中正向缓存，绝不在请求过滤器里触发同步外呼。
     */
    public long cachedSlowRequestThresholdMs(String projectId, String regionId) {
        String key = cacheKey(cleanId(projectId), cleanId(regionId));
        CacheEntry entry = cache.get(key);
        if (entry != null && !entry.negative() && entry.expiresAtMillis() > System.currentTimeMillis()) {
            return parsePositiveLong(entry.snapshot().values().get(KEY_SLOW_THRESHOLD_MS), 3000L);
        }
        return 3000L;
    }

    public EffectiveConfigSnapshot resolve(String projectId, String regionId, String bearerToken) {
        String p = cleanId(projectId);
        String r = cleanId(regionId);
        if (!isConfigured()) {
            return fallback(p, r, "LOCAL_DEFAULT");
        }

        String key = cacheKey(p, r);
        long now = System.currentTimeMillis();
        CacheEntry cached = cache.get(key);
        if (cached != null && cached.expiresAtMillis() > now) {
            if (cached.negative() || cacheTtlMillis > 0) {
                return cached.snapshot();
            }
        }
        return fetchCoalesced(key, p, r, bearerToken);
    }

    /**
     * 无 HTTP 会话上下文（机器 ingest / 1~5Hz 热路径 / 后台任务）按业务元组读取 SYS 配置：
     * <ul>
     *   <li>正向/负向缓存未过期时直接 O(1) 内存返回；</li>
     *   <li>缓存过期后采用 stale-while-revalidate：立即返回内存快照并在后台单飞异步刷新，绝不阻塞调用方；</li>
     *   <li>首次冷启动失败立即写入短期负缓存（默认 10s），彻底杜绝 SYS 抖动时的逐帧超时雪崩。</li>
     * </ul>
     */
    public EffectiveConfigSnapshot resolveForScope(String projectId, String regionId) {
        String p = cleanId(projectId);
        String r = cleanId(regionId);
        if (!isConfigured()) {
            return fallback(p, r, "LOCAL_DEFAULT");
        }

        String key = cacheKey(p, r);
        long now = System.currentTimeMillis();
        CacheEntry cached = cache.get(key);
        if (cached != null) {
            if (cached.expiresAtMillis() > now) {
                return cached.snapshot();
            }
            // 过期后非阻塞异步刷新，热路径立即可得最近可用快照或回退默认值
            triggerAsyncRefresh(key, p, r);
            EffectiveConfigSnapshot good = lastKnownGood.get(key);
            return good != null ? good : cached.snapshot();
        }
        return fetchCoalesced(key, p, r, null);
    }

    /** 后台定期预刷新活跃作用域的 SYS 配置，避免热路径踩到冷过期。 */
    @Scheduled(fixedDelayString = "${app.sys.background-refresh-ms:25000}")
    public void refreshActiveScopesInBackground() {
        if (!isConfigured() || cache.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<String, CacheEntry> entry : cache.entrySet()) {
            CacheEntry ce = entry.getValue();
            if (ce == null) continue;
            // 负缓存未到期时保持退避，不提前打爆不可达的 SYS
            if (ce.negative() && ce.expiresAtMillis() > now) continue;
            if (ce.expiresAtMillis() - now <= 5_000L) {
                EffectiveConfigSnapshot snap = ce.snapshot();
                triggerAsyncRefresh(entry.getKey(), snap.projectId(), snap.regionId());
            }
        }
    }

    private void triggerAsyncRefresh(String key, String projectId, String regionId) {
        if (refreshExecutor.isShutdown()) {
            return;
        }
        inflight.computeIfAbsent(key, k -> {
            CompletableFuture<EffectiveConfigSnapshot> future = new CompletableFuture<>();
            try {
                refreshExecutor.execute(() -> {
                    try {
                        future.complete(fetchAndCache(k, projectId, regionId, null));
                    } catch (Throwable ex) {
                        future.complete(fallback(projectId, regionId, "FALLBACK_UNAVAILABLE"));
                    } finally {
                        inflight.remove(k, future);
                    }
                });
            } catch (RuntimeException rejected) {
                future.complete(fallback(projectId, regionId, "FALLBACK_UNAVAILABLE"));
                inflight.remove(k, future);
            }
            return future;
        });
    }

    private EffectiveConfigSnapshot fetchCoalesced(String key, String projectId, String regionId, String bearerToken) {
        CompletableFuture<EffectiveConfigSnapshot> existing = inflight.get(key);
        if (existing != null) {
            return existing.join();
        }
        CompletableFuture<EffectiveConfigSnapshot> created = new CompletableFuture<>();
        CompletableFuture<EffectiveConfigSnapshot> prior = inflight.putIfAbsent(key, created);
        if (prior != null) {
            return prior.join();
        }
        try {
            EffectiveConfigSnapshot result = fetchAndCache(key, projectId, regionId, bearerToken);
            created.complete(result);
            return result;
        } catch (Throwable ex) {
            EffectiveConfigSnapshot fb = fallback(projectId, regionId, "FALLBACK_UNAVAILABLE");
            created.complete(fb);
            return fb;
        } finally {
            inflight.remove(key, created);
        }
    }

    private EffectiveConfigSnapshot fetchAndCache(String key, String projectId, String regionId, String bearerToken) {
        long now = System.currentTimeMillis();
        try {
            String url = buildEffectiveUrl(projectId, regionId);
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(timeout)
                    .header("Accept", "application/json")
                    .GET();
            if (bearerToken != null && !bearerToken.isBlank()) {
                req.header("Authorization", "Bearer " + bearerToken.trim());
            }
            if (!serviceToken.isEmpty()) {
                req.header("X-SSO-Service-Token", serviceToken);
            }

            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                log.debug("SYS effective config returned HTTP {} for project={} region={}, caching negative fallback",
                        resp.statusCode(), projectId, regionId);
                return storeNegativeFallback(key, projectId, regionId, "FALLBACK_HTTP_" + resp.statusCode(), now);
            }

            JsonNode root = mapper.readTree(resp.body());
            JsonNode payload = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
            if (root.has("code") && root.path("code").asInt(0) != 0) {
                return storeNegativeFallback(key, projectId, regionId, "FALLBACK_BIZ_ERROR", now);
            }

            Map<String, String> merged = new LinkedHashMap<>(LOCAL_DEFAULTS);
            java.util.Set<String> remoteKeys = new java.util.HashSet<>();
            JsonNode valuesNode = payload.path("values");
            if (valuesNode.isObject()) {
                valuesNode.fields().forEachRemaining(e -> {
                    if (e.getKey() != null && !e.getKey().isBlank() && !e.getValue().isNull()) {
                        String val = e.getValue().asText("");
                        merged.put(e.getKey(), val);
                        if (!val.isBlank()) {
                            remoteKeys.add(e.getKey());
                        }
                    }
                });
            }
            EffectiveConfigSnapshot snapshot = new EffectiveConfigSnapshot(
                    projectId, regionId, subsystemCode, "SYS", Collections.unmodifiableMap(merged), Instant.now().toString());
            remoteKeysByScope.put(key, Collections.unmodifiableSet(remoteKeys));
            if (cacheTtlMillis > 0) {
                putCacheEntry(key, new CacheEntry(snapshot, now + cacheTtlMillis, false));
            }
            lastKnownGood.put(key, snapshot);
            return snapshot;
        } catch (Exception ex) {
            log.debug("SYS effective config unavailable for project={} region={}: {}", projectId, regionId, ex.getMessage());
            return storeNegativeFallback(key, projectId, regionId, "FALLBACK_UNAVAILABLE", now);
        }
    }

    private EffectiveConfigSnapshot storeNegativeFallback(String key, String projectId, String regionId,
                                                          String source, long nowMillis) {
        EffectiveConfigSnapshot fb = fallback(projectId, regionId, source);
        if (negativeCacheTtlMillis > 0) {
            putCacheEntry(key, new CacheEntry(fb, nowMillis + negativeCacheTtlMillis, true));
        }
        return fb;
    }

    private void putCacheEntry(String key, CacheEntry entry) {
        if (cache.size() >= MAX_CACHE_ENTRIES && !cache.containsKey(key)) {
            cache.clear();
        }
        cache.put(key, entry);
    }

    /**
     * 读取防碰撞三级距离阈值（米）。强制单调递增约束（0.5 <= urgent < severe <= warning <= 100），
     * 若 SYS 配置缺失或数值倒挂/非法，自动回退对应本地默认，防止误配置导致风险等级失真。
     */
    public double[] collisionDistanceThresholds(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        double warning = parseBoundedDouble(v.get(KEY_COLLISION_WARNING_M), DEFAULT_COLLISION_WARNING_M, 0.5, 100.0);
        double severe = parseBoundedDouble(v.get(KEY_COLLISION_SEVERE_M), DEFAULT_COLLISION_SEVERE_M, 0.5, 100.0);
        double urgent = parseBoundedDouble(v.get(KEY_COLLISION_URGENT_M), DEFAULT_COLLISION_URGENT_M, 0.5, 100.0);
        if (!(urgent < severe && severe <= warning)) {
            warning = DEFAULT_COLLISION_WARNING_M;
            severe = DEFAULT_COLLISION_SEVERE_M;
            urgent = DEFAULT_COLLISION_URGENT_M;
        }
        return new double[]{warning, severe, urgent};
    }

    /** 读取防撞严重告警兜底距离阈值（米），默认 5.4（仅在规则未命中或规则阈值缺失时使用）。 */
    public double collisionSevereAlertThresholdM(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        return parseBoundedDouble(v.get(KEY_COLLISION_SEVERE_ALERT_M), DEFAULT_COLLISION_SEVERE_ALERT_M, 0.5, 50.0);
    }

    /** 读取人员位置有效期（秒），默认 30，允许范围 5~300 秒。 */
    public long personnelPositionTtlSeconds(String projectId, String regionId) {
        return personnelPositionTtlSeconds(projectId, regionId, DEFAULT_PERSONNEL_POSITION_TTL_S);
    }

    /**
     * 读取人员位置有效期（秒），支持传入调用方本地配置（如 app.personnel.position-ttl-seconds）：
     * 仅当 SYS 实际下发了该键且数值合法时覆盖本地配置；SYS 不可用或未预置该键时严格保留本地配置值。
     */
    public long personnelPositionTtlSeconds(String projectId, String regionId, long localFallbackSeconds) {
        long clampedFallback = Math.max(5L, Math.min(300L, localFallbackSeconds));
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        if (!"SYS".equals(snap.source())) {
            return clampedFallback;
        }
        String key = cacheKey(cleanId(projectId), cleanId(regionId));
        java.util.Set<String> remoteKeys = remoteKeysByScope.get(key);
        if (remoteKeys == null || !remoteKeys.contains(KEY_PERSONNEL_POSITION_TTL_S)) {
            return clampedFallback;
        }
        Map<String, String> v = snap.values();
        return (long) parseBoundedDouble(v == null ? null : v.get(KEY_PERSONNEL_POSITION_TTL_S),
                (double) clampedFallback, 5.0, 300.0);
    }

    private static double parseBoundedDouble(String raw, double defaultVal, double min, double max) {
        if (raw == null || raw.isBlank()) return defaultVal;
        try {
            double parsed = Double.parseDouble(raw.trim());
            if (Double.isNaN(parsed) || Double.isInfinite(parsed) || parsed < min || parsed > max) {
                return defaultVal;
            }
            return parsed;
        } catch (NumberFormatException ignored) {
            return defaultVal;
        }
    }

    private EffectiveConfigSnapshot fallback(String projectId, String regionId, String source) {
        return new EffectiveConfigSnapshot(
                projectId, regionId, subsystemCode, source, LOCAL_DEFAULTS, Instant.now().toString());
    }

    private String buildEffectiveUrl(String projectId, String regionId) {
        String endpoint = baseUrl.endsWith("/api/v1/sys")
                ? baseUrl + "/configs/effective"
                : baseUrl + "/api/v1/sys/configs/effective";
        StringBuilder sb = new StringBuilder(endpoint)
                .append("?subsystemCode=")
                .append(URLEncoder.encode(subsystemCode, StandardCharsets.UTF_8));
        if (projectId != null) {
            sb.append("&projectId=").append(URLEncoder.encode(projectId, StandardCharsets.UTF_8));
        }
        if (regionId != null) {
            sb.append("&regionId=").append(URLEncoder.encode(regionId, StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private String cacheKey(String projectId, String regionId) {
        return (projectId == null ? "*" : projectId) + "|" + (regionId == null ? "*" : regionId) + "|" + subsystemCode;
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        return raw.trim().replaceAll("/+$", "");
    }

    private static String cleanId(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || !trimmed.matches(ID_REGEX)) {
            return null;
        }
        return trimmed;
    }

    private static long parsePositiveLong(String raw, long defaultVal) {
        if (raw == null || raw.isBlank()) return defaultVal;
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed > 0 ? parsed : defaultVal;
        } catch (NumberFormatException ignored) {
            return defaultVal;
        }
    }
}
