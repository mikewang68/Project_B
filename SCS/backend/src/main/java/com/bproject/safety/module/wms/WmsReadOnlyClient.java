package com.bproject.safety.module.wms;

import com.bproject.safety.module.wms.WmsDtos.Direction;
import com.bproject.safety.module.wms.WmsDtos.HttpReadOutcome;
import com.bproject.safety.module.wms.WmsDtos.SiloQueryRequest;
import com.bproject.safety.module.wms.WmsDtos.SteelQueryRequest;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 第四阶段（R4）WMS 正式只读 HTTP 客户端（适用于 {@code server} profile 与本机自测）。
 *
 * <p>核心安全与契约约束：
 * <ul>
 *   <li>与 {@code psms-simulation} 彻底解耦，不锁死 {@code 127.0.0.1}；默认 {@code enabled=false} fail-closed；</li>
 *   <li>仅发出 HTTP {@code GET}（无请求体），禁用代理、禁用重定向、禁用缓存；</li>
 *   <li>每次请求自动签发基于真实 UTC 的独立短效 HS256 服务 JWT（TTL ≤ 120s，密钥 ≥ 32 字节）；</li>
 *   <li>每次请求使用独立合规 {@code X-Trace-Id}（1–128 位 {@code [A-Za-z0-9._:-]}）并校验响应回显；</li>
 *   <li>严格 2 秒端到端超时（含响应体读取）与 64KB 响应上限；</li>
 *   <li>细化解析 HTTP 400/401/403/404/405/503 错误体中的 {@code code}，任何日志均不输出令牌或密钥。</li>
 * </ul>
 */
@Component
public class WmsReadOnlyClient {

    private static final Logger log = LoggerFactory.getLogger(WmsReadOnlyClient.class);
    public static final String STEEL_ENDPOINT = "/api/v1/wms/steel-location-status";
    public static final String SILO_ENDPOINT = "/api/v1/wms/silo-metering";
    public static final long MIN_TIMEOUT_MS = 200L;
    public static final long MAX_TIMEOUT_MS = 3_000L;

    private static final Pattern PARAM_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{1,64}$");
    private static final Pattern TRACE_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");

    private final WmsIntegrationProperties props;
    private final ObjectMapper mapper;
    private final WmsServiceJwtSigner jwtSigner;
    private final HttpClient http;

    @Autowired
    public WmsReadOnlyClient(WmsIntegrationProperties props, ObjectMapper mapper) {
        this(props, mapper, Clock.systemUTC());
    }

    public WmsReadOnlyClient(WmsIntegrationProperties props, ObjectMapper mapper, Clock clock) {
        this.props = props;
        this.mapper = mapper;
        this.jwtSigner = new WmsServiceJwtSigner(mapper, clock);
        long connectMs = effectiveDeadlineMs(props.getTimeoutMs());
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectMs))
                .proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    static long effectiveDeadlineMs(int configuredTimeoutMs) {
        return Math.max(MIN_TIMEOUT_MS, Math.min(configuredTimeoutMs, MAX_TIMEOUT_MS));
    }

    /** 检查当前客户端配置是否就绪；返回空串表示就绪，否则返回脱敏配置问题。 */
    public String configurationIssue() {
        if (!props.isEnabled()) {
            return "app.wms-integration.enabled=false（未开启 WMS 只读对接）";
        }
        if (props.getProjectId() == null || props.getProjectId().isBlank()
                || props.getRegionId() == null || props.getRegionId().isBlank()
                || props.getSiteId() == null || props.getSiteId().isBlank()) {
            return "未完整配置 WMS 场站归属（project-id/region-id/site-id）";
        }
        if (props.getBaseUrl() == null || props.getBaseUrl().isBlank()) {
            return "未配置 WMS 只读服务地址（app.wms-integration.base-url）";
        }
        try {
            parseBaseUri(props.getBaseUrl());
        } catch (IllegalArgumentException ex) {
            return ex.getMessage();
        }
        return jwtSigner.validateConfig(props);
    }

    public boolean isConfigured() {
        return configurationIssue().isEmpty();
    }

    /** 返回脱敏后的源地址（scheme://host[:port]），不含路径、参数与凭据。 */
    public String sanitizedBaseOrigin() {
        if (props.getBaseUrl() == null || props.getBaseUrl().isBlank()) {
            return null;
        }
        try {
            URI u = parseBaseUri(props.getBaseUrl());
            return u.getPort() > 0
                    ? u.getScheme().toLowerCase(Locale.ROOT) + "://" + u.getHost() + ":" + u.getPort()
                    : u.getScheme().toLowerCase(Locale.ROOT) + "://" + u.getHost();
        } catch (IllegalArgumentException ex) {
            return "INVALID_BASE_URL";
        }
    }

    /** 调用 R4 钢材货位只读接口（严格 6 项查询参数，不附带 task_revision）。 */
    public HttpReadOutcome fetchSteelLocationStatus(SteelQueryRequest request) {
        String traceId = resolveTraceId(request == null ? null : request.traceId());
        if (traceId == null) {
            return invalidLocal(null, "WMS_INVALID_TRACE", "X-Trace-Id 不符合 1–128 位 [A-Za-z0-9._:-] 规范");
        }
        if (request == null || request.direction() == null) {
            return invalidLocal(traceId, "WMS_INVALID_QUERY", "钢材货位查询缺少必填参数或 direction");
        }
        String projectId = effectiveScope(request.projectId(), props.getProjectId());
        String siteId = effectiveScope(request.siteId(), props.getSiteId());
        String scopeError = validateScope(projectId, siteId);
        if (scopeError != null) {
            return invalidLocal(traceId, "WMS_SCOPE_DENIED", scopeError);
        }
        if (!validParam(request.taskId()) || !validParam(request.spanCode()) || !validParam(request.locationCode())) {
            return invalidLocal(traceId, "WMS_INVALID_QUERY", "task_id / span_code / location_code 缺失或超出 1–64 位合法字符集");
        }
        if (WmsSiteCodeCatalog.isTransferPosition(request.locationCode())) {
            return invalidLocal(traceId, "WMS_TRANSFER_LOCATION_NOT_STORABLE",
                    "货位 " + request.locationCode().trim() + " 为转接位，不得作为存储位向 WMS 查询");
        }
        String invalidExpected = WmsEvidenceEvaluator.validateSteelExpectedQuantities(request);
        if (invalidExpected != null) {
            return invalidLocal(traceId, "WMS_INVALID_QUERY", invalidExpected);
        }

        Map<String, String> query = new LinkedHashMap<>();
        query.put("project_id", projectId);
        query.put("site_id", siteId);
        query.put("task_id", request.taskId().trim());
        query.put("direction", request.direction().name());
        query.put("span_code", request.spanCode().trim());
        query.put("location_code", request.locationCode().trim());
        return executeGet(STEEL_ENDPOINT, query, traceId);
    }

    /** 调用 R4 筒仓计量只读接口（入库 5 项不含车辆，出库 7 项含车号与趟次，不附带 task_revision）。 */
    public HttpReadOutcome fetchSiloMetering(SiloQueryRequest request) {
        String traceId = resolveTraceId(request == null ? null : request.traceId());
        if (traceId == null) {
            return invalidLocal(null, "WMS_INVALID_TRACE", "X-Trace-Id 不符合 1–128 位 [A-Za-z0-9._:-] 规范");
        }
        if (request == null || request.direction() == null) {
            return invalidLocal(traceId, "WMS_INVALID_QUERY", "筒仓计量查询缺少必填参数或 direction");
        }
        String projectId = effectiveScope(request.projectId(), props.getProjectId());
        String siteId = effectiveScope(request.siteId(), props.getSiteId());
        String scopeError = validateScope(projectId, siteId);
        if (scopeError != null) {
            return invalidLocal(traceId, "WMS_SCOPE_DENIED", scopeError);
        }
        if (!validParam(request.taskId()) || !validParam(request.siloId())) {
            return invalidLocal(traceId, "WMS_INVALID_QUERY", "task_id / silo_id 缺失或超出 1–64 位合法字符集");
        }

        Map<String, String> query = new LinkedHashMap<>();
        query.put("project_id", projectId);
        query.put("site_id", siteId);
        query.put("task_id", request.taskId().trim());
        query.put("direction", request.direction().name());
        query.put("silo_id", request.siloId().trim());

        boolean hasVehicle = request.vehicleId() != null && !request.vehicleId().isBlank();
        boolean hasTrip = request.vehicleTripId() != null && !request.vehicleTripId().isBlank();
        if (request.direction() == Direction.INBOUND) {
            if (hasVehicle || hasTrip) {
                return invalidLocal(traceId, "WMS_INVALID_QUERY", "筒仓入库（INBOUND）查询不得携带 vehicle_id 或 vehicle_trip_id");
            }
        } else {
            if (!hasVehicle || !hasTrip || !validParam(request.vehicleId()) || !validParam(request.vehicleTripId())) {
                return invalidLocal(traceId, "WMS_INVALID_QUERY", "筒仓出库（OUTBOUND）查询必须提供合法的 vehicle_id 与 vehicle_trip_id");
            }
            query.put("vehicle_id", request.vehicleId().trim());
            query.put("vehicle_trip_id", request.vehicleTripId().trim());
        }
        String invalidExpected = WmsEvidenceEvaluator.validateSiloExpectedQuantities(request);
        if (invalidExpected != null) {
            return invalidLocal(traceId, "WMS_INVALID_QUERY", invalidExpected);
        }
        return executeGet(SILO_ENDPOINT, query, traceId);
    }

    private HttpReadOutcome executeGet(String endpoint, Map<String, String> query, String traceId) {
        if (!props.isEnabled()) {
            return invalidLocal(traceId, "WMS_NOT_CONFIGURED", "WMS 只读对接开关未启用（fail-closed）");
        }
        String issue = configurationIssue();
        if (!issue.isEmpty()) {
            String reason = (props.getBaseUrl() == null || props.getBaseUrl().isBlank())
                    ? "WMS_NOT_CONFIGURED" : "WMS_CONFIG_INVALID";
            return invalidLocal(traceId, reason, issue);
        }

        URI baseUri;
        String token;
        try {
            baseUri = parseBaseUri(props.getBaseUrl());
            token = jwtSigner.sign(props);
        } catch (RuntimeException ex) {
            return invalidLocal(traceId, "WMS_CONFIG_INVALID", ex.getMessage());
        }

        String encodedQuery = query.entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        String baseStr = baseUri.toString();
        while (baseStr.endsWith("/")) {
            baseStr = baseStr.substring(0, baseStr.length() - 1);
        }
        URI targetUri = URI.create(baseStr + endpoint + "?" + encodedQuery);

        long deadlineMs = effectiveDeadlineMs(props.getTimeoutMs());
        int maxBytes = Math.max(1024, Math.min(props.getMaxResponseBytes(), 256 * 1024));

        HttpRequest httpRequest = HttpRequest.newBuilder(targetUri)
                .timeout(Duration.ofMillis(deadlineMs))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + token)
                .header("X-Trace-Id", traceId)
                .header("Cache-Control", "no-store")
                .header("Pragma", "no-cache")
                .GET()
                .build();

        long startedNanos = System.nanoTime();
        var future = http.sendAsync(httpRequest, info -> new LimitedBody(maxBytes));
        try {
            HttpResponse<byte[]> response = future.get(deadlineMs, TimeUnit.MILLISECONDS);
            long latencyMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
            int status = response.statusCode();
            List<String> echoedTraceValues = response.headers().allValues("X-Trace-Id");
            String echoedTrace;
            if (echoedTraceValues.isEmpty()) {
                echoedTrace = null;
            } else if (echoedTraceValues.size() == 1) {
                echoedTrace = echoedTraceValues.get(0);
            } else {
                String first = echoedTraceValues.get(0);
                echoedTrace = (first == null ? "" : (first.length() > 128 ? first.substring(0, 128) : first))
                        + " (+" + (echoedTraceValues.size() - 1) + " duplicate)";
            }

            if (status != 200) {
                String upstreamCode = extractUpstreamCode(response.body());
                String reason = mapHttpErrorReason(status);
                String detail = "HTTP " + status + (upstreamCode != null ? " (" + upstreamCode + ")" : "");
                log.warn("WMS 只读查询返回非 200: endpoint={}, status={}, code={}, traceId={}",
                        endpoint, status, upstreamCode, traceId);
                return new HttpReadOutcome(false, status, traceId, echoedTrace, upstreamCode, reason, detail, null, latencyMs);
            }

            if (echoedTraceValues.size() != 1 || !traceId.equals(echoedTraceValues.get(0))) {
                log.warn("WMS 只读响应 X-Trace-Id 回显异常: endpoint={}, expected={}, count={}, actual={}",
                        endpoint, traceId, echoedTraceValues.size(), echoedTrace);
                return new HttpReadOutcome(false, status, traceId, echoedTrace, null,
                        "WMS_TRACE_MISMATCH",
                        echoedTraceValues.size() > 1
                                ? "响应包含多个 X-Trace-Id 头（仅允许唯一单值回显）"
                                : "响应未回显一致的 X-Trace-Id",
                        null, latencyMs);
            }

            JsonNode body = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response.body());
            if (body == null || !body.isObject()) {
                return new HttpReadOutcome(false, status, traceId, echoedTrace, null,
                        "WMS_INVALID_RESPONSE", "响应体不是合法的 JSON 对象", null, latencyMs);
            }

            for (Map.Entry<String, String> entry : query.entrySet()) {
                String actualVal = body.path(entry.getKey()).textValue();
                if (!entry.getValue().equals(actualVal)) {
                    return new HttpReadOutcome(false, status, traceId, echoedTrace, null,
                            "WMS_SCOPE_MISMATCH", "响应字段 " + entry.getKey() + " 与请求参数不一致", null, latencyMs);
                }
            }
            return new HttpReadOutcome(true, status, traceId, echoedTrace, null, null, null, body, latencyMs);
        } catch (TimeoutException ex) {
            future.cancel(true);
            long latencyMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
            log.warn("WMS 只读查询超时: endpoint={}, timeoutMs={}, traceId={}", endpoint, deadlineMs, traceId);
            return new HttpReadOutcome(false, null, traceId, null, null,
                    "WMS_QUERY_TIMEOUT", "端到端查询超时（>" + deadlineMs + "ms）", null, latencyMs);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            long latencyMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
            return new HttpReadOutcome(false, null, traceId, null, null,
                    "WMS_UNAVAILABLE", "WMS 只读查询线程被中断", null, latencyMs);
        } catch (ExecutionException ex) {
            long latencyMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
            Throwable cause = ex.getCause();
            if (cause instanceof HttpTimeoutException) {
                return new HttpReadOutcome(false, null, traceId, null, null,
                        "WMS_QUERY_TIMEOUT", "HTTP 建连或读响应超时", null, latencyMs);
            }
            if (cause instanceof ResponseTooLargeException) {
                return new HttpReadOutcome(false, null, traceId, null, null,
                        "WMS_RESPONSE_TOO_LARGE", "WMS 响应体超过上限 " + maxBytes + " 字节", null, latencyMs);
            }
            log.warn("WMS 只读服务不可达: endpoint={}, reason={}, traceId={}",
                    endpoint, cause == null ? "unknown" : cause.getClass().getSimpleName(), traceId);
            return new HttpReadOutcome(false, null, traceId, null, null,
                    "WMS_UNAVAILABLE", "WMS 只读服务不可达或网络异常", null, latencyMs);
        } catch (IOException ex) {
            long latencyMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
            return new HttpReadOutcome(false, null, traceId, null, null,
                    "WMS_INVALID_RESPONSE", "WMS 响应 JSON 解析失败", null, latencyMs);
        }
    }

    private String extractUpstreamCode(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(rawBody);
            if (node != null && node.isObject()) {
                String code = node.path("code").textValue();
                if (code != null && !code.isBlank() && code.length() <= 128) {
                    return code.trim();
                }
            }
        } catch (IOException ignored) {
            // 错误体非 JSON 时保持 null
        }
        return null;
    }

    private static String mapHttpErrorReason(int status) {
        return switch (status) {
            case 400 -> "WMS_BAD_REQUEST";
            case 401 -> "WMS_UNAUTHENTICATED";
            case 403 -> "WMS_SCOPE_DENIED";
            case 404 -> "WMS_RESOURCE_NOT_FOUND";
            case 405 -> "WMS_METHOD_NOT_ALLOWED";
            case 503 -> "WMS_EVIDENCE_UNAVAILABLE";
            default -> "WMS_HTTP_ERROR";
        };
    }

    private String validateScope(String projectId, String siteId) {
        if (!validParam(projectId) || !validParam(siteId)) {
            return "project_id 或 site_id 缺失或格式非法";
        }
        if (!props.getProjectId().isBlank() && !props.getProjectId().equals(projectId)) {
            return "project_id 不在当前 SCS 授权范围内";
        }
        if (!props.getSiteId().isBlank() && !props.getSiteId().equals(siteId)) {
            return "site_id 不在当前 SCS 授权范围内";
        }
        return null;
    }

    private static String effectiveScope(String supplied, String configuredDefault) {
        if (supplied != null && !supplied.isBlank()) {
            return supplied.trim();
        }
        return configuredDefault == null ? "" : configuredDefault.trim();
    }

    private static boolean validParam(String value) {
        return value != null && PARAM_PATTERN.matcher(value.trim()).matches();
    }

    private static String resolveTraceId(String supplied) {
        if (supplied == null || supplied.isBlank()) {
            return "scs-wms-" + UUID.randomUUID();
        }
        String trimmed = supplied.trim();
        return TRACE_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }

    private static HttpReadOutcome invalidLocal(String traceId, String reason, String detail) {
        return new HttpReadOutcome(false, null, traceId, null, null, reason, detail, null, 0L);
    }

    static URI parseBaseUri(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("WMS 只读服务地址为空");
        }
        URI uri;
        try {
            uri = URI.create(raw.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("WMS 只读服务地址格式非法");
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("WMS 只读服务地址协议仅允许 http/https");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("WMS 只读服务地址缺少主机名");
        }
        if (uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("WMS 只读服务地址不得包含账号口令、查询串或片段");
        }
        return uri;
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private final int maxBytes;
        private Flow.Subscription subscription;
        private long total;

        private LimitedBody(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            this.subscription = value;
            delegate.onSubscribe(value);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer buf : items) {
                total += buf.remaining();
            }
            if (total > maxBytes) {
                delegate.onError(new ResponseTooLargeException());
                if (subscription != null) {
                    subscription.cancel();
                }
                return;
            }
            delegate.onNext(items);
        }

        @Override
        public void onError(Throwable throwable) {
            delegate.onError(throwable);
        }

        @Override
        public void onComplete() {
            delegate.onComplete();
        }
    }

    private static final class ResponseTooLargeException extends IOException {
    }
}
