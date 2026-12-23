package com.bproject.safety.module.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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

    private static final Map<String, String> LOCAL_DEFAULTS;

    static {
        Map<String, String> defaults = new LinkedHashMap<>();
        defaults.put(KEY_HEARTBEAT_MS, "5000");
        defaults.put(KEY_REFRESH_MS, "15000");
        defaults.put(KEY_OFFLINE_TIMEOUT_MS, "30000");
        defaults.put(KEY_SLOW_THRESHOLD_MS, "3000");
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

    private record CacheEntry(EffectiveConfigSnapshot snapshot, long expiresAtMillis) {
    }

    private final String baseUrl;
    private final String serviceToken;
    private final String subsystemCode;
    private final Duration timeout;
    private final long cacheTtlMillis;
    private final ObjectMapper mapper;
    private final HttpClient http;
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @Autowired
    public SysEffectiveConfigClient(
            @Value("${app.sys.base-url:}") String baseUrl,
            @Value("${app.security.iam-service-token:}") String serviceToken,
            @Value("${app.sys.subsystem-code:SCS}") String subsystemCode,
            @Value("${app.sys.timeout-ms:2000}") long timeoutMs,
            @Value("${app.sys.cache-ttl-seconds:30}") long cacheTtlSeconds,
            ObjectMapper mapper) {
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.serviceToken = serviceToken == null ? "" : serviceToken.trim();
        this.subsystemCode = (subsystemCode == null || subsystemCode.isBlank()) ? "SCS" : subsystemCode.trim();
        this.timeout = Duration.ofMillis(Math.max(300, Math.min(timeoutMs, 10_000)));
        this.cacheTtlMillis = Math.max(0L, cacheTtlSeconds) * 1000L;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public boolean isConfigured() {
        return !baseUrl.isEmpty();
    }

    public void evictCache() {
        cache.clear();
    }

    /**
     * 热路径读取慢请求阈值：仅查已命中缓存，绝不在请求过滤器里触发同步外呼。
     */
    public long cachedSlowRequestThresholdMs(String projectId, String regionId) {
        String key = cacheKey(cleanId(projectId), cleanId(regionId));
        CacheEntry entry = cache.get(key);
        if (entry != null && entry.expiresAtMillis() > System.currentTimeMillis()) {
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
        if (cacheTtlMillis > 0) {
            CacheEntry cached = cache.get(key);
            if (cached != null && cached.expiresAtMillis() > now) {
                return cached.snapshot();
            }
        }

        try {
            String url = buildEffectiveUrl(p, r);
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
                log.debug("SYS effective config returned HTTP {} for project={} region={}, using local defaults",
                        resp.statusCode(), p, r);
                return fallback(p, r, "FALLBACK_HTTP_" + resp.statusCode());
            }

            JsonNode root = mapper.readTree(resp.body());
            JsonNode payload = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
            if (root.has("code") && root.path("code").asInt(0) != 0) {
                return fallback(p, r, "FALLBACK_BIZ_ERROR");
            }

            Map<String, String> merged = new LinkedHashMap<>(LOCAL_DEFAULTS);
            JsonNode valuesNode = payload.path("values");
            if (valuesNode.isObject()) {
                valuesNode.fields().forEachRemaining(e -> {
                    if (e.getKey() != null && !e.getKey().isBlank() && !e.getValue().isNull()) {
                        merged.put(e.getKey(), e.getValue().asText(""));
                    }
                });
            }
            EffectiveConfigSnapshot snapshot = new EffectiveConfigSnapshot(
                    p, r, subsystemCode, "SYS", Collections.unmodifiableMap(merged), Instant.now().toString());
            if (cacheTtlMillis > 0) {
                if (cache.size() >= MAX_CACHE_ENTRIES) {
                    cache.clear();
                }
                cache.put(key, new CacheEntry(snapshot, now + cacheTtlMillis));
            }
            return snapshot;
        } catch (Exception ex) {
            log.debug("SYS effective config unavailable for project={} region={}: {}", p, r, ex.getMessage());
            return fallback(p, r, "FALLBACK_UNAVAILABLE");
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
