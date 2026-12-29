package com.bproject.safety.module.psms;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.web.TraceIdFilter;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OutboxItemView;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevocationRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 许可撤销主动回传发件箱（保留未确认事件、按原许可号与原事件号有界补投、超时告警升级）。
 *
 * <p>确认条件（严禁仅凭 HTTP 200 误判已落账）：S1 响应必须为 2xx 且 JSON 中回显与原事件一致的
 * {@code eventId} 与 {@code permitId}，否则保留未确认状态继续有界补投，超限后升级安全告警。</p>
 */
@Service
@ConditionalOnProperty(name = "app.psms-integration.enabled", havingValue = "true")
public class PsmsRevocationOutboxService {

    private static final Logger log = LoggerFactory.getLogger(PsmsRevocationOutboxService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private static final class OutboxEntry {
        final RevocationRecord record;
        final String payloadJson;
        String deliveryState = "PENDING";
        int attemptCount = 0;
        Instant firstAttemptAt;
        Instant lastAttemptAt;
        Instant nextAttemptAt;
        Instant acknowledgedAt;
        String lastHttpStatus;
        String lastError;
        String alertId;
        /** 外呼进行中互斥标记：防止定时任务与手动触发并发重投同一撤销事件。 */
        boolean inFlight = false;

        OutboxEntry(RevocationRecord record, String payloadJson, Instant now) {
            this.record = record;
            this.payloadJson = payloadJson;
            this.nextAttemptAt = now;
        }
    }

    private final PsmsIntegrationProperties props;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final HttpClient directHttpClient;
    @Autowired(required = false)
    private AlertService alertService;
    @Autowired(required = false)
    private PsmsScopeValidator scopeValidator;

    private final Map<String, OutboxEntry> entriesByEventId = new LinkedHashMap<>();

    public PsmsRevocationOutboxService(PsmsIntegrationProperties props, ObjectMapper mapper, Clock clock) {
        this.props = props;
        this.mapper = mapper;
        this.clock = clock;
        this.directHttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(500, props.getConnectTimeoutMs())))
                .proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /** 持久化撤销待回传事件，并立即执行首次推送尝试。 */
    public OutboxItemView enqueueAndAttempt(RevocationRecord record) {
        if (record == null || !PsmsEndpointGuard.isSafeAsciiIdentifier(record.eventId())) {
            throw ApiException.badRequest("撤销事件号 eventId 仅允许可见 ASCII 安全字符（禁止空白、控制字符或非 ASCII 字符）");
        }
        OutboxEntry entry;
        synchronized (this) {
            OutboxEntry existing = entriesByEventId.get(record.eventId());
            if (existing != null) {
                return toView(existing);
            }
            String json = serializeDraftPayload(record);
            entry = new OutboxEntry(record, json, clock.instant());
            entriesByEventId.put(record.eventId(), entry);
        }
        attemptOne(entry);
        synchronized (this) {
            return toView(entry);
        }
    }

    /** 定时扫描未确认事件，按原事件号和原许可号执行有界补投。 */
    @Scheduled(fixedDelayString = "${app.psms-integration.revocation-retry-interval-ms:2000}")
    public void scheduledDispatch() {
        dispatchDue();
    }

    /** 手动或定时触发一轮到期未确认事件的补投（返回本轮处理后的发件箱视图列表）。 */
    public List<OutboxItemView> dispatchDue() {
        Instant now = clock.instant();
        boolean callbackReady = isCallbackUrlPresent();
        List<OutboxEntry> due = new ArrayList<>();
        synchronized (this) {
            for (OutboxEntry entry : entriesByEventId.values()) {
                if (entry.inFlight) {
                    continue;
                }
                if ("PENDING_CALLBACK_CONFIG".equals(entry.deliveryState)) {
                    if (callbackReady) {
                        due.add(entry);
                    }
                    continue;
                }
                if (("PENDING".equals(entry.deliveryState) || "RETRYING".equals(entry.deliveryState))
                        && entry.nextAttemptAt != null && !now.isBefore(entry.nextAttemptAt)) {
                    due.add(entry);
                }
            }
        }
        for (OutboxEntry entry : due) {
            attemptOne(entry);
        }
        return listAll();
    }

    public synchronized Optional<OutboxItemView> findByEventId(String eventId) {
        OutboxEntry entry = entriesByEventId.get(eventId);
        return entry == null ? Optional.empty() : Optional.of(toView(entry));
    }

    public synchronized List<OutboxItemView> listAll() {
        return entriesByEventId.values().stream().map(this::toView).toList();
    }

    public synchronized List<OutboxItemView> listUnconfirmed() {
        return entriesByEventId.values().stream()
                .filter(e -> !"ACKNOWLEDGED".equals(e.deliveryState))
                .map(this::toView)
                .toList();
    }

    synchronized void resetForTest() {
        entriesByEventId.clear();
    }

    private void attemptOne(OutboxEntry entry) {
        Instant now = clock.instant();
        int maxAttempts = Math.max(1, props.getRevocationMaxAttempts());
        long retryIntervalMs = Math.max(200L, props.getRevocationRetryIntervalMs());
        long ackDeadlineMs = Math.max(retryIntervalMs, props.getRevocationAckDeadlineMs());

        synchronized (this) {
            if (entry.inFlight || "ACKNOWLEDGED".equals(entry.deliveryState) || "ESCALATED".equals(entry.deliveryState)) {
                return;
            }
            // 回调地址未配置时严禁默认投递或猜测地址：保留待投并上报，待地址配置后按原文补投
            if (!isCallbackUrlPresent()) {
                String missingMsg = "未配置 S1 撤销回调地址（revocationCallbackUrl），已保留待投并上报，禁止默认投递";
                if (maxAttempts <= 1) {
                    if (entry.firstAttemptAt == null) {
                        entry.firstAttemptAt = now;
                    }
                    entry.attemptCount++;
                    entry.lastAttemptAt = now;
                    escalateLocked(entry, now, missingMsg);
                } else {
                    entry.deliveryState = "PENDING_CALLBACK_CONFIG";
                    entry.nextAttemptAt = null;
                    entry.lastHttpStatus = null;
                    entry.lastError = missingMsg;
                }
                return;
            }
            if (entry.firstAttemptAt == null) {
                entry.firstAttemptAt = now;
            }
            if (entry.attemptCount >= maxAttempts
                    || !now.isBefore(entry.firstAttemptAt.plusMillis(ackDeadlineMs)) && entry.attemptCount > 0) {
                escalateLocked(entry, now, "撤销通知超过有界重投次数或确认时限，仍未获得 S1 回显确认");
                return;
            }
            entry.attemptCount++;
            entry.lastAttemptAt = now;
            entry.inFlight = true;
        }

        try {
            DeliveryOutcome outcome = sendHttp(entry);

            synchronized (this) {
                entry.lastHttpStatus = outcome.httpStatus();
                entry.lastError = outcome.error();
                if (outcome.confirmed()) {
                    entry.deliveryState = "ACKNOWLEDGED";
                    entry.acknowledgedAt = clock.instant();
                    entry.nextAttemptAt = null;
                    return;
                }
                Instant finishedAt = clock.instant();
                if (outcome.manualEscalation()) {
                    escalateLocked(entry, finishedAt,
                            outcome.error() != null ? outcome.error() : "S1 撤销回调返回不可重试冲突或权限错误，转人工核对");
                    return;
                }
                boolean exhausted = entry.attemptCount >= maxAttempts
                        || !finishedAt.isBefore(entry.firstAttemptAt.plusMillis(ackDeadlineMs));
                if (exhausted) {
                    escalateLocked(entry, finishedAt,
                            outcome.error() != null ? outcome.error() : "撤销通知有界补投耗尽，未收到 S1 确认");
                } else {
                    entry.deliveryState = "RETRYING";
                    Instant candidateNext = finishedAt.plusMillis(retryIntervalMs);
                    Instant deadline = entry.firstAttemptAt.plusMillis(ackDeadlineMs);
                    entry.nextAttemptAt = candidateNext.isAfter(deadline) ? deadline : candidateNext;
                }
            }
        } finally {
            synchronized (this) {
                entry.inFlight = false;
            }
        }
    }

    private boolean isCallbackUrlPresent() {
        String callbackUrl = props.getRevocationCallbackUrl();
        return callbackUrl != null && !callbackUrl.isBlank();
    }

    private DeliveryOutcome sendHttp(OutboxEntry entry) {
        String callbackUrl = props.getRevocationCallbackUrl();
        if (callbackUrl == null || callbackUrl.isBlank()) {
            return new DeliveryOutcome(false, false, null, "未配置 S1 撤销回调地址（revocationCallbackUrl），已保留待投并上报，禁止默认投递");
        }
        URI uri;
        try {
            uri = PsmsEndpointGuard.validateRevocationCallbackUrl(callbackUrl, props.isAllowLoopbackHttp());
        } catch (IllegalArgumentException ex) {
            return new DeliveryOutcome(false, true, null, ex.getMessage());
        }

        String tokenError = validateCallbackToken();
        if (tokenError != null) {
            return new DeliveryOutcome(false, true, null, tokenError);
        }

        if (entry.payloadJson.length() > PsmsEndpointGuard.MAX_REVOCATION_PAYLOAD_CHARS) {
            return new DeliveryOutcome(false, true, null,
                    "撤销通知 JSON 超过 16384 字符契约上限，停止投递并转人工核对");
        }
        if (!PsmsEndpointGuard.isSafeAsciiIdentifier(entry.record.eventId())) {
            return new DeliveryOutcome(false, true, null,
                    "撤销事件号 eventId 含非法非 ASCII 或控制字符，无法写入 Idempotency-Key，停止投递并转人工核对");
        }
        if (entry.record.permitRevision() <= 0
                || !"撤销".equals(entry.record.status())
                || !"REVOKED".equals(entry.record.statusCode())) {
            return new DeliveryOutcome(false, true, null,
                    "撤销通知关键字段不满足契约（permitRevision>0 / status=撤销 / statusCode=REVOKED），停止投递并转人工核对");
        }

        String token = props.getRevocationCallbackToken();
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(Math.max(500, props.getReadTimeoutMs())))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Idempotency-Key", entry.record.eventId())
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(entry.payloadJson, StandardCharsets.UTF_8));
        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
        if (traceId != null && !traceId.isBlank()) {
            req.header(TraceIdFilter.HEADER, traceId);
        }

        try {
            HttpResponse<String> response = directHttpClient.send(
                    req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                return new DeliveryOutcome(false, true, String.valueOf(status),
                        "S1 撤销回调权限/凭据错误（HTTP " + status + "），停止自动重试并转人工核对");
            }
            if (status == 409) {
                return new DeliveryOutcome(false, true, "409",
                        "S1 撤销回调返回异文或范围冲突（HTTP 409），停止自动重试并转人工核对");
            }
            if (status == 400 || status == 413) {
                return new DeliveryOutcome(false, true, String.valueOf(status),
                        "S1 撤销回调拒绝报文格式或长度（HTTP " + status + "），停止自动重试并转人工核对");
            }
            if (status != 200) {
                return new DeliveryOutcome(false, false, String.valueOf(status),
                        "S1 撤销回调返回非 200 状态: HTTP " + status);
            }
            if (isEchoConfirmed(response.body(), entry.record.eventId(), entry.record.permitId(), token)) {
                return new DeliveryOutcome(true, false, "200", null);
            }
            return new DeliveryOutcome(false, false, "200",
                    "S1 返回 HTTP 200 但未完整回显 ok=true、eventId、permitId 与 subsequentActionBlocked=true，视为未确认");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new DeliveryOutcome(false, false, null, "撤销回传请求被中断");
        } catch (IOException ex) {
            log.warn("许可撤销主动回传失败: eventId={}, permitId={}, attempt={}, err={}",
                    entry.record.eventId(), entry.record.permitId(), entry.attemptCount, ex.getClass().getSimpleName());
            return new DeliveryOutcome(false, false, null, "S1 撤销回调不可达或超时: " + ex.getClass().getSimpleName());
        }
    }

    private String validateCallbackToken() {
        if (scopeValidator != null) {
            return scopeValidator.checkRevocationCallbackTokenIsolation();
        }
        String token = props.getRevocationCallbackToken();
        if (token == null || token.isBlank()) {
            return "未配置 S1 撤销回调服务凭据（PSMS_REVOCATION_CALLBACK_TOKEN）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(token, props.getProcessReadToken(), props.getInboundServiceToken())) {
            return "工艺三方向服务凭据必须相互独立，禁止复用（fail-closed）";
        }
        return null;
    }

    private boolean isEchoConfirmed(String body, String expectedEventId, String expectedPermitId, String token) {
        if (body == null || body.isBlank()) {
            return false;
        }
        if (token != null && !token.isBlank() && body.contains(token)) {
            return false;
        }
        try {
            JsonNode root = mapper.readTree(body);
            if (root == null || !root.isObject()) {
                return false;
            }
            JsonNode target = root.has("data") && root.path("data").isObject() ? root.path("data") : root;
            boolean okFlag = target.path("ok").isBoolean() && target.path("ok").booleanValue();
            boolean blockedFlag = target.path("subsequentActionBlocked").isBoolean()
                    && target.path("subsequentActionBlocked").booleanValue();
            String echoedEventId = target.path("eventId").asText("");
            String echoedPermitId = target.path("permitId").asText("");
            return okFlag && blockedFlag
                    && expectedEventId.equals(echoedEventId)
                    && expectedPermitId.equals(echoedPermitId);
        } catch (IOException ex) {
            return false;
        }
    }

    private void escalateLocked(OutboxEntry entry, Instant now, String reason) {
        entry.deliveryState = "ESCALATED";
        entry.nextAttemptAt = null;
        entry.lastError = reason;
        if (entry.alertId == null && alertService != null) {
            try {
                var evidence = new AlertEvidence.MetricEvidence(
                        "system-metric",
                        List.of(
                                new AlertEvidence.MetricItem("撤销事件号", entry.record.eventId(), "error"),
                                new AlertEvidence.MetricItem("原许可号", entry.record.permitId(), "error"),
                                new AlertEvidence.MetricItem("工艺工单号", entry.record.taskId(), "warn"),
                                new AlertEvidence.MetricItem("已尝试次数", entry.attemptCount + "/" + props.getRevocationMaxAttempts(), "error")),
                        reason,
                        List.of());
                var draft = new AlertService.NewRiskAlert(
                        "安全联锁",
                        "PSMS_REVOCATION_ACK_TIMEOUT:" + entry.record.eventId() + ":" + entry.record.permitId(),
                        "工艺许可撤销回传超时未确认 · " + entry.record.permitId(),
                        "联锁通信异常",
                        RiskLevels.URGENT,
                        entry.record.areaCode(),
                        entry.record.taskId(),
                        null,
                        null,
                        DecisionSources.RULE,
                        "PSMS_REVOCATION_OUTBOX",
                        "v1",
                        0,
                        evidence,
                        "撤销事件 " + entry.record.eventId() + "（许可 " + entry.record.permitId() + "）未获得 S1 回显确认",
                        reason + "；请人工确认工艺侧已阻断后续动作启动");
                String pid = props.getProjectId();
                String rid = props.getRegionId();
                com.bproject.iam.context.ScopeTriple psmsScope =
                        (pid != null && !pid.isBlank() && rid != null && !rid.isBlank())
                                ? new com.bproject.iam.context.ScopeTriple(pid.trim(), rid.trim(), "SCS")
                                : null;
                var created = psmsScope != null
                        ? com.bproject.safety.config.ScsCentralScope.callInBackgroundScope(
                                psmsScope, () -> alertService.createRiskAlert(draft, psmsScope))
                        : alertService.createRiskAlert(draft);
                if (created != null) {
                    entry.alertId = created.id;
                }
            } catch (RuntimeException ex) {
                log.warn("撤销回传超时告警生成失败: eventId={}, err={}", entry.record.eventId(), ex.getMessage());
            }
        }
    }

    private String serializeDraftPayload(RevocationRecord r) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventId", r.eventId());
        body.put("taskId", r.taskId());
        body.put("permitId", r.permitId());
        body.put("permitRevision", r.permitRevision());
        body.put("areaCode", r.areaCode());
        body.put("workPosition", r.workPosition());
        body.put("action", r.action());
        body.put("status", r.status());
        body.put("statusCode", r.statusCode());
        body.put("occurredAt", r.occurredAt());
        body.put("reason", r.reason());
        body.put("evidenceRef", r.evidenceRef());
        try {
            return mapper.writeValueAsString(body);
        } catch (IOException ex) {
            throw new IllegalStateException("序列化撤销通知报文失败", ex);
        }
    }

    private OutboxItemView toView(OutboxEntry e) {
        return new OutboxItemView(
                e.record.eventId(),
                e.record.taskId(),
                e.record.permitId(),
                e.record.permitRevision(),
                e.deliveryState,
                e.attemptCount,
                Math.max(1, props.getRevocationMaxAttempts()),
                iso(e.firstAttemptAt),
                iso(e.lastAttemptAt),
                iso(e.nextAttemptAt),
                iso(e.acknowledgedAt),
                e.lastHttpStatus,
                e.lastError,
                e.alertId);
    }

    private static String iso(Instant value) {
        return value == null ? null : OffsetDateTime.ofInstant(value, SHANGHAI)
                .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private record DeliveryOutcome(boolean confirmed, boolean manualEscalation, String httpStatus, String error) {
    }
}
