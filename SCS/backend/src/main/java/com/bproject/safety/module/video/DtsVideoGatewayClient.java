package com.bproject.safety.module.video;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * DTS 只读 MP4 切片索引与回放网关客户端（方案 A / 第 27 次组会契约）。
 *
 * <p>安全与运维红线：</p>
 * <ul>
 *   <li>严格只读 HTTP GET：仅调用 {@code GET /api/v1/dts/video/recordings} 与
 *       {@code GET /api/v1/dts/video/playback-url}，严禁任何写操作或云台控制指令；</li>
 *   <li>服务间鉴权仅携带 {@code X-SSO-Service-Token}（优先 {@code app.video.service-token}，
 *       依次回退 {@code app.sys.service-token} 与 {@code app.security.iam-service-token}），
 *       严禁发送 {@code Authorization} 或 {@code Cookie}；</li>
 *   <li>连接 2s / 读 3s 短超时、禁代理、禁重定向、响应体有界读取（防 OOM），异常一律优雅降级绝不 500；</li>
 *   <li>SSRF 校验：仅放行受控内网白名单（{@code dts-api} / {@code dts-api.bpoc-cloud.svc.cluster.local}）
 *       与公网 HTTPS，拦截云元数据（{@code 169.254.169.254}）、未授权私网、非标准 IPv4/特殊 IPv6、非 http(s) 与内嵌账密；</li>
 *   <li>浏览器回放 URL 红线：返回给浏览器的 {@code playUrl} 绝不暴露集群内地址（{@code *.svc.cluster.local}），
 *       自动映射为公网/内网浏览器可直连的 DTS 媒体回放地址，非标准域且未配置公共媒体源时诚实降级为 {@code RECORDING_GAP}。</li>
 * </ul>
 */
@Service
public class DtsVideoGatewayClient {

    private static final Logger log = LoggerFactory.getLogger(DtsVideoGatewayClient.class);

    public static final String DEFAULT_ALLOWED_INTERNAL_HOSTS =
            "dts-api,dts-api.bpoc-cloud.svc.cluster.local";
    public static final String PUBLIC_DTS_ORIGIN = "https://dts.bproject.de5.net";
    public static final String INTERNAL_DTS_ORIGIN = "https://dts.bpoc.internal";
    private static final String RECORDINGS_PATH = "/api/v1/dts/video/recordings";
    private static final String PLAYBACK_URL_PATH = "/api/v1/dts/video/playback-url";
    private static final String DTS_MEDIA_PATH_PREFIX = "/api/v1/dts/video/media/";
    private static final String SCS_VIDEO_PATH_PREFIX = "/api/v1/video/";
    private static final int MAX_PERCENT_DECODE_ROUNDS = 4;

    private static final Pattern STANDARD_DECIMAL_IPV4_PATTERN =
            Pattern.compile("^(?:0|[1-9]\\d{0,2})(?:\\.(?:0|[1-9]\\d{0,2})){3}$");
    private static final Pattern NUMERIC_OR_HEX_LABEL_PATTERN = Pattern.compile("^(?:\\d+|0x[0-9a-f]+)$");
    private static final Pattern SENSITIVE_QUERY_PATTERN = Pattern.compile(
            "(?i)(?:^|[&;?])(?:[^=&;]*(?:password|passwd|pwd|token|secret|signature|credential|ticket|jwt|api[_-]?key|access[_-]?key|auth)[^=&;]*"
                    + "|key|sig|sign|ak|sk)(?:=|[&;]|$)");
    private static final Set<String> METADATA_HOSTS = Set.of(
            "169.254.169.254", "100.100.100.200", "metadata.google.internal", "fd00:ec2::254");
    private static final Set<String> LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "::1");

    private record PlayUrlResolution(String url, boolean missingPublicOrigin) {
    }

    private static final class UpstreamHttpStatusException extends IOException {
        private final int statusCode;

        private UpstreamHttpStatusException(int statusCode) {
            super("HTTP " + statusCode);
            this.statusCode = statusCode;
        }

        private int statusCode() {
            return statusCode;
        }
    }

    public record GatewayRecordingsResult(
            boolean reachable,
            String upstreamStatus,
            List<VideoSegmentService.RecordingSegment> segments,
            String note) {
    }

    public record GatewayPlaybackResult(
            boolean reachable,
            String status,
            String playUrl,
            String format,
            long durationSec,
            long startOffsetSec,
            Long windowStartOffsetSec,
            String clipId,
            boolean seekable,
            boolean speedSupported,
            String message) {
    }

    private final String gatewayBaseUrl;
    private final String mediaPublicBaseUrl;
    private final String serviceToken;
    private final Set<String> allowedInternalHosts;
    private final boolean allowLoopbackHttp;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final int maxResponseBytes;
    private final ObjectMapper mapper;
    private final HttpClient http;
    private final String configurationError;

    @Autowired
    public DtsVideoGatewayClient(
            @Value("${app.video.media-gateway-base-url:}") String gatewayBaseUrl,
            @Value("${app.video.media-public-base-url:}") String mediaPublicBaseUrl,
            @Value("${app.video.service-token:}") String videoServiceToken,
            @Value("${app.sys.service-token:}") String sysServiceToken,
            @Value("${app.security.iam-service-token:}") String legacyIamServiceToken,
            @Value("${app.video.allowed-internal-hosts:" + DEFAULT_ALLOWED_INTERNAL_HOSTS + "}")
            String allowedInternalHostsRaw,
            @Value("${app.video.allow-loopback-http:false}") boolean allowLoopbackHttp,
            @Value("${app.video.connect-timeout-ms:2000}") long connectTimeoutMs,
            @Value("${app.video.read-timeout-ms:3000}") long readTimeoutMs,
            @Value("${app.video.max-response-bytes:524288}") int maxResponseBytes,
            ObjectMapper mapper) {
        this(gatewayBaseUrl, mediaPublicBaseUrl,
                resolveServiceToken(videoServiceToken, sysServiceToken, legacyIamServiceToken),
                allowedInternalHostsRaw, allowLoopbackHttp, connectTimeoutMs, readTimeoutMs, maxResponseBytes, mapper);
    }

    /** 向后兼容既有 10 参构造（未单独传 app.video.service-token 时按 sys -> legacy 顺序解析）。 */
    public DtsVideoGatewayClient(
            String gatewayBaseUrl,
            String mediaPublicBaseUrl,
            String sysServiceToken,
            String legacyIamServiceToken,
            String allowedInternalHostsRaw,
            boolean allowLoopbackHttp,
            long connectTimeoutMs,
            long readTimeoutMs,
            int maxResponseBytes,
            ObjectMapper mapper) {
        this(gatewayBaseUrl, mediaPublicBaseUrl, "", sysServiceToken, legacyIamServiceToken,
                allowedInternalHostsRaw, allowLoopbackHttp, connectTimeoutMs, readTimeoutMs, maxResponseBytes, mapper);
    }

    /** 供单元测试精确指定 Mock 网关地址、回环白名单与超时阈值的构造方法。 */
    public DtsVideoGatewayClient(
            String gatewayBaseUrl,
            String mediaPublicBaseUrl,
            String serviceToken,
            String allowedInternalHostsRaw,
            boolean allowLoopbackHttp,
            long connectTimeoutMs,
            long readTimeoutMs,
            int maxResponseBytes,
            ObjectMapper mapper) {
        this.allowedInternalHosts = parseHostSet(allowedInternalHostsRaw);
        this.allowLoopbackHttp = allowLoopbackHttp;
        this.serviceToken = serviceToken == null ? "" : serviceToken.trim();
        this.connectTimeout = Duration.ofMillis(Math.max(200L, Math.min(connectTimeoutMs, 10_000L)));
        this.readTimeout = Duration.ofMillis(Math.max(200L, Math.min(readTimeoutMs, 10_000L)));
        this.maxResponseBytes = Math.max(4_096, Math.min(maxResponseBytes, 4 * 1024 * 1024));
        this.mapper = mapper != null ? mapper : new ObjectMapper();

        String normalizedGateway = normalizeBaseUrl(gatewayBaseUrl);
        String validatedGateway = "";
        String configErr = null;
        if (!normalizedGateway.isEmpty()) {
            try {
                validateGatewayBaseUrl(normalizedGateway, this.allowedInternalHosts, this.allowLoopbackHttp);
                validatedGateway = normalizedGateway;
            } catch (IllegalArgumentException ex) {
                configErr = ex.getMessage();
                log.warn("DTS 视频切片网关地址未通过 SSRF 安全校验，已禁用直连并降级: {}", ex.getMessage());
            }
        }
        this.gatewayBaseUrl = validatedGateway;
        this.configurationError = configErr;
        this.mediaPublicBaseUrl = sanitizePublicMediaBaseUrl(mediaPublicBaseUrl, this.allowLoopbackHttp);
        this.http = HttpClient.newBuilder()
                .connectTimeout(this.connectTimeout)
                .proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public boolean isConfigured() {
        return !gatewayBaseUrl.isEmpty();
    }

    public String configurationError() {
        return configurationError;
    }

    public String gatewayBaseUrl() {
        return gatewayBaseUrl;
    }

    public String mediaPublicBaseUrl() {
        return mediaPublicBaseUrl;
    }

    /** 实调 DTS {@code GET /api/v1/dts/video/recordings}（只读），任何网络/协议异常均优雅降级为空列表。 */
    public GatewayRecordingsResult searchRecordings(
            String systemCode,
            String cameraCode,
            String startTime,
            String endTime,
            String streamType,
            String projectId,
            String regionId) {
        if (!isConfigured()) {
            return new GatewayRecordingsResult(false, "UNCONFIGURED", List.of(),
                    VideoSegmentService.NO_RECORDING_HINT);
        }
        StringBuilder qs = new StringBuilder();
        appendQuery(qs, "systemCode", systemCode);
        appendQuery(qs, "cameraCode", cameraCode);
        appendQuery(qs, "startTime", startTime);
        appendQuery(qs, "endTime", endTime);
        appendQuery(qs, "streamType", streamType);
        appendQuery(qs, "projectId", projectId);
        appendQuery(qs, "regionId", regionId);

        String url = buildEndpointUrl(RECORDINGS_PATH) + "?" + qs;
        try {
            JsonNode root = executeGetJson(url);
            if (root == null || !root.isObject()) {
                return new GatewayRecordingsResult(false, "INVALID_RESPONSE", List.of(),
                        "DTS 录像切片检索返回非 JSON 响应，已降级为空列表");
            }
            if (root.has("ok") && !root.path("ok").asBoolean(true)) {
                String msg = sanitizeError(root.path("message").asText("DTS 录像切片检索未就绪"));
                return new GatewayRecordingsResult(false, "UPSTREAM_ERROR", List.of(), msg);
            }
            JsonNode payload = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
            String upstreamStatus = payload.path("upstreamStatus").asText("READY");
            String note = blankToNull(payload.path("note").asText(null));
            List<VideoSegmentService.RecordingSegment> segments = new ArrayList<>();
            JsonNode segsNode = payload.path("segments");
            if (segsNode.isArray()) {
                for (JsonNode seg : segsNode) {
                    if (seg == null || !seg.isObject()) continue;
                    String camId = firstNonBlank(seg.path("cameraId").asText(null),
                            seg.path("cameraCode").asText(null), cameraCode);
                    String clipId = blankToNull(seg.path("clipId").asText(null));
                    String st = blankToNull(seg.path("startTime").asText(null));
                    String et = blankToNull(seg.path("endTime").asText(null));
                    if (clipId == null || st == null || et == null) continue;
                    String profile = firstNonBlank(seg.path("profile").asText(null), "SUB", "SUB");
                    String codec = firstNonBlank(seg.path("codec").asText(null), "H264", "H264");
                    Long sizeBytes = seg.hasNonNull("sizeBytes") && seg.get("sizeBytes").canConvertToLong()
                            ? Math.max(0L, seg.get("sizeBytes").asLong()) : null;
                    String type = firstNonBlank(seg.path("type").asText(null), "TIMED", "TIMED");
                    segments.add(new VideoSegmentService.RecordingSegment(
                            camId, clipId, st, et, profile, codec, sizeBytes, type));
                }
            }
            return new GatewayRecordingsResult(true, upstreamStatus, List.copyOf(segments), note);
        } catch (UpstreamHttpStatusException ex) {
            int status = ex.statusCode();
            log.debug("DTS /api/v1/dts/video/recordings 上游返回 HTTP {} camera={}", status, cameraCode);
            if (status == 401 || status == 403) {
                return new GatewayRecordingsResult(false, "AUTH_FAILED", List.of(),
                        "DTS 录像切片网关鉴权失败（HTTP " + status + "），请核对 APP_VIDEO_MEDIA_GATEWAY_SERVICE_TOKEN");
            }
            if (status == 404) {
                return new GatewayRecordingsResult(false, "RESOURCE_NOT_FOUND", List.of(),
                        "DTS 录像切片网关未找到机位或录像资源（HTTP 404，机位/资源尚未同步）");
            }
            return new GatewayRecordingsResult(false, "GATEWAY_UNAVAILABLE", List.of(),
                    "DTS 只读录像切片网关暂不可达（HTTP " + status + "），已优雅降级为空列表");
        } catch (Exception ex) {
            log.debug("DTS /api/v1/dts/video/recordings 调用降级 camera={}: {}", cameraCode, sanitizeError(ex.getMessage()));
            return new GatewayRecordingsResult(false, "GATEWAY_UNAVAILABLE", List.of(),
                    "DTS 只读录像切片网关暂不可达，已优雅降级为空列表");
        }
    }

    /** 实调 DTS {@code GET /api/v1/dts/video/playback-url}（只读），自动将集群内媒体路径映射为浏览器安全回放 URL。 */
    public GatewayPlaybackResult getPlaybackUrl(
            String systemCode,
            String cameraCode,
            String startTime,
            String endTime,
            String targetTime,
            String clipId,
            Long preSec,
            Long postSec,
            String projectId,
            String regionId,
            long fallbackDurationSec) {
        if (!isConfigured()) {
            return degradedPlayback(fallbackDurationSec, VideoSegmentService.NO_STREAM_HINT);
        }
        StringBuilder qs = new StringBuilder();
        appendQuery(qs, "systemCode", systemCode);
        appendQuery(qs, "cameraCode", cameraCode);
        appendQuery(qs, "startTime", startTime);
        appendQuery(qs, "endTime", endTime);
        appendQuery(qs, "targetTime", targetTime);
        appendQuery(qs, "clipId", clipId);
        if (preSec != null && preSec >= 0L) appendQuery(qs, "preSec", String.valueOf(preSec));
        if (postSec != null && postSec >= 0L) appendQuery(qs, "postSec", String.valueOf(postSec));
        appendQuery(qs, "projectId", projectId);
        appendQuery(qs, "regionId", regionId);

        String url = buildEndpointUrl(PLAYBACK_URL_PATH) + "?" + qs;
        try {
            JsonNode root = executeGetJson(url);
            if (root == null || !root.isObject()) {
                return degradedPlayback(fallbackDurationSec, "DTS 回放地址网关返回非 JSON 响应，已降级为无录像");
            }
            if (root.has("ok") && !root.path("ok").asBoolean(true)) {
                return degradedPlayback(fallbackDurationSec,
                        sanitizeError(root.path("message").asText("DTS 回放地址暂不可用")));
            }
            JsonNode payload = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
            String rawStatus = payload.path("status").asText("RECORDING_GAP").trim().toUpperCase(Locale.ROOT);
            String rawPlayUrl = payload.hasNonNull("playUrl") ? payload.path("playUrl").asText(null) : null;
            PlayUrlResolution urlRes = resolveBrowserPlayUrlDetailed(rawPlayUrl);
            String safeBrowserUrl = urlRes.url();
            String resolvedFormat = firstNonBlank(payload.path("format").asText(null), "MP4", "MP4")
                    .toUpperCase(Locale.ROOT);
            long durationSec = payload.hasNonNull("durationSec") && payload.get("durationSec").canConvertToLong()
                    ? Math.max(0L, payload.get("durationSec").asLong()) : Math.max(0L, fallbackDurationSec);
            long startOffsetSec = payload.hasNonNull("startOffsetSec") && payload.get("startOffsetSec").canConvertToLong()
                    ? Math.max(0L, payload.get("startOffsetSec").asLong()) : 0L;
            Long windowStartOffsetSec = payload.hasNonNull("windowStartOffsetSec")
                    && payload.get("windowStartOffsetSec").canConvertToLong()
                    ? Math.max(0L, payload.get("windowStartOffsetSec").asLong()) : null;
            String resolvedClipId = blankToNull(payload.path("clipId").asText(null));
            String message = blankToNull(payload.path("message").asText(null));

            boolean seekable = payload.path("seekable").asBoolean(false);
            JsonNode speedNode = payload.get("speedSupported");
            boolean speedSupported = speedNode != null && (speedNode.isBoolean()
                    ? speedNode.asBoolean(false)
                    : (speedNode.isArray() && !speedNode.isEmpty()));

            if ("READY".equals(rawStatus) && safeBrowserUrl != null) {
                return new GatewayPlaybackResult(
                        true,
                        "READY",
                        safeBrowserUrl,
                        resolvedFormat,
                        durationSec,
                        startOffsetSec,
                        windowStartOffsetSec,
                        resolvedClipId,
                        seekable,
                        speedSupported,
                        message);
            }

            String gapHint;
            if ("READY".equals(rawStatus)) {
                gapHint = urlRes.missingPublicOrigin()
                        ? "当前为非标准访问域名且未配置浏览器可直连的公共媒体源，已诚实降级为无录像，请配置 APP_VIDEO_MEDIA_PUBLIC_BASE_URL"
                        : "上游返回的媒体地址不符合浏览器安全策略，已诚实降级为无录像";
            } else {
                gapHint = message != null ? message : "检索窗口内暂无录像切片（RECORDING_GAP）";
            }
            return new GatewayPlaybackResult(
                    true,
                    "RECORDING_GAP",
                    null,
                    resolvedFormat,
                    durationSec,
                    0L,
                    null,
                    resolvedClipId,
                    false,
                    false,
                    gapHint);
        } catch (UpstreamHttpStatusException ex) {
            int status = ex.statusCode();
            log.debug("DTS /api/v1/dts/video/playback-url 上游返回 HTTP {} camera={}", status, cameraCode);
            if (status == 401 || status == 403) {
                return degradedPlayback(fallbackDurationSec,
                        "DTS 回放网关鉴权失败（HTTP " + status + "），请核对 APP_VIDEO_MEDIA_GATEWAY_SERVICE_TOKEN");
            }
            if (status == 404) {
                return degradedPlayback(fallbackDurationSec,
                        "DTS 回放网关未找到机位或录像资源（HTTP 404，机位/资源尚未同步）");
            }
            return degradedPlayback(fallbackDurationSec,
                    "DTS 只读回放网关暂不可达（HTTP " + status + "），已优雅降级为 RECORDING_GAP");
        } catch (Exception ex) {
            log.debug("DTS /api/v1/dts/video/playback-url 调用降级 camera={}: {}", cameraCode, sanitizeError(ex.getMessage()));
            return degradedPlayback(fallbackDurationSec, "DTS 只读回放网关暂不可达，已优雅降级为 RECORDING_GAP");
        }
    }

    /**
     * 将 DTS 返回的媒体回放路径映射为浏览器安全直连 URL：
     * <ul>
     *   <li>严禁暴露集群内地址（{@code *.svc.cluster.local} / {@code *.svc} / {@code dts-api} / 私有 IP）；</li>
     *   <li>严禁透出明文账密（{@code user:pass@} / 敏感查询参数）或 {@code rtsp://}；</li>
     *   <li>按当前请求来源（{@code *.bpoc.internal} → 内网 DTS；{@code *.bproject.de5.net} → 公网 DTS）
     *       与 {@code app.video.media-public-base-url} 智能映射；非标准域且未配置公共媒体源时，
     *       绝不返回必 404 的 SCS 相对 {@code /api/v1/dts/video/media/...} 路径，返回 {@code null} 触发诚实 {@code RECORDING_GAP} 降级。</li>
     * </ul>
     */
    String resolveBrowserPlayUrl(String rawPlayUrl) {
        return resolveBrowserPlayUrlDetailed(rawPlayUrl).url();
    }

    private PlayUrlResolution resolveBrowserPlayUrlDetailed(String rawPlayUrl) {
        if (rawPlayUrl == null || rawPlayUrl.isBlank()) {
            return new PlayUrlResolution(null, false);
        }
        String trimmed = rawPlayUrl.trim();
        if (hasUnsafeChars(trimmed)) {
            return new PlayUrlResolution(null, false);
        }

        String relativeMediaPath = null;
        if (trimmed.startsWith("/")) {
            if (trimmed.startsWith("//") || !isSafeRelativeApiPath(trimmed)) {
                return new PlayUrlResolution(null, false);
            }
            relativeMediaPath = trimmed;
        } else {
            URI uri;
            try {
                uri = URI.create(trimmed);
            } catch (IllegalArgumentException ex) {
                return new PlayUrlResolution(null, false);
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"https".equals(scheme) && !"http".equals(scheme)) {
                return new PlayUrlResolution(null, false);
            }
            if (uri.getRawUserInfo() != null || (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@"))) {
                return new PlayUrlResolution(null, false);
            }
            if (!isSafeDecodedQueryOrFragment(uri.getRawQuery())
                    || !isSafeDecodedQueryOrFragment(uri.getRawFragment())
                    || hasSensitiveQuery(uri.getQuery())) {
                return new PlayUrlResolution(null, false);
            }
            String host = normalizeHost(uri.getHost());
            if (host.isEmpty() || METADATA_HOSTS.contains(host)) {
                return new PlayUrlResolution(null, false);
            }
            if (isClusterOrInternalHost(host)) {
                String path = uri.getRawPath();
                String query = uri.getRawQuery();
                String reconstructed = (path == null ? "" : path) + (query != null && !query.isEmpty() ? "?" + query : "");
                if (!isSafeRelativeApiPath(reconstructed)) {
                    return new PlayUrlResolution(null, false);
                }
                relativeMediaPath = reconstructed;
            } else {
                // 非内网外部地址仅允许 https（或开发态显式放行的回环地址）
                if (!"https".equals(scheme) && !(allowLoopbackHttp && LOOPBACK_HOSTS.contains(host))) {
                    return new PlayUrlResolution(null, false);
                }
                if (isIpLiteral(host) && isNonPublicIpLiteral(host) && !(allowLoopbackHttp && LOOPBACK_HOSTS.contains(host))) {
                    return new PlayUrlResolution(null, false);
                }
                return new PlayUrlResolution(trimmed, false);
            }
        }

        String browserOrigin = resolveBrowserMediaOrigin();
        if (browserOrigin.isEmpty() && relativeMediaPath.startsWith(DTS_MEDIA_PATH_PREFIX)) {
            return new PlayUrlResolution(null, true);
        }
        String finalUrl = browserOrigin.isEmpty() ? relativeMediaPath : (browserOrigin + relativeMediaPath);
        return new PlayUrlResolution(isBrowserUrlSafe(finalUrl) ? finalUrl : null, false);
    }

    private String resolveBrowserMediaOrigin() {
        String standardFromRequest = resolveStandardDtsOriginFromRequest();
        if (!standardFromRequest.isEmpty()) {
            return standardFromRequest;
        }
        if (!mediaPublicBaseUrl.isEmpty()) {
            return mediaPublicBaseUrl;
        }
        // 若网关自身就是公网 HTTPS 地址（非集群内），可安全复用其 origin；否则返回空串触发诚实降级，绝不泄露 svc.cluster.local
        if (!gatewayBaseUrl.isEmpty()) {
            try {
                URI gw = URI.create(gatewayBaseUrl);
                String scheme = gw.getScheme() == null ? "" : gw.getScheme().toLowerCase(Locale.ROOT);
                String host = normalizeHost(gw.getHost());
                if ("https".equals(scheme) && !host.isEmpty() && !isClusterOrInternalHost(host) && !LOOPBACK_HOSTS.contains(host)) {
                    String portPart = gw.getPort() > 0 ? ":" + gw.getPort() : "";
                    return "https://" + host + portPart;
                }
            } catch (IllegalArgumentException ignored) {
                return "";
            }
        }
        return "";
    }

    private String resolveStandardDtsOriginFromRequest() {
        String requestHost = currentRequestBrowserHost();
        if (requestHost.isEmpty()) {
            return "";
        }
        if (requestHost.equals("bpoc.internal") || requestHost.endsWith(".bpoc.internal")) {
            return INTERNAL_DTS_ORIGIN;
        }
        if (requestHost.equals("bproject.de5.net") || requestHost.endsWith(".bproject.de5.net")) {
            if (!mediaPublicBaseUrl.isEmpty() && !mediaPublicBaseUrl.contains(".bpoc.internal")) {
                return mediaPublicBaseUrl;
            }
            return PUBLIC_DTS_ORIGIN;
        }
        return "";
    }

    private String currentRequestBrowserHost() {
        var attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes servletAttrs)) {
            return "";
        }
        HttpServletRequest req = servletAttrs.getRequest();
        if (req == null) {
            return "";
        }
        String firstNonEmpty = "";
        for (String raw : new String[]{
                req.getHeader("Origin"),
                req.getHeader("X-Forwarded-Host"),
                req.getHeader("Host"),
                req.getHeader("Referer")
        }) {
            String host = extractHostFromUrlOrHeader(raw);
            if (host.isEmpty()) {
                continue;
            }
            if (isKnownBpocDomain(host)) {
                return host;
            }
            if (firstNonEmpty.isEmpty()) {
                firstNonEmpty = host;
            }
        }
        return firstNonEmpty;
    }

    private static boolean isKnownBpocDomain(String host) {
        return host.equals("bpoc.internal")
                || host.endsWith(".bpoc.internal")
                || host.equals("bproject.de5.net")
                || host.endsWith(".bproject.de5.net");
    }

    private JsonNode executeGetJson(String url) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(readTimeout)
                .header("Accept", "application/json")
                .GET();
        // 严格仅发送 X-SSO-Service-Token，严禁发送 Authorization 或 Cookie
        if (!serviceToken.isEmpty()) {
            builder.header("X-SSO-Service-Token", serviceToken);
        }
        HttpResponse<InputStream> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream bodyStream = resp.body()) {
            int status = resp.statusCode();
            if (status != 200) {
                throw new UpstreamHttpStatusException(status);
            }
            String body = readBoundedUtf8(bodyStream, maxResponseBytes);
            return mapper.readTree(body);
        }
    }

    private static String readBoundedUtf8(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buf = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("DTS 网关响应体超出上限 " + maxBytes + " 字节");
            }
            out.write(buf, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** SSRF 校验：放行受控内网 DTS 白名单与公网 HTTPS，阻断元数据、私网 IP、内嵌账密及非 http(s) 协议。 */
    public static void validateGatewayBaseUrl(String rawUrl, Set<String> allowedInternalHosts, boolean allowLoopbackHttp) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("网关基址不能为空");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > 512) {
            throw new IllegalArgumentException("网关基址长度超出限制");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("网关基址 URI 格式非法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("网关基址仅允许 http 或 https 协议");
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isBlank()) {
            throw new IllegalArgumentException("网关基址禁止内嵌账号或密码");
        }
        if (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@")) {
            throw new IllegalArgumentException("网关基址禁止包含 @ 凭据分隔符");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("网关基址不允许包含查询参数或锚点");
        }
        String host = normalizeHost(uri.getHost());
        if (host.isEmpty()) {
            throw new IllegalArgumentException("网关基址缺少有效主机名");
        }
        if (METADATA_HOSTS.contains(host)) {
            throw new IllegalArgumentException("网关基址命中云元数据保护黑名单: " + host);
        }
        if (allowedInternalHosts != null && allowedInternalHosts.contains(host)) {
            return;
        }
        if (allowLoopbackHttp && LOOPBACK_HOSTS.contains(host)) {
            return;
        }
        if (LOOPBACK_HOSTS.contains(host) || host.endsWith(".local") || host.endsWith(".internal")
                || host.endsWith(".svc") || (!host.contains(".") && !host.contains(":"))) {
            throw new IllegalArgumentException("网关主机未在受控内网白名单中: " + host);
        }
        if (isIpLiteral(host)) {
            if (isNonPublicIpLiteral(host)) {
                throw new IllegalArgumentException("禁止访问未授权的私网或本地 IP 地址: " + host);
            }
            if (!"https".equals(scheme)) {
                throw new IllegalArgumentException("非白名单外部网关地址必须使用 HTTPS");
            }
            return;
        }
        if (!"https".equals(scheme)) {
            throw new IllegalArgumentException("非白名单外部网关地址必须使用 HTTPS");
        }
    }

    private static String sanitizePublicMediaBaseUrl(String raw, boolean allowLoopbackHttp) {
        String normalized = normalizeBaseUrl(raw);
        if (normalized.isEmpty()) {
            return "";
        }
        try {
            URI uri = URI.create(normalized);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (uri.getRawUserInfo() != null || (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@"))) {
                log.warn("拒绝包含明文凭据的 app.video.media-public-base-url");
                return "";
            }
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
                log.warn("拒绝包含查询参数或锚点的 app.video.media-public-base-url");
                return "";
            }
            String host = normalizeHost(uri.getHost());
            if (host.isEmpty() || METADATA_HOSTS.contains(host)) {
                return "";
            }
            // 严禁把集群内地址（*.svc.cluster.local / *.svc / dts-api）当做浏览器公开地址
            if (host.endsWith(".svc.cluster.local") || host.endsWith(".svc") || "dts-api".equals(host)
                    || (!host.contains(".") && !host.contains(":"))) {
                log.warn("拒绝将集群内主机 {} 配置为浏览器公开媒体地址", host);
                return "";
            }
            if (isIpLiteral(host)) {
                if (LOOPBACK_HOSTS.contains(host) && allowLoopbackHttp && ("http".equals(scheme) || "https".equals(scheme))) {
                    return normalized;
                }
                if (isNonPublicIpLiteral(host)) {
                    log.warn("拒绝将私有 IP {} 配置为浏览器公开媒体地址", host);
                    return "";
                }
            }
            if ("https".equals(scheme) || (allowLoopbackHttp && LOOPBACK_HOSTS.contains(host) && "http".equals(scheme))) {
                return normalized;
            }
            log.warn("浏览器公开媒体地址必须使用 HTTPS: {}", host);
            return "";
        } catch (IllegalArgumentException ex) {
            log.warn("忽略非法 app.video.media-public-base-url 配置: {}", ex.getMessage());
            return "";
        }
    }

    private String buildEndpointUrl(String endpointPath) {
        if (gatewayBaseUrl.endsWith("/api/v1/dts/video") && endpointPath.startsWith("/api/v1/dts/video/")) {
            return gatewayBaseUrl + endpointPath.substring("/api/v1/dts/video".length());
        }
        return gatewayBaseUrl + endpointPath;
    }

    private static GatewayPlaybackResult degradedPlayback(long fallbackDurationSec, String hint) {
        return new GatewayPlaybackResult(
                false, "RECORDING_GAP", null, "MP4",
                Math.max(0L, fallbackDurationSec), 0L, null, null, false, false, hint);
    }

    static boolean isSafeRelativeApiPath(String pathAndQuery) {
        if (pathAndQuery == null || !pathAndQuery.startsWith("/api/") || pathAndQuery.startsWith("//")) {
            return false;
        }
        if (hasUnsafeChars(pathAndQuery) || pathAndQuery.contains("..") || pathAndQuery.contains("@")) {
            return false;
        }
        String withoutFragment = pathAndQuery;
        String rawFragment = null;
        int hashIdx = pathAndQuery.indexOf('#');
        if (hashIdx >= 0) {
            withoutFragment = pathAndQuery.substring(0, hashIdx);
            rawFragment = pathAndQuery.substring(hashIdx + 1);
        }
        String rawPath = withoutFragment;
        String rawQuery = null;
        int qIdx = withoutFragment.indexOf('?');
        if (qIdx >= 0) {
            rawPath = withoutFragment.substring(0, qIdx);
            rawQuery = withoutFragment.substring(qIdx + 1);
        }
        if (!hasAllowedVideoApiPrefix(rawPath)) {
            return false;
        }
        List<String> pathSteps = decodePercentSteps(rawPath, MAX_PERCENT_DECODE_ROUNDS);
        if (pathSteps == null) {
            return false;
        }
        for (String step : pathSteps) {
            if (hasUnsafeChars(step)
                    || step.contains("..")
                    || step.contains("@")
                    || step.contains("//")
                    || step.contains("/./")
                    || step.endsWith("/.")) {
                return false;
            }
        }
        String decodedPath = pathSteps.get(pathSteps.size() - 1);
        try {
            String normRaw = URI.create(rawPath).normalize().getPath();
            String normDecoded = URI.create(decodedPath).normalize().getPath();
            if (!hasAllowedVideoApiPrefix(normRaw) || !hasAllowedVideoApiPrefix(normDecoded)) {
                return false;
            }
        } catch (IllegalArgumentException ex) {
            return false;
        }
        if (!isSafeDecodedQueryOrFragment(rawQuery) || !isSafeDecodedQueryOrFragment(rawFragment)) {
            return false;
        }
        return true;
    }

    static boolean isSafeDecodedQueryOrFragment(String raw) {
        if (raw == null || raw.isEmpty()) {
            return true;
        }
        if (hasUnsafeChars(raw) || raw.contains("..") || hasSensitiveQuery(raw)) {
            return false;
        }
        List<String> steps = decodePercentSteps(raw, MAX_PERCENT_DECODE_ROUNDS);
        if (steps == null) {
            return false;
        }
        for (String step : steps) {
            if (hasControlOrBackslash(step) || step.contains("..")
                    || hasSensitiveQuery(step)
                    || hasSensitiveQuery(step.replace('+', ' '))) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasAllowedVideoApiPrefix(String path) {
        return path != null && (path.startsWith(DTS_MEDIA_PATH_PREFIX) || path.startsWith(SCS_VIDEO_PATH_PREFIX));
    }

    private static List<String> decodePercentSteps(String raw, int maxRounds) {
        List<String> steps = new ArrayList<>(maxRounds + 1);
        steps.add(raw);
        String current = raw;
        for (int round = 0; round < maxRounds; round++) {
            if (current.indexOf('%') < 0) {
                return steps;
            }
            String next = percentDecodeStrict(current);
            if (next == null) {
                return null;
            }
            if (next.equals(current)) {
                return steps;
            }
            steps.add(next);
            current = next;
        }
        if (current.indexOf('%') >= 0) {
            String probe = percentDecodeStrict(current);
            if (probe == null || !probe.equals(current)) {
                return null;
            }
        }
        return steps;
    }

    private static String percentDecodeStrict(String raw) {
        int len = raw.length();
        ByteArrayOutputStream buf = new ByteArrayOutputStream(len);
        boolean changed = false;
        for (int i = 0; i < len; ) {
            char c = raw.charAt(i);
            if (c == '%') {
                if (i + 2 >= len) {
                    return null;
                }
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    return null;
                }
                buf.write((hi << 4) | lo);
                i += 3;
                changed = true;
                continue;
            }
            if (c < 0x80) {
                buf.write(c);
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                buf.write(utf8, 0, utf8.length);
            }
            i++;
        }
        return changed ? buf.toString(StandardCharsets.UTF_8) : raw;
    }

    private static boolean hasControlOrBackslash(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c <= 0x1F || c == 0x7F || c == '\\') {
                return true;
            }
        }
        return false;
    }

    private static boolean isBrowserUrlSafe(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains(".svc.cluster.local") || lower.contains("rtsp://") || lower.contains("rtsps://")) {
            return false;
        }
        if (url.startsWith("/")) {
            return isSafeRelativeApiPath(url);
        }
        try {
            URI u = URI.create(url);
            if (u.getRawUserInfo() != null || (u.getRawAuthority() != null && u.getRawAuthority().contains("@"))) {
                return false;
            }
            String host = normalizeHost(u.getHost());
            return !host.isEmpty() && !host.endsWith(".svc.cluster.local") && !host.endsWith(".svc");
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private boolean isClusterOrInternalHost(String host) {
        if (host.endsWith(".svc.cluster.local") || host.endsWith(".svc") || host.endsWith(".local")) {
            return true;
        }
        if (allowedInternalHosts.contains(host)) {
            return true;
        }
        if (!host.contains(".") && !host.contains(":")) {
            return true;
        }
        if (isIpLiteral(host) && isNonPublicIpLiteral(host)) {
            return !(allowLoopbackHttp && LOOPBACK_HOSTS.contains(host));
        }
        return false;
    }

    private static boolean hasUnsafeChars(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c <= 0x1F || c == 0x7F || Character.isWhitespace(c) || c == '\\') {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSensitiveQuery(String query) {
        return query != null && !query.isBlank() && SENSITIVE_QUERY_PATTERN.matcher(query).find();
    }

    private static String extractHostFromUrlOrHeader(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String first = raw.split(",")[0].trim();
        if (first.isEmpty()) {
            return "";
        }
        try {
            if (first.contains("://")) {
                return normalizeHost(URI.create(first).getHost());
            }
            return normalizeHost(URI.create("https://" + first).getHost());
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    private static void appendQuery(StringBuilder sb, String key, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (!sb.isEmpty()) {
            sb.append('&');
        }
        sb.append(URLEncoder.encode(key, StandardCharsets.UTF_8))
                .append('=')
                .append(URLEncoder.encode(value.trim(), StandardCharsets.UTF_8));
    }

    private static boolean isIpLiteral(String host) {
        return host.contains(":") || isStandardDecimalIpv4(host) || isNumericOrHexLastLabel(host);
    }

    private static boolean isNumericOrHexLastLabel(String host) {
        if (host == null || host.isEmpty() || host.contains(":")) {
            return false;
        }
        int lastDot = host.lastIndexOf('.');
        String lastLabel = lastDot >= 0 ? host.substring(lastDot + 1) : host;
        return !lastLabel.isEmpty() && NUMERIC_OR_HEX_LABEL_PATTERN.matcher(lastLabel).matches();
    }

    private static boolean isStandardDecimalIpv4(String host) {
        if (host == null || !STANDARD_DECIMAL_IPV4_PATTERN.matcher(host).matches()) {
            return false;
        }
        String[] parts = host.split("\\.");
        for (String p : parts) {
            int val = Integer.parseInt(p);
            if (val < 0 || val > 255) {
                return false;
            }
        }
        return true;
    }

    private static boolean isNonPublicIpLiteral(String host) {
        if (host == null || host.isEmpty() || host.contains("%")) {
            return true;
        }
        if (!host.contains(":") && !isStandardDecimalIpv4(host)) {
            // 拦截 2/3 段 BSD IPv4（如 127.1 / 10.1 / 169.254.43518）、八进制/十六进制等非标准 IP 字面量绕过
            return true;
        }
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
                if (b0 == 0 || (b0 == 100 && b1 >= 64 && b1 <= 127)) {
                    return true;
                }
            } else if (bytes.length == 16) {
                int b0 = bytes[0] & 0xFF;
                int b1 = bytes[1] & 0xFF;
                int b2 = bytes[2] & 0xFF;
                int b3 = bytes[3] & 0xFF;
                int b4 = bytes[4] & 0xFF;
                int b5 = bytes[5] & 0xFF;
                // fc00::/7 (ULA)
                if ((b0 & 0xFE) == 0xFC) {
                    return true;
                }
                // ::/96 (IPv4-compatible IPv6)
                if (allZero(bytes, 0, 12)) {
                    return true;
                }
                // ::ffff:0:0/96 (IPv4-mapped IPv6 防护兜底)
                if (allZero(bytes, 0, 10) && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                    return true;
                }
                // 64:ff9b::/96 (Well-Known NAT64) 与 64:ff9b:1::/48 (Local-Use NAT64)
                if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B
                        && (allZero(bytes, 4, 12) || (b4 == 0x00 && b5 == 0x01))) {
                    return true;
                }
                // 100::/64 (Discard-Only RFC 6666)
                if (b0 == 0x01 && b1 == 0x00 && allZero(bytes, 2, 8)) {
                    return true;
                }
                // 2001:db8::/32 (Documentation RFC 3849)
                if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) {
                    return true;
                }
            }
            return false;
        } catch (Exception ex) {
            return true;
        }
    }

    private static boolean allZero(byte[] bytes, int fromInclusive, int toExclusive) {
        for (int i = fromInclusive; i < toExclusive; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) {
            return "";
        }
        String h = rawHost.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1).trim();
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }

    private static Set<String> parseHostSet(String raw) {
        Set<String> set = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        for (String token : raw.split("[,;]")) {
            String h = normalizeHost(token);
            if (!h.isEmpty()) {
                set.add(h);
            }
        }
        return Set.copyOf(set);
    }

    private static String resolveServiceToken(String videoServiceToken, String sysServiceToken, String legacyIamServiceToken) {
        if (videoServiceToken != null && !videoServiceToken.isBlank()) {
            return videoServiceToken.trim();
        }
        if (sysServiceToken != null && !sysServiceToken.isBlank()) {
            return sysServiceToken.trim();
        }
        return legacyIamServiceToken == null ? "" : legacyIamServiceToken.trim();
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().replaceAll("/+$", "");
    }

    private String sanitizeError(String raw) {
        String out = raw == null ? "gateway error" : raw;
        if (!serviceToken.isEmpty()) {
            out = out.replace(serviceToken, "[REDACTED]");
        }
        return out.length() <= 200 ? out : out.substring(0, 200);
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String firstNonBlank(String a, String b, String fallback) {
        if (a != null && !a.isBlank()) return a.trim();
        if (b != null && !b.isBlank()) return b.trim();
        return fallback;
    }
}
