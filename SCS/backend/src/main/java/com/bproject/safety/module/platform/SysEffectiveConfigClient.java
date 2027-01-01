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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * SYS 分层生效配置客户端（第 26 次组会契约一：默认消费业务隔离专口
 * {@code GET /api/v1/sys/configs/business-params}，并向后兼容 {@code /configs/effective}）。
 *
 * <p>遵循 {@code REGION_SYSTEM > PROJECT > GLOBAL} 继承规则；独立优先使用 {@code app.sys.service-token}，
 * 为空时平滑回退 {@code app.security.iam-service-token}；当 SYS 地址未配置、鉴权暂未放通或网络超时时
 * 无痛回退至 SCS 本地默认值，绝不阻塞主业务链路。</p>
 */
@Service
public class SysEffectiveConfigClient {
    private static final Logger log = LoggerFactory.getLogger(SysEffectiveConfigClient.class);
    private static final int MAX_CACHE_ENTRIES = 64;
    private static final String ID_REGEX = "^[A-Za-z0-9_-]{1,64}$";
    public static final String DEFAULT_CONFIG_ENDPOINT = "/api/v1/sys/configs/business-params";

    public static final String KEY_HEARTBEAT_MS = "monitor.heartbeat.intervalMs";
    public static final String KEY_REFRESH_MS = "monitor.refresh.intervalMs";
    public static final String KEY_OFFLINE_TIMEOUT_MS = "monitor.device.offlineTimeoutMs";
    public static final String KEY_SLOW_THRESHOLD_MS = "monitor.request.slowThresholdMs";

    /** 7 项线上已生效 scs.* 主键（契约一标准命名空间）。 */
    public static final String KEY_SCS_COLLISION_WARNING_M = "scs.collision.distance.warningThresholdM";
    public static final String KEY_SCS_COLLISION_SEVERE_M = "scs.collision.distance.severeThresholdM";
    public static final String KEY_SCS_COLLISION_URGENT_M = "scs.collision.distance.urgentThresholdM";
    public static final String KEY_SCS_COLLISION_SEVERE_ALERT_M = "scs.collision.distance.severeAlertThresholdM";
    public static final String KEY_SCS_PERSONNEL_POSITION_TTL_S = "scs.personnel.position.ttlSeconds";
    public static final String KEY_SCS_ALARM_PUSH_MIN_LEVEL = "scs.alarm.pushMinLevel";
    public static final String KEY_SCS_DTS_PUSH_MIN_LEVEL = "scs.dts.pushMinLevel";

    /** 旧无前缀键（平滑兼容次级兜底）。 */
    public static final String KEY_COLLISION_WARNING_M = "collision.distance.warningThresholdM";
    public static final String KEY_COLLISION_SEVERE_M = "collision.distance.severeThresholdM";
    public static final String KEY_COLLISION_URGENT_M = "collision.distance.urgentThresholdM";
    public static final String KEY_COLLISION_SEVERE_ALERT_M = "collision.distance.severeAlertThresholdM";
    public static final String KEY_PERSONNEL_POSITION_TTL_S = "personnel.position.ttlSeconds";

    /** 视频监控公共参数键（契约一 & 契约三 & 第 27 次组会动态扩展）。 */
    public static final String KEY_VIDEO_PRE_EVENT_SEC = "video.record.preEventSec";
    public static final String KEY_VIDEO_POST_EVENT_SEC = "video.record.postEventSec";
    public static final String KEY_VIDEO_LIVE_PROFILE = "video.live.profile";
    public static final String KEY_VIDEO_PREFER_PROTOCOL = "video.stream.preferProtocol";
    public static final String KEY_VIDEO_CAMERA_TOTAL_COUNT = "video.camera.totalCount";
    public static final String KEY_VIDEO_CAMERA_MAPPINGS_JSON = "video.camera.mappingsJson";
    public static final String KEY_VIDEO_RECORD_SEGMENT_DURATION_SEC = "video.record.segmentDurationSec";
    public static final String KEY_VIDEO_RECORD_NAMING_PATTERN = "video.record.namingPattern";

    public static final double DEFAULT_COLLISION_WARNING_M = 10.0;
    public static final double DEFAULT_COLLISION_SEVERE_M = 6.0;
    public static final double DEFAULT_COLLISION_URGENT_M = 3.0;
    public static final double DEFAULT_COLLISION_SEVERE_ALERT_M = 5.4;
    public static final long DEFAULT_PERSONNEL_POSITION_TTL_S = 30L;
    public static final String DEFAULT_ALARM_PUSH_MIN_LEVEL = AlertLevelCompat.SYS_WARNING;
    public static final String DEFAULT_DTS_PUSH_MIN_LEVEL = AlertLevelCompat.SYS_WARNING;
    public static final long DEFAULT_VIDEO_PRE_EVENT_SEC = 15L;
    public static final long DEFAULT_VIDEO_POST_EVENT_SEC = 30L;
    public static final String DEFAULT_VIDEO_LIVE_PROFILE = "SUB";
    public static final String DEFAULT_VIDEO_PREFER_PROTOCOL = "WEBRTC";
    public static final int DEFAULT_VIDEO_CAMERA_TOTAL_COUNT = 8;
    public static final int MIN_VIDEO_CAMERA_TOTAL_COUNT = 1;
    public static final int MAX_VIDEO_CAMERA_TOTAL_COUNT = 64;
    public static final int MAX_VIDEO_CAMERA_MAPPINGS_JSON_LENGTH = 32_000;
    public static final int DEFAULT_VIDEO_RECORD_SEGMENT_DURATION_SEC = 180;
    public static final int MIN_VIDEO_RECORD_SEGMENT_DURATION_SEC = 60;
    public static final int MAX_VIDEO_RECORD_SEGMENT_DURATION_SEC = 600;
    public static final String DEFAULT_VIDEO_RECORD_NAMING_PATTERN = "{cameraCode}_{startCST}_{endCST}.mp4";

    private static final Pattern VIDEO_CAM_CODE_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");
    private static final Pattern VIDEO_DEV_CODE_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{1,64}$");
    private static final Pattern RAW_RTSP_OR_CRED_URL_PATTERN =
            Pattern.compile("(?i)(rtsps?://|[a-z][a-z0-9+.-]*://[^\\s/@\"']+:[^\\s/@\"']*@)");
    private static final Pattern EMBEDDED_SECRET_KEY_PATTERN = Pattern.compile(
            "(?i:password|passwd|secret|token|credential|private[_-]?key|api[_-]?key|access[_-]?key|auth[_-]?(?:key|token|secret))"
                    + "|(?:^|[_.-]|(?<=[a-z0-9]))(?i:pwd|jwt|ticket|signature)(?:$|[_.-]|(?=[A-Z0-9]))");
    private static final Pattern SK_TOKEN_PATTERN = Pattern.compile("(?i)(?:^|[^A-Za-z0-9])sk-[A-Za-z0-9_-]{4,}");
    private static final Pattern VIDEO_SENSITIVE_QUERY_PATTERN = Pattern.compile(
            "(?i)(?:[?&;#])(?:[^=&;#]*(?:password|passwd|pwd|token|secret|signature|credential|ticket|jwt|api[_-]?key|access[_-]?key|auth)[^=&;#]*"
                    + "|key|sig|sign|ak|sk)(?:=|[&;#]|$)");
    private static final Pattern VIDEO_NAMING_ALLOWED_PATTERN = Pattern.compile("^[A-Za-z0-9_{}.+-]{5,128}$");

    private static final Map<String, String> LEGACY_KEY_PAIRS = Map.of(
            KEY_SCS_COLLISION_WARNING_M, KEY_COLLISION_WARNING_M,
            KEY_SCS_COLLISION_SEVERE_M, KEY_COLLISION_SEVERE_M,
            KEY_SCS_COLLISION_URGENT_M, KEY_COLLISION_URGENT_M,
            KEY_SCS_COLLISION_SEVERE_ALERT_M, KEY_COLLISION_SEVERE_ALERT_M,
            KEY_SCS_PERSONNEL_POSITION_TTL_S, KEY_PERSONNEL_POSITION_TTL_S);

    private static final Map<String, String> LOCAL_DEFAULTS;

    static {
        Map<String, String> defaults = new LinkedHashMap<>();
        defaults.put(KEY_HEARTBEAT_MS, "5000");
        defaults.put(KEY_REFRESH_MS, "15000");
        defaults.put(KEY_OFFLINE_TIMEOUT_MS, "30000");
        defaults.put(KEY_SLOW_THRESHOLD_MS, "3000");
        defaults.put(KEY_SCS_COLLISION_WARNING_M, "10.0");
        defaults.put(KEY_SCS_COLLISION_SEVERE_M, "6.0");
        defaults.put(KEY_SCS_COLLISION_URGENT_M, "3.0");
        defaults.put(KEY_SCS_COLLISION_SEVERE_ALERT_M, "5.4");
        defaults.put(KEY_SCS_PERSONNEL_POSITION_TTL_S, "30");
        defaults.put(KEY_SCS_ALARM_PUSH_MIN_LEVEL, DEFAULT_ALARM_PUSH_MIN_LEVEL);
        defaults.put(KEY_SCS_DTS_PUSH_MIN_LEVEL, DEFAULT_DTS_PUSH_MIN_LEVEL);
        defaults.put(KEY_COLLISION_WARNING_M, "10.0");
        defaults.put(KEY_COLLISION_SEVERE_M, "6.0");
        defaults.put(KEY_COLLISION_URGENT_M, "3.0");
        defaults.put(KEY_COLLISION_SEVERE_ALERT_M, "5.4");
        defaults.put(KEY_PERSONNEL_POSITION_TTL_S, "30");
        defaults.put(KEY_VIDEO_PRE_EVENT_SEC, "15");
        defaults.put(KEY_VIDEO_POST_EVENT_SEC, "30");
        defaults.put(KEY_VIDEO_LIVE_PROFILE, DEFAULT_VIDEO_LIVE_PROFILE);
        defaults.put(KEY_VIDEO_PREFER_PROTOCOL, DEFAULT_VIDEO_PREFER_PROTOCOL);
        defaults.put(KEY_VIDEO_CAMERA_TOTAL_COUNT, String.valueOf(DEFAULT_VIDEO_CAMERA_TOTAL_COUNT));
        defaults.put(KEY_VIDEO_CAMERA_MAPPINGS_JSON, "");
        defaults.put(KEY_VIDEO_RECORD_SEGMENT_DURATION_SEC, String.valueOf(DEFAULT_VIDEO_RECORD_SEGMENT_DURATION_SEC));
        defaults.put(KEY_VIDEO_RECORD_NAMING_PATTERN, DEFAULT_VIDEO_RECORD_NAMING_PATTERN);
        LOCAL_DEFAULTS = Collections.unmodifiableMap(defaults);
    }

    public record EffectiveConfigSnapshot(
            String projectId,
            String regionId,
            String subsystemCode,
            String source,
            Map<String, String> values,
            String refreshedAt,
            Long configVersion) {
        public EffectiveConfigSnapshot(
                String projectId,
                String regionId,
                String subsystemCode,
                String source,
                Map<String, String> values,
                String refreshedAt) {
            this(projectId, regionId, subsystemCode, source, values, refreshedAt, null);
        }
    }

    /** SYS video.camera.mappingsJson 单条摄像头动态映射定义（第 27 次组会契约）。 */
    public record VideoCameraMapping(
            String cameraCode,
            String nameZh,
            String nameEn,
            String areaCode,
            List<String> deviceCodes,
            boolean enabled,
            Double cadX,
            Double cadY,
            Double cadZ) {
    }

    /** SYS 动态视频监控参数综合视图（拆分 totalCount / mappingsJson 作用域覆盖判定与 DEGRADED_LAST_KNOWN_GOOD 保底）。 */
    public record VideoDynamicConfig(
            int totalCount,
            List<VideoCameraMapping> mappings,
            int segmentDurationSec,
            String namingPattern,
            boolean totalCountFromRemote,
            boolean mappingsFromRemote,
            boolean totalCountScopedOverride,
            boolean mappingsScopedOverride,
            String totalCountScopeKind,
            String mappingsScopeKind,
            String source) {
        /** 兼容既有 8 参构造。 */
        public VideoDynamicConfig(
                int totalCount,
                List<VideoCameraMapping> mappings,
                int segmentDurationSec,
                String namingPattern,
                boolean totalCountFromRemote,
                boolean mappingsFromRemote,
                boolean scopedOverride,
                String source) {
            this(totalCount, mappings, segmentDurationSec, namingPattern,
                    totalCountFromRemote, mappingsFromRemote,
                    scopedOverride, scopedOverride, null, null, source);
        }

        /** 兼容聚合判定：任一键存在项目/区域级覆盖。 */
        public boolean scopedOverride() {
            return totalCountScopedOverride || mappingsScopedOverride;
        }
    }

    private record CacheEntry(EffectiveConfigSnapshot snapshot, long expiresAtMillis, boolean negative) {
    }

    private record ScopeCacheState(
            CacheEntry cacheEntry,
            EffectiveConfigSnapshot lastKnownGood,
            Set<String> remoteKeys,
            Map<String, String> remoteScopeKinds) {
    }

    public record HealthSnapshot(
            boolean configured,
            int cachedScopes,
            int positiveScopes,
            int degradedScopes,
            int failedScopes,
            Long lastLatencyMs,
            Instant lastCheckedAt) {
    }

    public static final String SOURCE_DEGRADED_LAST_KNOWN_GOOD = "DEGRADED_LAST_KNOWN_GOOD";

    private final String baseUrl;
    private final String serviceToken;
    private final String configEndpoint;
    private final String subsystemCode;
    private final Duration timeout;
    private final long cacheTtlMillis;
    private final long negativeCacheTtlMillis;
    private final ObjectMapper mapper;
    private final HttpClient http;
    private final Object cacheLock = new Object();
    private volatile Long lastLatencyMs;
    private volatile Instant lastCheckedAt;
    /** 有界 LRU（按访问顺序淘汰）：统一收敛正向/负向缓存、lastKnownGood 与 remoteKeys，防止无界增长与全表 clear 抖动。 */
    private final Map<String, ScopeCacheState> scopeCache = new LinkedHashMap<>(MAX_CACHE_ENTRIES, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ScopeCacheState> eldest) {
            return size() > MAX_CACHE_ENTRIES;
        }
    };
    private final ConcurrentHashMap<String, CompletableFuture<EffectiveConfigSnapshot>> inflight = new ConcurrentHashMap<>();
    private final ExecutorService refreshExecutor;

    @Autowired
    public SysEffectiveConfigClient(
            @Value("${app.sys.base-url:}") String baseUrl,
            @Value("${app.sys.service-token:}") String sysServiceToken,
            @Value("${app.security.iam-service-token:}") String legacyIamServiceToken,
            @Value("${app.sys.config-endpoint:" + DEFAULT_CONFIG_ENDPOINT + "}") String configEndpoint,
            @Value("${app.sys.subsystem-code:SCS}") String subsystemCode,
            @Value("${app.sys.timeout-ms:2000}") long timeoutMs,
            @Value("${app.sys.cache-ttl-seconds:30}") long cacheTtlSeconds,
            @Value("${app.sys.negative-cache-ttl-seconds:10}") long negativeCacheTtlSeconds,
            ObjectMapper mapper) {
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.serviceToken = resolveServiceToken(sysServiceToken, legacyIamServiceToken);
        this.configEndpoint = normalizeEndpoint(configEndpoint);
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

    /** 兼容旧 7 参构造（默认走业务隔离专口 /api/v1/sys/configs/business-params）。 */
    public SysEffectiveConfigClient(
            String baseUrl,
            String serviceToken,
            String subsystemCode,
            long timeoutMs,
            long cacheTtlSeconds,
            long negativeCacheTtlSeconds,
            ObjectMapper mapper) {
        this(baseUrl, serviceToken, "", DEFAULT_CONFIG_ENDPOINT, subsystemCode,
                timeoutMs, cacheTtlSeconds, negativeCacheTtlSeconds, mapper);
    }

    /** 兼容旧 6 参构造（失败负缓存默认 10s，默认走业务隔离专口）。 */
    public SysEffectiveConfigClient(
            String baseUrl,
            String serviceToken,
            String subsystemCode,
            long timeoutMs,
            long cacheTtlSeconds,
            ObjectMapper mapper) {
        this(baseUrl, serviceToken, "", DEFAULT_CONFIG_ENDPOINT, subsystemCode,
                timeoutMs, cacheTtlSeconds, 10L, mapper);
    }

    @PreDestroy
    public void shutdown() {
        refreshExecutor.shutdownNow();
    }

    public boolean isConfigured() {
        return !baseUrl.isEmpty();
    }

    /** 当前生效的配置专口路径（便于诊断与单测验证）。 */
    public String configEndpoint() {
        return configEndpoint;
    }

    public void evictCache() {
        synchronized (cacheLock) {
            scopeCache.clear();
        }
    }

    /** 当前有界 LRU 缓存的作用域条目数（仅供监控与单测断言）。 */
    public int cachedScopeCount() {
        synchronized (cacheLock) {
            return scopeCache.size();
        }
    }

    /** 只读运行态健康快照（纯内存 O(1) 读取，绝不发起任何外部 HTTP 请求）。 */
    public HealthSnapshot healthSnapshot() {
        int total;
        int positive = 0;
        int degraded = 0;
        int failed = 0;
        synchronized (cacheLock) {
            total = scopeCache.size();
            for (ScopeCacheState st : scopeCache.values()) {
                if (st == null) {
                    continue;
                }
                CacheEntry entry = st.cacheEntry();
                if (entry != null && entry.negative()) {
                    if (st.lastKnownGood() != null) {
                        degraded++;
                    } else {
                        failed++;
                    }
                } else if (st.lastKnownGood() != null || (entry != null && !entry.negative())) {
                    positive++;
                }
            }
        }
        return new HealthSnapshot(isConfigured(), total, positive, degraded, failed, lastLatencyMs, lastCheckedAt);
    }

    private ScopeCacheState getScopeState(String key) {
        synchronized (cacheLock) {
            return scopeCache.get(key);
        }
    }

    /**
     * 热路径读取慢请求阈值：仅查已命中正向缓存或 lastKnownGood，绝不在请求过滤器里触发同步外呼。
     */
    public long cachedSlowRequestThresholdMs(String projectId, String regionId) {
        String key = cacheKey(cleanId(projectId), cleanId(regionId));
        ScopeCacheState state = getScopeState(key);
        if (state == null) {
            return 3000L;
        }
        CacheEntry entry = state.cacheEntry();
        if (entry != null && !entry.negative() && entry.expiresAtMillis() > System.currentTimeMillis()) {
            return parsePositiveLong(entry.snapshot().values().get(KEY_SLOW_THRESHOLD_MS), 3000L);
        }
        if (state.lastKnownGood() != null) {
            return parsePositiveLong(state.lastKnownGood().values().get(KEY_SLOW_THRESHOLD_MS), 3000L);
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
        ScopeCacheState state = getScopeState(key);
        CacheEntry cached = state == null ? null : state.cacheEntry();
        if (cached != null && cached.expiresAtMillis() > now) {
            if (cached.negative()) {
                return state.lastKnownGood() != null ? degradedFromGood(state.lastKnownGood()) : cached.snapshot();
            }
            if (cacheTtlMillis > 0) {
                return cached.snapshot();
            }
        }
        return fetchCoalesced(key, p, r, bearerToken);
    }

    /**
     * 无 HTTP 会话上下文（机器 ingest / 1~5Hz 热路径 / 后台任务）按业务元组读取 SYS 配置：
     * <ul>
     *   <li>正向缓存未过期时直接 O(1) 内存返回；</li>
     *   <li>负向退避窗口内若存在 {@code lastKnownGood}，严格优先返回 {@code lastKnownGood} 而非硬编码 FALLBACK，保住站场自定义阈值；</li>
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
        ScopeCacheState state = getScopeState(key);
        CacheEntry cached = state == null ? null : state.cacheEntry();
        if (cached != null) {
            if (cached.expiresAtMillis() > now) {
                if (cached.negative() && state.lastKnownGood() != null) {
                    return degradedFromGood(state.lastKnownGood());
                }
                return cached.snapshot();
            }
            // 过期后非阻塞异步刷新，热路径立即可得最近可用快照或回退默认值
            triggerAsyncRefresh(key, p, r);
            EffectiveConfigSnapshot good = state.lastKnownGood();
            return good != null ? good : cached.snapshot();
        }
        return fetchCoalesced(key, p, r, null);
    }

    /** 后台定期预刷新活跃作用域的 SYS 配置，避免热路径踩到冷过期。 */
    @Scheduled(fixedDelayString = "${app.sys.background-refresh-ms:25000}")
    public void refreshActiveScopesInBackground() {
        if (!isConfigured()) {
            return;
        }
        Map<String, ScopeCacheState> snapshotEntries;
        synchronized (cacheLock) {
            if (scopeCache.isEmpty()) {
                return;
            }
            snapshotEntries = new LinkedHashMap<>(scopeCache);
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<String, ScopeCacheState> entry : snapshotEntries.entrySet()) {
            ScopeCacheState st = entry.getValue();
            CacheEntry ce = st == null ? null : st.cacheEntry();
            if (ce == null) continue;
            // 负缓存未到期时保持退避，不提前打爆不可达的 SYS
            if (ce.negative() && ce.expiresAtMillis() > now) continue;
            if (ce.expiresAtMillis() - now <= 5_000L) {
                EffectiveConfigSnapshot snap = st.lastKnownGood() != null ? st.lastKnownGood() : ce.snapshot();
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
            } catch (RejectedExecutionException rejected) {
                return null;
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
        long startNs = System.nanoTime();
        try {
            String url = buildEffectiveUrl(projectId, regionId);
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(timeout)
                    .header("Accept", "application/json")
                    .GET();
            if (!serviceToken.isEmpty()) {
                req.header("X-SSO-Service-Token", serviceToken);
            } else if (bearerToken != null && !bearerToken.isBlank()) {
                req.header("Authorization", "Bearer " + bearerToken.trim());
            }

            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            this.lastLatencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            this.lastCheckedAt = Instant.now();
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

            Long configVersion = payload.hasNonNull("configVersion") && payload.get("configVersion").canConvertToLong()
                    ? payload.get("configVersion").asLong() : null;

            Map<String, String> merged = new LinkedHashMap<>(LOCAL_DEFAULTS);
            Set<String> remoteKeys = new HashSet<>();
            Map<String, String> remoteScopeKinds = new LinkedHashMap<>();

            // 先兼容解析 items 数组（[{key, value, scopeKind, ...}]），再覆盖 values 映射（同名以 values 为准）
            JsonNode itemsNode = payload.path("items");
            if (itemsNode.isArray()) {
                for (JsonNode item : itemsNode) {
                    String itemKey = item.path("key").asText("").trim();
                    if (!itemKey.isEmpty() && item.has("value") && !item.get("value").isNull()) {
                        String val = item.get("value").asText("");
                        merged.put(itemKey, val);
                        if (!val.isBlank()) {
                            remoteKeys.add(itemKey);
                        }
                        String scopeKind = item.path("scopeKind").asText("").trim().toUpperCase(Locale.ROOT);
                        if (!scopeKind.isEmpty()) {
                            remoteScopeKinds.put(itemKey, scopeKind);
                        }
                    }
                }
            }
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

            // 双向别名同步：避免仅下发 scs.* 或仅下发旧无前缀键时，被另一侧 LOCAL_DEFAULTS 覆盖误读
            for (Map.Entry<String, String> pair : LEGACY_KEY_PAIRS.entrySet()) {
                String primaryKey = pair.getKey();
                String legacyKey = pair.getValue();
                boolean hasPrimary = remoteKeys.contains(primaryKey);
                boolean hasLegacy = remoteKeys.contains(legacyKey);
                if (hasPrimary && !hasLegacy) {
                    merged.put(legacyKey, merged.get(primaryKey));
                } else if (!hasPrimary && hasLegacy) {
                    merged.put(primaryKey, merged.get(legacyKey));
                }
            }

            EffectiveConfigSnapshot snapshot = new EffectiveConfigSnapshot(
                    projectId, regionId, subsystemCode, "SYS",
                    Collections.unmodifiableMap(merged), Instant.now().toString(), configVersion);
            Set<String> immutableRemoteKeys = Collections.unmodifiableSet(remoteKeys);
            Map<String, String> immutableRemoteScopeKinds = Collections.unmodifiableMap(remoteScopeKinds);
            CacheEntry positiveEntry = cacheTtlMillis > 0
                    ? new CacheEntry(snapshot, now + cacheTtlMillis, false)
                    : null;
            synchronized (cacheLock) {
                scopeCache.put(key, new ScopeCacheState(positiveEntry, snapshot, immutableRemoteKeys, immutableRemoteScopeKinds));
            }
            return snapshot;
        } catch (Exception ex) {
            this.lastLatencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            this.lastCheckedAt = Instant.now();
            log.debug("SYS effective config unavailable for project={} region={}: {}", projectId, regionId, ex.getMessage());
            return storeNegativeFallback(key, projectId, regionId, "FALLBACK_UNAVAILABLE", now);
        }
    }

    private EffectiveConfigSnapshot storeNegativeFallback(String key, String projectId, String regionId,
                                                          String source, long nowMillis) {
        EffectiveConfigSnapshot fb = fallback(projectId, regionId, source);
        EffectiveConfigSnapshot good;
        synchronized (cacheLock) {
            ScopeCacheState prev = scopeCache.get(key);
            good = prev == null ? null : prev.lastKnownGood();
            Set<String> prevRemoteKeys = prev == null ? null : prev.remoteKeys();
            Map<String, String> prevScopeKinds = prev == null ? null : prev.remoteScopeKinds();
            CacheEntry negEntry = negativeCacheTtlMillis > 0
                    ? new CacheEntry(fb, nowMillis + negativeCacheTtlMillis, true)
                    : (prev == null ? null : prev.cacheEntry());
            if (negEntry != null || good != null || prevRemoteKeys != null) {
                scopeCache.put(key, new ScopeCacheState(negEntry, good, prevRemoteKeys, prevScopeKinds));
            }
        }
        return good != null ? degradedFromGood(good) : fb;
    }

    private static EffectiveConfigSnapshot degradedFromGood(EffectiveConfigSnapshot good) {
        return new EffectiveConfigSnapshot(
                good.projectId(), good.regionId(), good.subsystemCode(),
                SOURCE_DEGRADED_LAST_KNOWN_GOOD, good.values(), good.refreshedAt(), good.configVersion());
    }

    private static boolean isSysBackedSource(String source) {
        return "SYS".equals(source) || SOURCE_DEGRADED_LAST_KNOWN_GOOD.equals(source);
    }

    /**
     * 读取防碰撞三级距离阈值（米）。优先消费 {@code scs.collision.distance.*}，
     * 兼容旧无前缀 {@code collision.distance.*}；强制单调递增约束（0.5 <= urgent < severe <= warning <= 100），
     * 若 SYS 配置缺失或数值倒挂/非法，自动回退本地默认 10/6/3。
     */
    public double[] collisionDistanceThresholds(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        Set<String> remote = remoteKeysFor(projectId, regionId);
        double warning = parseBoundedDouble(
                lookupValue(v, remote, KEY_SCS_COLLISION_WARNING_M, KEY_COLLISION_WARNING_M),
                DEFAULT_COLLISION_WARNING_M, 0.5, 100.0);
        double severe = parseBoundedDouble(
                lookupValue(v, remote, KEY_SCS_COLLISION_SEVERE_M, KEY_COLLISION_SEVERE_M),
                DEFAULT_COLLISION_SEVERE_M, 0.5, 100.0);
        double urgent = parseBoundedDouble(
                lookupValue(v, remote, KEY_SCS_COLLISION_URGENT_M, KEY_COLLISION_URGENT_M),
                DEFAULT_COLLISION_URGENT_M, 0.5, 100.0);
        if (!(urgent < severe && severe <= warning)) {
            warning = DEFAULT_COLLISION_WARNING_M;
            severe = DEFAULT_COLLISION_SEVERE_M;
            urgent = DEFAULT_COLLISION_URGENT_M;
        }
        return new double[]{warning, severe, urgent};
    }

    /** 读取防撞严重告警兜底距离阈值（米），默认 5.4（优先 scs.*，兼容旧无前缀键），并联合钳制在 [urgentM, severeM] 区间内。 */
    public double collisionSevereAlertThresholdM(String projectId, String regionId) {
        double[] d = collisionDistanceThresholds(projectId, regionId);
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        Set<String> remote = remoteKeysFor(projectId, regionId);
        double raw = parseBoundedDouble(
                lookupValue(v, remote, KEY_SCS_COLLISION_SEVERE_ALERT_M, KEY_COLLISION_SEVERE_ALERT_M),
                DEFAULT_COLLISION_SEVERE_ALERT_M, 0.5, 100.0);
        return Math.max(d[2], Math.min(d[1], raw));
    }

    /** 读取人员位置有效期（秒），默认 30，允许范围 5~300 秒。 */
    public long personnelPositionTtlSeconds(String projectId, String regionId) {
        return personnelPositionTtlSeconds(projectId, regionId, DEFAULT_PERSONNEL_POSITION_TTL_S);
    }

    /**
     * 读取人员位置有效期（秒），支持传入调用方本地配置（如 app.personnel.position-ttl-seconds）：
     * 优先读 {@code scs.personnel.position.ttlSeconds}，兼容旧键 {@code personnel.position.ttlSeconds}；
     * 仅当 SYS 实际下发了任一键且数值合法时覆盖本地配置；SYS 不可用或未预置时严格保留本地配置值。
     */
    public long personnelPositionTtlSeconds(String projectId, String regionId, long localFallbackSeconds) {
        long clampedFallback = Math.max(5L, Math.min(300L, localFallbackSeconds));
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        if (!isSysBackedSource(snap.source())) {
            return clampedFallback;
        }
        Set<String> remoteKeys = remoteKeysFor(projectId, regionId);
        if (remoteKeys == null
                || (!remoteKeys.contains(KEY_SCS_PERSONNEL_POSITION_TTL_S)
                && !remoteKeys.contains(KEY_PERSONNEL_POSITION_TTL_S))) {
            return clampedFallback;
        }
        Map<String, String> v = snap.values();
        String raw = lookupValue(v, remoteKeys, KEY_SCS_PERSONNEL_POSITION_TTL_S, KEY_PERSONNEL_POSITION_TTL_S);
        return (long) parseBoundedDouble(raw, (double) clampedFallback, 5.0, 300.0);
    }

    /** 读取告警推送最低级别（{@code scs.alarm.pushMinLevel}，默认 {@code WARNING}）。 */
    public String alarmPushMinLevel(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        String normalized = AlertLevelCompat.toSysLevel(v.get(KEY_SCS_ALARM_PUSH_MIN_LEVEL));
        return normalized != null ? normalized : DEFAULT_ALARM_PUSH_MIN_LEVEL;
    }

    /** 读取 DTS 三维大屏强制弹窗最低级别（{@code scs.dts.pushMinLevel}，默认 {@code WARNING}）。 */
    public String dtsPushMinLevel(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        String normalized = AlertLevelCompat.toSysLevel(v.get(KEY_SCS_DTS_PUSH_MIN_LEVEL));
        return normalized != null ? normalized : DEFAULT_DTS_PUSH_MIN_LEVEL;
    }

    /** 判断告警风险级别是否达到告警推送最低门槛（1:1 兼容 INFO/NORMAL/LOW ~ CRITICAL/URGENT）。 */
    public boolean isAlarmPushEligible(String riskOrSeverity, String projectId, String regionId) {
        return AlertLevelCompat.meetsMinLevel(riskOrSeverity, alarmPushMinLevel(projectId, regionId));
    }

    /** 判断告警风险级别是否达到 DTS 三维大屏弹窗最低门槛（低于门槛仍保留在列表，仅不强制弹窗）。 */
    public boolean isDtsPopupEligible(String riskOrSeverity, String projectId, String regionId) {
        return AlertLevelCompat.meetsMinLevel(riskOrSeverity, dtsPushMinLevel(projectId, regionId));
    }

    /**
     * 读取事件前预录/复盘前置秒数（{@code video.record.preEventSec}，默认 15s，范围 0~300s）：
     * 仅当 SYS 实际下发合法值时覆盖本地配置，否则平滑回退 {@code localFallbackSeconds}。
     */
    public long videoRecordPreEventSeconds(String projectId, String regionId, long localFallbackSeconds) {
        long clampedFallback = Math.max(0L, Math.min(300L, localFallbackSeconds));
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        if (!isSysBackedSource(snap.source())) {
            return clampedFallback;
        }
        Set<String> remoteKeys = remoteKeysFor(projectId, regionId);
        if (remoteKeys == null || !remoteKeys.contains(KEY_VIDEO_PRE_EVENT_SEC)) {
            return clampedFallback;
        }
        Map<String, String> v = snap.values();
        return Math.round(parseBoundedDouble(v == null ? null : v.get(KEY_VIDEO_PRE_EVENT_SEC),
                (double) clampedFallback, 0.0, 300.0));
    }

    /**
     * 读取事件后延录/复盘后置秒数（{@code video.record.postEventSec}，默认 30s，范围 0~600s）：
     * 仅当 SYS 实际下发合法值时覆盖本地配置，否则平滑回退 {@code localFallbackSeconds}。
     */
    public long videoRecordPostEventSeconds(String projectId, String regionId, long localFallbackSeconds) {
        long clampedFallback = Math.max(0L, Math.min(600L, localFallbackSeconds));
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        if (!isSysBackedSource(snap.source())) {
            return clampedFallback;
        }
        Set<String> remoteKeys = remoteKeysFor(projectId, regionId);
        if (remoteKeys == null || !remoteKeys.contains(KEY_VIDEO_POST_EVENT_SEC)) {
            return clampedFallback;
        }
        Map<String, String> v = snap.values();
        return Math.round(parseBoundedDouble(v == null ? null : v.get(KEY_VIDEO_POST_EVENT_SEC),
                (double) clampedFallback, 0.0, 600.0));
    }

    /** 读取视频实时预览默认码流档位（{@code video.live.profile}，默认 {@code SUB}）。 */
    public String videoLiveProfile(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        String raw = v.get(KEY_VIDEO_LIVE_PROFILE);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_VIDEO_LIVE_PROFILE;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return ("MAIN".equals(upper) || "SUB".equals(upper)) ? upper : DEFAULT_VIDEO_LIVE_PROFILE;
    }

    /** 读取视频首选传输协议（{@code video.stream.preferProtocol}，默认 {@code WEBRTC}）。 */
    public String videoPreferProtocol(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        String raw = v.get(KEY_VIDEO_PREFER_PROTOCOL);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_VIDEO_PREFER_PROTOCOL;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return Set.of("WEBRTC", "HTTP_FLV", "HLS", "MP4", "MJPEG").contains(upper)
                ? upper : DEFAULT_VIDEO_PREFER_PROTOCOL;
    }

    /** 读取监控摄像头动态总数上限（{@code video.camera.totalCount}，范围 1~64，默认 8）。 */
    public int videoCameraTotalCount(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        return parseBoundedInt(v.get(KEY_VIDEO_CAMERA_TOTAL_COUNT),
                DEFAULT_VIDEO_CAMERA_TOTAL_COUNT, MIN_VIDEO_CAMERA_TOTAL_COUNT, MAX_VIDEO_CAMERA_TOTAL_COUNT);
    }

    /**
     * 读取并安全校验摄像头点位中英文映射清单（{@code video.camera.mappingsJson}，上限 32,000 字）：
     * 严格拦截非 JSON 数组、重复 {@code cameraCode}、裸 {@code rtsp://} 账密或明文凭据；非法或不可达时安全返回空列表。
     */
    public List<VideoCameraMapping> videoCameraMappings(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        if (!isSysBackedSource(snap.source())) {
            return List.of();
        }
        Map<String, String> v = snap.values();
        if (v == null) {
            return List.of();
        }
        return parseVideoCameraMappingsJson(v.get(KEY_VIDEO_CAMERA_MAPPINGS_JSON), mapper);
    }

    /** 读取硬盘 MP4 录像切片周期（{@code video.record.segmentDurationSec}，范围 60~600 秒，默认 180）。 */
    public int videoRecordSegmentDurationSec(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        return parseBoundedInt(v.get(KEY_VIDEO_RECORD_SEGMENT_DURATION_SEC),
                DEFAULT_VIDEO_RECORD_SEGMENT_DURATION_SEC,
                MIN_VIDEO_RECORD_SEGMENT_DURATION_SEC,
                MAX_VIDEO_RECORD_SEGMENT_DURATION_SEC);
    }

    /** 读取硬盘 MP4 切片命名规范（{@code video.record.namingPattern}，默认 {@code {cameraCode}_{startCST}_{endCST}.mp4}，严防路径穿越）。 */
    public String videoRecordNamingPattern(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        return sanitizeVideoNamingPattern(v.get(KEY_VIDEO_RECORD_NAMING_PATTERN));
    }

    /** 读取动态视频监控参数综合视图（单次作用域解析，完整保留 DEGRADED_LAST_KNOWN_GOOD 与作用域覆盖元信息）。 */
    public VideoDynamicConfig videoDynamicConfig(String projectId, String regionId) {
        EffectiveConfigSnapshot snap = resolveForScope(projectId, regionId);
        boolean sysBacked = isSysBackedSource(snap.source());
        Map<String, String> v = snap.values() == null ? LOCAL_DEFAULTS : snap.values();
        Set<String> remote = remoteKeysFor(projectId, regionId);
        Map<String, String> scopeKinds = remoteScopeKindsFor(projectId, regionId);

        int totalCount = parseBoundedInt(v.get(KEY_VIDEO_CAMERA_TOTAL_COUNT),
                DEFAULT_VIDEO_CAMERA_TOTAL_COUNT, MIN_VIDEO_CAMERA_TOTAL_COUNT, MAX_VIDEO_CAMERA_TOTAL_COUNT);
        int segmentDurationSec = parseBoundedInt(v.get(KEY_VIDEO_RECORD_SEGMENT_DURATION_SEC),
                DEFAULT_VIDEO_RECORD_SEGMENT_DURATION_SEC,
                MIN_VIDEO_RECORD_SEGMENT_DURATION_SEC,
                MAX_VIDEO_RECORD_SEGMENT_DURATION_SEC);
        String namingPattern = sanitizeVideoNamingPattern(v.get(KEY_VIDEO_RECORD_NAMING_PATTERN));
        List<VideoCameraMapping> mappings = sysBacked
                ? parseVideoCameraMappingsJson(v.get(KEY_VIDEO_CAMERA_MAPPINGS_JSON), mapper)
                : List.of();

        boolean totalCountFromRemote = sysBacked && remote != null && remote.contains(KEY_VIDEO_CAMERA_TOTAL_COUNT);
        boolean mappingsFromRemote = sysBacked && remote != null && remote.contains(KEY_VIDEO_CAMERA_MAPPINGS_JSON);
        String totalCountScopeKind = scopeKinds == null ? null : scopeKinds.get(KEY_VIDEO_CAMERA_TOTAL_COUNT);
        String mappingsScopeKind = scopeKinds == null ? null : scopeKinds.get(KEY_VIDEO_CAMERA_MAPPINGS_JSON);
        boolean totalCountScopedOverride = isScopedOverrideKind(scopeKinds, KEY_VIDEO_CAMERA_TOTAL_COUNT);
        boolean mappingsScopedOverride = isScopedOverrideKind(scopeKinds, KEY_VIDEO_CAMERA_MAPPINGS_JSON);

        return new VideoDynamicConfig(
                totalCount,
                mappings,
                segmentDurationSec,
                namingPattern,
                totalCountFromRemote,
                mappingsFromRemote,
                totalCountScopedOverride,
                mappingsScopedOverride,
                totalCountScopeKind,
                mappingsScopeKind,
                snap.source());
    }

    /**
     * 解析并校验 {@code video.camera.mappingsJson}（静态纯函数，便于单测直接覆盖所有边界）：
     * <ul>
     *   <li>上限 32,000 字符，超限安全拒收返回空列表；</li>
     *   <li>在 {@code readTree} 反序列化后递归扫描全部 JSON 键名与文本值，彻底堵死 {@code rtsp:\/\/} / {@code \u0072tsp://} 转义绕过、
     *       复合明文凭据键（如 {@code rtspPassword}/{@code streamToken}）、大小写 {@code sk-} 密钥及 URL 敏感查询参数；</li>
     *   <li>必须为 JSON 数组，元素须为对象，{@code cameraCode} 须满足安全白名单且绝不重复（大小写不敏感）；</li>
     *   <li>最多收敛前 64 路，文本字段超长安全截断至 128 字符。</li>
     * </ul>
     */
    public static List<VideoCameraMapping> parseVideoCameraMappingsJson(String rawJson, ObjectMapper objectMapper) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        String trimmed = rawJson.trim();
        if (trimmed.length() > MAX_VIDEO_CAMERA_MAPPINGS_JSON_LENGTH) {
            log.warn("SYS video.camera.mappingsJson 超出 {} 字符上限（实际 {}），已安全拒收",
                    MAX_VIDEO_CAMERA_MAPPINGS_JSON_LENGTH, trimmed.length());
            return List.of();
        }
        ObjectMapper effectiveMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        JsonNode root;
        try {
            root = effectiveMapper.readTree(trimmed);
        } catch (Exception ex) {
            log.warn("SYS video.camera.mappingsJson JSON 解析失败，已回退为空清单: {}", ex.getMessage());
            return List.of();
        }
        if (root == null || !root.isArray()) {
            log.warn("SYS video.camera.mappingsJson 必须为 JSON 数组，已安全拒收");
            return List.of();
        }
        if (containsEmbeddedVideoSecrets(root, 0)) {
            log.warn("SYS video.camera.mappingsJson 包含裸 rtsp://、敏感凭据键或明文凭据特征，已安全拒收");
            return List.of();
        }
        if (root.isEmpty()) {
            return List.of();
        }

        List<VideoCameraMapping> parsed = new ArrayList<>();
        Set<String> seenCodes = new HashSet<>();
        for (JsonNode item : root) {
            if (item == null || !item.isObject()) {
                log.warn("SYS video.camera.mappingsJson 包含非对象元素，已安全拒收整份清单");
                return List.of();
            }
            String rawCode = textField(item, "cameraCode");
            if (rawCode == null) {
                rawCode = textField(item, "cameraId");
            }
            if (rawCode == null || !VIDEO_CAM_CODE_PATTERN.matcher(rawCode).matches()) {
                log.warn("SYS video.camera.mappingsJson 包含非法 cameraCode，已安全拒收整份清单");
                return List.of();
            }
            String upperCode = rawCode.toUpperCase(Locale.ROOT);
            if (!seenCodes.add(upperCode)) {
                log.warn("SYS video.camera.mappingsJson 存在重复 cameraCode={}，已安全拒收整份清单", upperCode);
                return List.of();
            }
            if (parsed.size() >= MAX_VIDEO_CAMERA_TOTAL_COUNT) {
                continue;
            }
            String nameZh = clipText(firstNonBlank(textField(item, "nameZh"), textField(item, "name"), upperCode), 128);
            String nameEn = clipText(textField(item, "nameEn"), 128);
            String areaCode = clipText(firstNonBlank(textField(item, "areaCode"), textField(item, "zoneCode"), null), 64);

            List<String> deviceCodes = List.of();
            JsonNode devsNode = item.get("deviceCodes");
            if (devsNode != null && !devsNode.isNull()) {
                if (!devsNode.isArray()) {
                    log.warn("SYS video.camera.mappingsJson 点位 {} 的 deviceCodes 非数组，已安全拒收整份清单", upperCode);
                    return List.of();
                }
                Set<String> devSet = new LinkedHashSet<>();
                for (JsonNode d : devsNode) {
                    if (d != null && d.isTextual()) {
                        String dev = d.asText("").trim().toUpperCase(Locale.ROOT);
                        if (!dev.isEmpty() && VIDEO_DEV_CODE_PATTERN.matcher(dev).matches()) {
                            devSet.add(dev);
                            if (devSet.size() >= 32) {
                                break;
                            }
                        }
                    }
                }
                deviceCodes = List.copyOf(devSet);
            }

            boolean enabled = true;
            JsonNode enabledNode = item.get("enabled");
            if (enabledNode != null && !enabledNode.isNull()) {
                if (!enabledNode.isBoolean()) {
                    log.warn("SYS video.camera.mappingsJson 点位 {} 的 enabled 非布尔值，已安全拒收整份清单", upperCode);
                    return List.of();
                }
                enabled = enabledNode.asBoolean(true);
            }

            Double cadX = optionalFiniteDouble(item.get("cadX"));
            Double cadY = optionalFiniteDouble(item.get("cadY"));
            Double cadZ = optionalFiniteDouble(item.get("cadZ"));
            if ((item.hasNonNull("cadX") && cadX == null)
                    || (item.hasNonNull("cadY") && cadY == null)
                    || (item.hasNonNull("cadZ") && cadZ == null)) {
                log.warn("SYS video.camera.mappingsJson 点位 {} 存在非数值坐标，已安全拒收整份清单", upperCode);
                return List.of();
            }

            parsed.add(new VideoCameraMapping(
                    upperCode, nameZh, nameEn, areaCode, deviceCodes, enabled, cadX, cadY, cadZ));
        }
        return List.copyOf(parsed);
    }

    /** 校验 MP4 切片命名规范：拦截 {@code ..}、路径分隔符与非法路径字符，须含 {@code {cameraCode}} 并以 {@code .mp4} 结尾。 */
    public static String sanitizeVideoNamingPattern(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_VIDEO_RECORD_NAMING_PATTERN;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 128
                || trimmed.contains("..")
                || trimmed.contains("/")
                || trimmed.contains("\\")
                || !VIDEO_NAMING_ALLOWED_PATTERN.matcher(trimmed).matches()
                || !trimmed.contains("{cameraCode}")
                || !trimmed.toLowerCase(Locale.ROOT).endsWith(".mp4")) {
            return DEFAULT_VIDEO_RECORD_NAMING_PATTERN;
        }
        return trimmed;
    }

    private static boolean containsEmbeddedVideoSecrets(JsonNode node, int depth) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return false;
        }
        if (depth > 32) {
            return true;
        }
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = entry.getKey();
                if (key != null && (EMBEDDED_SECRET_KEY_PATTERN.matcher(key).find()
                        || containsEmbeddedVideoSecretsText(key))) {
                    return true;
                }
                if (containsEmbeddedVideoSecrets(entry.getValue(), depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                if (containsEmbeddedVideoSecrets(child, depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (node.isTextual()) {
            return containsEmbeddedVideoSecretsText(node.asText());
        }
        return false;
    }

    private static boolean containsEmbeddedVideoSecretsText(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        if (RAW_RTSP_OR_CRED_URL_PATTERN.matcher(text).find()
                || SK_TOKEN_PATTERN.matcher(text).find()
                || VIDEO_SENSITIVE_QUERY_PATTERN.matcher(text).find()) {
            return true;
        }
        // 对含百分号编码的文本执行有限循环解码后再核查（防 %74oken= / %72tsp%3A%2F%2F 等编码绕过）
        if (text.indexOf('%') >= 0) {
            String current = text;
            for (int round = 0; round < 3; round++) {
                String decoded = percentDecodeLenient(current);
                if (decoded.equals(current)) {
                    break;
                }
                if (RAW_RTSP_OR_CRED_URL_PATTERN.matcher(decoded).find()
                        || SK_TOKEN_PATTERN.matcher(decoded).find()
                        || VIDEO_SENSITIVE_QUERY_PATTERN.matcher(decoded).find()) {
                    return true;
                }
                current = decoded;
            }
        }
        return false;
    }

    private static String percentDecodeLenient(String raw) {
        int len = raw.length();
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(len);
        boolean changed = false;
        for (int i = 0; i < len; ) {
            char c = raw.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    buf.write((hi << 4) | lo);
                    i += 3;
                    changed = true;
                    continue;
                }
            }
            byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            buf.write(utf8, 0, utf8.length);
            i++;
        }
        return changed ? buf.toString(StandardCharsets.UTF_8) : raw;
    }

    private static int parseBoundedInt(String raw, int defaultVal, int min, int max) {
        if (raw == null || raw.isBlank()) {
            return defaultVal;
        }
        try {
            double parsed = Double.parseDouble(raw.trim());
            if (Double.isNaN(parsed) || Double.isInfinite(parsed)
                    || parsed != Math.floor(parsed)
                    || parsed < min || parsed > max) {
                return defaultVal;
            }
            return (int) parsed;
        } catch (NumberFormatException ignored) {
            return defaultVal;
        }
    }

    private static Double optionalFiniteDouble(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (!node.isNumber()) {
            return null;
        }
        double val = node.asDouble();
        return Double.isFinite(val) ? val : null;
    }

    private static String textField(JsonNode node, String field) {
        JsonNode child = node == null ? null : node.get(field);
        if (child == null || child.isNull() || child.isMissingNode() || !child.isTextual()) {
            return null;
        }
        String trimmed = child.asText("").trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String firstNonBlank(String a, String b, String c) {
        if (a != null && !a.isBlank()) return a;
        if (b != null && !b.isBlank()) return b;
        return c;
    }

    private static String clipText(String text, int maxLen) {
        if (text == null) return null;
        return text.length() <= maxLen ? text : text.substring(0, maxLen);
    }

    private static boolean isScopedOverrideKind(Map<String, String> scopeKinds, String key) {
        if (scopeKinds == null || key == null) return false;
        String kind = scopeKinds.get(key);
        return "PROJECT".equals(kind) || "REGION_SYSTEM".equals(kind);
    }

    private Map<String, String> remoteScopeKindsFor(String projectId, String regionId) {
        ScopeCacheState state = getScopeState(cacheKey(cleanId(projectId), cleanId(regionId)));
        return state == null ? null : state.remoteScopeKinds();
    }

    private Set<String> remoteKeysFor(String projectId, String regionId) {
        ScopeCacheState state = getScopeState(cacheKey(cleanId(projectId), cleanId(regionId)));
        return state == null ? null : state.remoteKeys();
    }

    private static String lookupValue(Map<String, String> values, Set<String> remoteKeys,
                                      String primaryKey, String legacyKey) {
        if (values == null) {
            return null;
        }
        if (remoteKeys != null) {
            if (remoteKeys.contains(primaryKey)) {
                return values.get(primaryKey);
            }
            if (legacyKey != null && remoteKeys.contains(legacyKey)) {
                return values.get(legacyKey);
            }
        }
        String primary = values.get(primaryKey);
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        return legacyKey == null ? null : values.get(legacyKey);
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
                projectId, regionId, subsystemCode, source, LOCAL_DEFAULTS, Instant.now().toString(), null);
    }

    private String buildEffectiveUrl(String projectId, String regionId) {
        String endpoint;
        if (baseUrl.endsWith("/api/v1/sys") && configEndpoint.startsWith("/api/v1/sys/")) {
            endpoint = baseUrl + configEndpoint.substring("/api/v1/sys".length());
        } else {
            endpoint = baseUrl + configEndpoint;
        }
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
        if (raw == null || raw.isBlank()) {
            return DEFAULT_CONFIG_ENDPOINT;
        }
        String trimmed = raw.trim();
        return trimmed.startsWith("/") ? trimmed : "/" + trimmed;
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
