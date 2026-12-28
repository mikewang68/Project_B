package com.bproject.safety.module.psms;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.error.ErrorCodes;
import com.bproject.safety.common.web.TraceIdFilter;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RawActiveOrderRow;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RawActiveOrdersEnvelope;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RawTimelineEnvelope;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RawTimelineRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

/**
 * S1（工艺管理系统 / PSMS）只读接口后端客户端。
 *
 * <p>对接已有只读接口：
 * <ul>
 *   <li>{@code GET /api/v1/process/active-orders}（API_SCS_EX_ACTIVE_WO）</li>
 *   <li>{@code GET /api/v1/process/timeline?taskId=...}（API_SCS_EX_WO_TIMELINE）</li>
 * </ul>
 * 仅在服务端发起请求，凭据取自服务端配置（对应 S1 的 {@code GY_SCS_READ_TOKEN}），
 * 严禁透传至前端或写入日志/URL。</p>
 */
@Component
@ConditionalOnProperty(name = "app.psms-integration.enabled", havingValue = "true")
public class PsmsProcessReadClient {

    private static final Logger log = LoggerFactory.getLogger(PsmsProcessReadClient.class);

    public record ReadResult<T>(
            String status,
            String note,
            Integer httpStatus,
            T payload) {
        public boolean ok() {
            return "CONNECTED".equals(status);
        }
    }

    private final PsmsIntegrationProperties props;
    private final ObjectMapper mapper;
    private final HttpClient directHttpClient;
    @Autowired(required = false)
    private PsmsScopeValidator scopeValidator;

    public PsmsProcessReadClient(PsmsIntegrationProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
        this.directHttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(500, props.getConnectTimeoutMs())))
                .proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public ReadResult<RawActiveOrdersEnvelope> fetchActiveOrders() {
        String rawBase = props.getProcessBaseUrl();
        if (rawBase == null || rawBase.isBlank()) {
            return new ReadResult<>("DISCONNECTED", "未配置工艺只读服务地址（processBaseUrl）", null, null);
        }
        String baseUrl;
        try {
            baseUrl = PsmsEndpointGuard.validateProcessBaseUrl(rawBase, props.isAllowLoopbackHttp());
        } catch (IllegalArgumentException ex) {
            return new ReadResult<>("CONFIG_REJECTED", ex.getMessage(), null, null);
        }
        String tokenError = validateReadToken();
        if (tokenError != null) {
            return new ReadResult<>("FORBIDDEN", tokenError, 403, null);
        }
        URI uri = URI.create(baseUrl + "/api/v1/process/active-orders");
        return executeGet(uri, props.getProcessReadToken(), this::parseActiveOrdersEnvelope);
    }

    public ReadResult<RawTimelineEnvelope> fetchTimeline(String taskId) {
        if (!PsmsEndpointGuard.isSafeIdentifier(taskId)) {
            throw ApiException.badRequest("查询工艺时间轴必须提供合法的 taskId（不含空白或路径分隔符）");
        }
        String cleanTaskId = taskId.trim();
        String rawBase = props.getProcessBaseUrl();
        if (rawBase == null || rawBase.isBlank()) {
            return new ReadResult<>("DISCONNECTED", "未配置工艺只读服务地址（processBaseUrl）", null, null);
        }
        String baseUrl;
        try {
            baseUrl = PsmsEndpointGuard.validateProcessBaseUrl(rawBase, props.isAllowLoopbackHttp());
        } catch (IllegalArgumentException ex) {
            return new ReadResult<>("CONFIG_REJECTED", ex.getMessage(), null, null);
        }
        String tokenError = validateReadToken();
        if (tokenError != null) {
            return new ReadResult<>("FORBIDDEN", tokenError, 403, null);
        }
        String encoded = UriUtils.encodeQueryParam(cleanTaskId, StandardCharsets.UTF_8);
        URI uri = URI.create(baseUrl + "/api/v1/process/timeline?taskId=" + encoded);
        return executeGet(uri, props.getProcessReadToken(), this::parseTimelineEnvelope);
    }

    private String validateReadToken() {
        if (scopeValidator != null) {
            return scopeValidator.checkProcessReadTokenIsolation();
        }
        String token = props.getProcessReadToken();
        if (token == null || token.isBlank()) {
            return "未配置工艺只读服务凭据（GY_SCS_READ_TOKEN）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(token, props.getInboundServiceToken(), props.getRevocationCallbackToken())) {
            return "工艺三方向服务凭据必须相互独立，禁止复用（fail-closed）";
        }
        return null;
    }

    private <T> ReadResult<T> executeGet(URI uri, String token, BodyParser<T> parser) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(Math.max(500, props.getReadTimeoutMs())))
                .GET()
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json");
        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
        if (traceId != null && !traceId.isBlank()) {
            builder.header(TraceIdFilter.HEADER, traceId);
        }
        try {
            HttpResponse<String> response = directHttpClient.send(
                    builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = response.statusCode();
            if (code == 400) {
                throw ApiException.badRequest("工艺接口拒绝请求参数（HTTP 400）");
            }
            if (code == 401 || code == 403) {
                return new ReadResult<>("FORBIDDEN", "工艺只读凭据无效或无权访问（HTTP " + code + "）", code, null);
            }
            if (code < 200 || code >= 300) {
                return new ReadResult<>("UPSTREAM_ERROR", "工艺只读接口返回异常状态 HTTP " + code, code, null);
            }
            String bodyText = response.body();
            if (bodyText != null && !token.isBlank() && bodyText.contains(token)) {
                return new ReadResult<>("INVALID_RESPONSE", "工艺接口响应异常包含敏感凭据，已拒绝解析", code, null);
            }
            JsonNode root = mapper.readTree(bodyText);
            if (root == null || !root.isObject() || !root.path("data").isArray()) {
                return new ReadResult<>("INVALID_RESPONSE", "工艺接口返回结构缺少 data 数组", code, null);
            }
            T parsed = parser.parse(root);
            return new ReadResult<>("CONNECTED", "已连通工艺只读接口", code, parsed);
        } catch (ApiException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("调用工艺只读接口被中断: path={}", uri.getPath());
            return new ReadResult<>("DISCONNECTED", "工艺只读请求被中断", null, null);
        } catch (IOException ex) {
            log.warn("调用工艺只读接口不可达: path={}, reason={}", uri.getPath(), ex.getClass().getSimpleName());
            return new ReadResult<>("DISCONNECTED", "工艺只读服务断连或超时，不推断区域安全", null, null);
        } catch (RuntimeException ex) {
            log.warn("解析工艺只读响应失败: path={}, reason={}", uri.getPath(), ex.getMessage());
            return new ReadResult<>("INVALID_RESPONSE", "工艺响应报文格式不合法", null, null);
        }
    }

    private RawActiveOrdersEnvelope parseActiveOrdersEnvelope(JsonNode root) {
        Long revision = root.path("revision").isIntegralNumber() ? root.path("revision").longValue() : null;
        List<RawActiveOrderRow> rows = new ArrayList<>();
        for (JsonNode item : root.path("data")) {
            if (!item.isObject()) {
                continue;
            }
            String taskId = textOrNull(item, "taskId");
            if (taskId == null) {
                continue;
            }
            Integer version = item.path("version").isIntegralNumber() ? item.path("version").intValue() : null;
            Integer step = item.path("step").isIntegralNumber() ? item.path("step").intValue() : null;
            Boolean blocked = item.path("blocked").isBoolean() ? item.path("blocked").booleanValue() : null;
            rows.add(new RawActiveOrderRow(
                    taskId,
                    version,
                    textOrNull(item, "cargo"),
                    textOrNull(item, "spec"),
                    textOrNull(item, "stage"),
                    step,
                    textOrNull(item, "node"),
                    textOrNull(item, "device"),
                    textOrNull(item, "workPosition"),
                    textOrNull(item, "storage"),
                    blocked,
                    textOrNull(item, "updatedAt")));
        }
        return new RawActiveOrdersEnvelope(revision, List.copyOf(rows));
    }

    private RawTimelineEnvelope parseTimelineEnvelope(JsonNode root) {
        Long revision = root.path("revision").isIntegralNumber() ? root.path("revision").longValue() : null;
        List<RawTimelineRow> rows = new ArrayList<>();
        for (JsonNode item : root.path("data")) {
            if (!item.isObject()) {
                continue;
            }
            Integer version = item.path("version").isIntegralNumber() ? item.path("version").intValue() : null;
            rows.add(new RawTimelineRow(
                    textOrNull(item, "taskId"),
                    version,
                    textOrNull(item, "stage"),
                    textOrNull(item, "action"),
                    textOrNull(item, "node"),
                    textOrNull(item, "commandId"),
                    textOrNull(item, "occurredAt"),
                    textOrNull(item, "receivedAt"),
                    textOrNull(item, "location"),
                    textOrNull(item, "exceptionId")));
        }
        return new RawTimelineEnvelope(revision, List.copyOf(rows));
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (v.isNull() || v.isMissingNode() || !v.isTextual()) {
            return null;
        }
        String text = v.asText().trim();
        return text.isEmpty() ? null : text;
    }

    @FunctionalInterface
    private interface BodyParser<T> {
        T parse(JsonNode root);
    }
}
