package com.bproject.safety.module.wms;

import com.bproject.safety.module.wms.WmsDtos.Direction;
import com.bproject.safety.module.wms.WmsDtos.HttpReadOutcome;
import com.bproject.safety.module.wms.WmsDtos.SiloCheckKind;
import com.bproject.safety.module.wms.WmsDtos.SiloObserved;
import com.bproject.safety.module.wms.WmsDtos.SiloQueryRequest;
import com.bproject.safety.module.wms.WmsDtos.SteelObserved;
import com.bproject.safety.module.wms.WmsDtos.SteelQueryRequest;
import com.bproject.safety.module.wms.WmsDtos.VerdictDecision;
import com.bproject.safety.module.wms.WmsDtos.WmsEvidenceVerdict;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 第四阶段（R4）WMS 只读证据判定器（真实 UTC 时钟，缺失值绝不按 0 处理）。
 *
 * <p>严格实现 R4 文档全部业务与时效判定：
 * <ul>
 *   <li>钢材 3000ms / 料位 5000ms / 称重 1000ms 新鲜度校验（均含边界，不得用查询时间替代 {@code ts_event}）；</li>
 *   <li>完整兼容 R4 可缺省字段语义（入库无 {@code available_for_picking}、出库无 {@code incoming_expected_kg}、
 *       皮重先到省略 {@code loaded_qty_kg}/{@code weight_ts_event}、无有效票据省略对应字段且质量为 {@code UNCERTAIN}）；</li>
 *   <li>未知、超时、HTTP 异常、质量非 {@code GOOD} 或证据缺失一律输出 {@code UNKNOWN}（或条件不满足输出 {@code FAIL}），
 *       绝不放行、绝不签发许可、绝不下发动作。</li>
 * </ul>
 */
@Component
public class WmsEvidenceEvaluator {

    static final int MAX_SPAN_HISTORY = 4096;
    private static final Set<String> FLOW_STATES = Set.of("IDLE", "ACTIVE");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final Instant LATEST_VALID_INSTANT = Instant.parse("9999-12-31T00:00:00Z");

    private final WmsIntegrationProperties props;
    private final Clock clock;
    private final int maxSpanHistory;
    private final Object spanHistoryLock = new Object();
    private final LinkedHashMap<String, SpanObservation> spanHistory = new LinkedHashMap<>(64, 0.75f, false);

    private record SpanObservation(
            String spanScopeKey,
            String locationCode,
            long stockRevision,
            boolean isolated,
            Instant sampledAt,
            Instant isolatedAt) {
    }

    @Autowired
    public WmsEvidenceEvaluator(WmsIntegrationProperties props) {
        this(props, Clock.systemUTC(), MAX_SPAN_HISTORY);
    }

    public WmsEvidenceEvaluator(WmsIntegrationProperties props, Clock clock) {
        this(props, clock, MAX_SPAN_HISTORY);
    }

    WmsEvidenceEvaluator(WmsIntegrationProperties props, Clock clock, int maxSpanHistory) {
        this.props = props;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.maxSpanHistory = Math.max(1, maxSpanHistory);
    }

    /** 清理内存中的钢材跨位版本与隔离观测缓存（供测试隔离使用）。 */
    public void clearSpanHistory() {
        synchronized (spanHistoryLock) {
            spanHistory.clear();
        }
    }

    int spanHistorySize() {
        synchronized (spanHistoryLock) {
            return spanHistory.size();
        }
    }

    public WmsEvidenceVerdict evaluateSteel(SteelQueryRequest request, HttpReadOutcome outcome) {
        Instant now = clock.instant();
        String projectId = effective(request == null ? null : request.projectId(), props.getProjectId());
        String siteId = effective(request == null ? null : request.siteId(), props.getSiteId());
        String taskId = request == null ? null : request.taskId();
        String direction = request == null || request.direction() == null ? null : request.direction().name();
        String target = request == null ? null : (safe(request.spanCode()) + "/" + safe(request.locationCode()));

        if (!outcome.ok()) {
            return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, "STEEL", outcome, VerdictDecision.UNKNOWN, outcome.errorReason(), outcome.errorDetail(),
                    null, "UNCERTAIN", null, null);
        }

        String invalidExpected = validateSteelExpectedQuantities(request);
        if (invalidExpected != null) {
            return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, "STEEL", outcome, VerdictDecision.UNKNOWN, "WMS_INVALID_QUERY",
                    invalidExpected, null, "UNCERTAIN", null, null);
        }

        JsonNode body = outcome.body();
        SteelObserved observed = extractSteelObserved(body);
        String verRef = formatSteelRef(observed);

        Instant sampledAt = parseInstant(body.path("ts_event"));
        String quality = textOrNull(body, "quality_code");
        if (sampledAt == null || sampledAt.isAfter(now)) {
            return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, "STEEL", outcome, VerdictDecision.UNKNOWN, "WMS_SAMPLE_TIME_INVALID",
                    "钢材 ts_event 缺失、格式非法或晚于当前 UTC 时间", observed.tsEvent(), "UNCERTAIN", verRef, observed);
        }
        if ("STALE".equals(quality) || sampledAt.plusMillis(props.getSteelMaxAgeMs()).isBefore(now)) {
            return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, "STEEL", outcome, VerdictDecision.UNKNOWN, "WMS_STEEL_STALE",
                    "钢材采样已超过 " + props.getSteelMaxAgeMs() + "ms 或质量为 STALE", formatUtc(sampledAt), "STALE", verRef, observed);
        }
        if (!"GOOD".equals(quality)) {
            return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, "STEEL", outcome, VerdictDecision.UNKNOWN, "WMS_QUALITY_UNCERTAIN",
                    "钢材采样质量非 GOOD（actual=" + quality + "）", formatUtc(sampledAt), quality == null ? "UNCERTAIN" : quality, verRef, observed);
        }

        if (isBlank(observed.spanCode())
                || isBlank(observed.locationCode())
                || observed.stockRevision() == null || observed.stockRevision() <= 0
                || observed.inventoryInProgress() == null
                || observed.isolationActive() == null
                || observed.stockFrozen() == null
                || !body.has("lock")) {
            return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, "STEEL", outcome, VerdictDecision.UNKNOWN, "WMS_INVALID_RESPONSE",
                    "钢材响应缺少 span_code / location_code / stock_revision / 隔离布尔标记或 lock 字段",
                    formatUtc(sampledAt), "UNCERTAIN", verRef, observed);
        }

        boolean isolated = observed.inventoryInProgress() || observed.isolationActive() || observed.stockFrozen();
        String normSpan = normalizeKeyPart(observed.spanCode());
        String normLoc = normalizeKeyPart(observed.locationCode());
        String spanScopeKey = normalizeKeyPart(projectId) + "|" + normalizeKeyPart(siteId) + "|" + normSpan;
        String locKey = spanScopeKey + "|" + normLoc;

        boolean otherLocationIsolated;
        synchronized (spanHistoryLock) {
            SpanObservation prior = spanHistory.get(locKey);
            if (prior != null && (observed.stockRevision() < prior.stockRevision()
                    || sampledAt.isBefore(prior.sampledAt()))) {
                return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, "STEEL", outcome, VerdictDecision.UNKNOWN, "WMS_STOCK_VERSION_REGRESSED",
                        "钢材库存版本或采样时间回退（priorRev=" + prior.stockRevision() + ", currentRev=" + observed.stockRevision() + "）",
                        formatUtc(sampledAt), "UNCERTAIN", verRef, observed);
            }

            if (!isolated) {
                Instant clearanceAt = request.fieldClearanceAt();
                if (clearanceAt != null && clearanceAt.isAfter(now)) {
                    return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                            target, "STEEL", outcome, VerdictDecision.UNKNOWN, "WMS_CLEARANCE_TIME_INVALID",
                            "现场清场时间 field_clearance_at 晚于当前 UTC 时间，拒绝解除隔离",
                            formatUtc(sampledAt), "UNCERTAIN", verRef, observed);
                }
                if (prior != null && prior.isolated()) {
                    boolean versionAdvanced = observed.stockRevision() > prior.stockRevision();
                    boolean clearedAfterIsolation = clearanceAt != null
                            && !clearanceAt.isAfter(now)
                            && clearanceAt.isAfter(prior.isolatedAt());
                    if (!versionAdvanced || !clearedAfterIsolation) {
                        return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                                target, "STEEL", outcome, VerdictDecision.FAIL, "WMS_SPAN_ISOLATION_RELEASE_PENDING",
                                "隔离解除需同时满足库存版本递增且具备晚于隔离时刻的现场清场实测证据",
                                formatUtc(sampledAt), "GOOD", verRef, observed);
                    }
                }
            }

            if (prior == null || observed.stockRevision() != prior.stockRevision()
                    || isolated != prior.isolated() || sampledAt.isAfter(prior.sampledAt())) {
                Instant isolatedAt = (isolated && prior != null && prior.isolated()
                        && observed.stockRevision() == prior.stockRevision())
                        ? prior.isolatedAt() : sampledAt;
                spanHistory.remove(locKey);
                spanHistory.put(locKey, new SpanObservation(
                        spanScopeKey, normLoc, observed.stockRevision(), isolated, sampledAt, isolatedAt));
                evictSpanHistoryIfNeeded();
            }

            otherLocationIsolated = false;
            for (SpanObservation o : spanHistory.values()) {
                if (o.spanScopeKey().equals(spanScopeKey)
                        && !o.locationCode().equals(normLoc)
                        && o.isolated()) {
                    otherLocationIsolated = true;
                    break;
                }
            }
        }
        if (isolated || otherLocationIsolated) {
            return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, "STEEL", outcome, VerdictDecision.FAIL, "WMS_SPAN_ISOLATED",
                    "钢材所在跨位存在盘点、隔离或冻结状态", formatUtc(sampledAt), "GOOD", verRef, observed);
        }

        if (observed.remainingBearingKg() == null || isBlank(observed.batchId())) {
            return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, "STEEL", outcome, VerdictDecision.UNKNOWN, "WMS_INVALID_RESPONSE",
                    "钢材响应缺少 remaining_bearing_kg 或 batch_id（缺失值不按 0 处理）",
                    formatUtc(sampledAt), "UNCERTAIN", verRef, observed);
        }

        if (differentIfBound(request.expectedBayId(), observed.bayId())
                || differentIfBound(request.expectedBatchId(), observed.batchId())) {
            return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, "STEEL", outcome, VerdictDecision.FAIL, "WMS_LOCATION_OR_BATCH_MISMATCH",
                    "响应 bay_id 或 batch_id 与任务绑定不一致", formatUtc(sampledAt), "GOOD", verRef, observed);
        }

        if (request.direction() == Direction.INBOUND) {
            if (observed.remainingBearingKg().signum() == 0
                    || (request.expectedLoadKg() != null && observed.remainingBearingKg().compareTo(request.expectedLoadKg()) < 0)) {
                return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, "STEEL", outcome, VerdictDecision.FAIL, "WMS_BEARING_LIMIT",
                        "货位剩余承重不足以支撑入库预期载荷", formatUtc(sampledAt), "GOOD", verRef, observed);
            }
        } else {
            if (observed.availableForPicking() == null) {
                return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, "STEEL", outcome, VerdictDecision.UNKNOWN, "WMS_INVALID_RESPONSE",
                        "钢材出库响应缺少布尔字段 available_for_picking", formatUtc(sampledAt), "UNCERTAIN", verRef, observed);
            }
            if (!observed.availableForPicking()) {
                return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, "STEEL", outcome, VerdictDecision.FAIL, "WMS_STEEL_NOT_PICKABLE",
                        "钢材当前不可拣选（available_for_picking=false）", formatUtc(sampledAt), "GOOD", verRef, observed);
            }
        }

        JsonNode lock = body.path("lock");
        Instant lockValidUntil = parseInstant(lock.path("valid_until"));
        boolean lockTaskMatches = !lock.has("task_id") || (request.taskId() != null && request.taskId().trim().equals(lock.path("task_id").textValue()));
        boolean lockValid = lock.isObject()
                && !isBlank(observed.lockId())
                && observed.lockRevision() != null && observed.lockRevision() > 0
                && lockValidUntil != null
                && "LOCKED".equals(observed.lockStatus())
                && request.direction().name().equals(observed.lockDirection())
                && now.isBefore(lockValidUntil)
                && !differentIfBound(request.expectedLockId(), observed.lockId())
                && lockTaskMatches;
        if (!lockValid) {
            String detail = "EXPIRED".equals(observed.lockStatus()) || (lockValidUntil != null && !now.isBefore(lockValidUntil))
                    ? "钢材业务锁已过期（status=" + observed.lockStatus() + "）"
                    : "钢材业务锁缺失、方向/任务不符或状态非 LOCKED";
            return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, "STEEL", outcome, VerdictDecision.FAIL, "WMS_STEEL_LOCK_INVALID",
                    detail, formatUtc(sampledAt), "GOOD", verRef, observed);
        }

        return verdict(WmsReadOnlyClient.STEEL_ENDPOINT, now, projectId, siteId, taskId, direction,
                target, "STEEL", outcome, VerdictDecision.PASS, null, "钢材货位只读证据核验通过",
                formatUtc(sampledAt), "GOOD", verRef, observed);
    }

    public WmsEvidenceVerdict evaluateSilo(SiloQueryRequest request, HttpReadOutcome outcome) {
        Instant now = clock.instant();
        String projectId = effective(request == null ? null : request.projectId(), props.getProjectId());
        String siteId = effective(request == null ? null : request.siteId(), props.getSiteId());
        String taskId = request == null ? null : request.taskId();
        String direction = request == null || request.direction() == null ? null : request.direction().name();
        String target = request == null ? null : request.siloId();
        SiloCheckKind checkKind = resolveCheckKind(request);
        String kindLabel = checkKind == null ? "SILO" : checkKind.name();

        if (!outcome.ok()) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.UNKNOWN, outcome.errorReason(), outcome.errorDetail(),
                    null, "UNCERTAIN", null, null);
        }

        if (checkKind == null
                || (request.direction() == Direction.INBOUND && checkKind != SiloCheckKind.INBOUND)
                || (request.direction() == Direction.OUTBOUND && checkKind == SiloCheckKind.INBOUND)) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_INVALID_QUERY",
                    "筒仓方向 direction 与判定阶段 checkKind 不一致", null, "UNCERTAIN", null, null);
        }

        String invalidExpected = validateSiloExpectedQuantities(request);
        if (invalidExpected != null) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_INVALID_QUERY",
                    invalidExpected, null, "UNCERTAIN", null, null);
        }

        JsonNode body = outcome.body();
        SiloObserved observed = extractSiloObserved(body);
        String verRef = formatSiloRef(observed, checkKind);

        boolean weighing = checkKind == SiloCheckKind.LOADING || checkKind == SiloCheckKind.REWEIGH;
        Instant primarySampleAt;
        String primaryQuality;
        if (!weighing) {
            primaryQuality = observed.levelQualityCode();
            primarySampleAt = parseInstant(body.path("level_ts_event"));
            if ("STALE".equals(primaryQuality)) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_LEVEL_STALE",
                        "筒仓料位质量为 STALE", observed.levelTsEvent(), "STALE", verRef, observed);
            }
            if ("UNCERTAIN".equals(primaryQuality) || "BAD".equals(primaryQuality)) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_QUALITY_UNCERTAIN",
                        "筒仓料位质量非 GOOD（actual=" + primaryQuality + "）", observed.levelTsEvent(), primaryQuality, verRef, observed);
            }
            if (primarySampleAt == null || primarySampleAt.isAfter(now)) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_SAMPLE_TIME_INVALID",
                        "筒仓 level_ts_event 缺失、格式非法或晚于当前 UTC 时间", observed.levelTsEvent(), "UNCERTAIN", verRef, observed);
            }
            if (primarySampleAt.plusMillis(props.getLevelMaxAgeMs()).isBefore(now)) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_LEVEL_STALE",
                        "筒仓料位采样已超过 " + props.getLevelMaxAgeMs() + "ms", formatUtc(primarySampleAt), "STALE", verRef, observed);
            }
            if (!"GOOD".equals(primaryQuality)) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_QUALITY_UNCERTAIN",
                        "筒仓料位质量缺失或非 GOOD", formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
            }
        } else {
            // R4 §3：皮重先到且无实装采样时 meter_valid=false、weight_quality_code=UNCERTAIN，省略 loaded_qty_kg 与 weight_ts_event。
            primaryQuality = observed.weightQualityCode();
            if ("STALE".equals(primaryQuality)) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_WEIGHT_STALE",
                        "筒仓实时称重质量为 STALE", observed.weightTsEvent(), "STALE", verRef, observed);
            }
            if ("UNCERTAIN".equals(primaryQuality) || "BAD".equals(primaryQuality)
                    || Boolean.FALSE.equals(observed.meterValid())) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_WEIGHT_QUALITY_UNCERTAIN",
                        "实时计量仪表未就绪或称重质量非 GOOD（不按 0 处理）",
                        observed.weightTsEvent(), primaryQuality == null ? "UNCERTAIN" : primaryQuality, verRef, observed);
            }
            primarySampleAt = parseInstant(body.path("weight_ts_event"));
            if (primarySampleAt == null) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_WEIGHT_EVIDENCE_MISSING",
                        "缺少实时称重时间戳 weight_ts_event（缺失值不按 0 处理）", null, "UNCERTAIN", verRef, observed);
            }
            if (primarySampleAt.isAfter(now)) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_SAMPLE_TIME_INVALID",
                        "称重 weight_ts_event 晚于当前 UTC 时间", observed.weightTsEvent(), "UNCERTAIN", verRef, observed);
            }
            if (primarySampleAt.plusMillis(props.getWeightMaxAgeMs()).isBefore(now)) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_WEIGHT_STALE",
                        "实时称重采样已超过 " + props.getWeightMaxAgeMs() + "ms", formatUtc(primarySampleAt), "STALE", verRef, observed);
            }
            if (!"GOOD".equals(primaryQuality)) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_WEIGHT_QUALITY_UNCERTAIN",
                        "称重质量缺失或非 GOOD", formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
            }
        }

        // 公共工艺与健康状态核查
        String top = observed.topFeedState();
        String bottom = observed.bottomDischargeState();
        if (top == null || bottom == null || !FLOW_STATES.contains(top) || !FLOW_STATES.contains(bottom)) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_FLOW_UNKNOWN",
                    "筒仓进出料状态未知（仅允许 ACTIVE/IDLE）", formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
        }
        if ((checkKind == SiloCheckKind.INBOUND ? bottom : top).equals("ACTIVE")) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.FAIL, "WMS_SILO_DIRECTION_CONFLICT",
                    "筒仓反向进出料冲突（top=" + top + ", bottom=" + bottom + "）",
                    formatUtc(primarySampleAt), "GOOD", verRef, observed);
        }
        if (observed.stockFrozen() == null || observed.maintenanceActive() == null || observed.siloEnabled() == null) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_INVALID_RESPONSE",
                    "筒仓响应缺少 silo_enabled / stock_frozen / maintenance_active 布尔字段",
                    formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
        }
        if (observed.stockFrozen() || observed.maintenanceActive()) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.FAIL, "WMS_SILO_ISOLATED",
                    "筒仓处于冻结或检修状态", formatUtc(primarySampleAt), "GOOD", verRef, observed);
        }
        if (!observed.siloEnabled()) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.FAIL, "WMS_SILO_DISABLED",
                    "筒仓处于停用状态（silo_enabled=false）", formatUtc(primarySampleAt), "GOOD", verRef, observed);
        }

        if (checkKind == SiloCheckKind.INBOUND || checkKind == SiloCheckKind.OUTBOUND_BOOKING) {
            if (observed.bookInventoryKg() == null || observed.levelPct() == null
                    || observed.levelPct().compareTo(HUNDRED) > 0) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_INVALID_RESPONSE",
                        "筒仓缺少有效 book_inventory_kg 或 level_pct 超出 0–100 范围",
                        formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
            }
            if (checkKind == SiloCheckKind.INBOUND) {
                if (observed.availableCapacityKg() == null || observed.incomingExpectedKg() == null
                        || observed.incomingExpectedKg().signum() <= 0) {
                    return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                            target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_INVALID_RESPONSE",
                            "筒仓入库响应缺少 available_capacity_kg 或 incoming_expected_kg（缺失值不按 0 处理）",
                            formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
                }
                if (observed.availableCapacityKg().compareTo(observed.incomingExpectedKg()) < 0
                        || observed.levelPct().compareTo(HUNDRED) >= 0) {
                    return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                            target, kindLabel, outcome, VerdictDecision.FAIL, "WMS_SILO_CAPACITY_INSUFFICIENT",
                            "筒仓剩余容量不足或已满仓", formatUtc(primarySampleAt), "GOOD", verRef, observed);
                }
                if (request.expectedLoadKg() != null
                        && observed.incomingExpectedKg().compareTo(request.expectedLoadKg()) != 0) {
                    return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                            target, kindLabel, outcome, VerdictDecision.FAIL, "WMS_INCOMING_QUANTITY_MISMATCH",
                            "WMS 预期入仓量（" + observed.incomingExpectedKg() + "kg）与任务剩余量（" + request.expectedLoadKg() + "kg）不一致",
                            formatUtc(primarySampleAt), "GOOD", verRef, observed);
                }
            } else {
                if (observed.targetQtyKg() != null
                        && differentIfBoundDecimal(request.expectedTargetQtyKg(), observed.targetQtyKg())) {
                    return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                            target, kindLabel, outcome, VerdictDecision.FAIL, "WMS_WEIGHT_TICKET_MISMATCH",
                            "WMS 出库目标量（" + observed.targetQtyKg() + "kg）与任务预期目标量（" + request.expectedTargetQtyKg() + "kg）不一致",
                            formatUtc(primarySampleAt), "GOOD", verRef, observed);
                }
                BigDecimal targetQty = observed.targetQtyKg() != null
                        ? observed.targetQtyKg() : request.expectedTargetQtyKg();
                if (targetQty == null || targetQty.signum() <= 0) {
                    return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                            target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_TARGET_MISSING",
                            "筒仓出库缺少目标装车量 target_qty_kg", formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
                }
                if (observed.bookInventoryKg().compareTo(targetQty) < 0) {
                    return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                            target, kindLabel, outcome, VerdictDecision.FAIL, "WMS_INVENTORY_INSUFFICIENT",
                            "筒仓账面库存不足以满足出库目标量", formatUtc(primarySampleAt), "GOOD", verRef, observed);
                }
            }
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.PASS, null, "筒仓料位与库存只读证据核验通过",
                    formatUtc(primarySampleAt), "GOOD", verRef, observed);
        }

        // LOADING / REWEIGH 称重与磅单核查（严禁将缺失字段按 0 处理）
        if (observed.meterValid() == null || !observed.meterValid()) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_WEIGHT_QUALITY_UNCERTAIN",
                    "计量仪表无效（meter_valid 缺失或为 false）", formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
        }
        if (!validTicket(body, "tare", now)) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_WEIGHT_QUALITY_UNCERTAIN",
                    "皮重磅单缺失、时间非法或质量非 GOOD（缺失值不按 0 处理）",
                    formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
        }
        if (observed.loadedQtyKg() == null || observed.tareWeightKg() == null || observed.tareWeightKg().signum() <= 0
                || observed.targetQtyKg() == null || observed.targetQtyKg().signum() <= 0
                || isBlank(observed.tareTicketId())) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_WEIGHT_EVIDENCE_MISSING",
                    "缺少实装量、皮重或目标量证据（缺失值不按 0 处理）",
                    formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
        }
        if (differentIfBound(request.expectedTareTicketId(), observed.tareTicketId())
                || differentIfBoundDecimal(request.expectedTareWeightKg(), observed.tareWeightKg())
                || differentIfBoundDecimal(request.expectedTargetQtyKg(), observed.targetQtyKg())) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.FAIL, "WMS_WEIGHT_TICKET_MISMATCH",
                    "皮重票号、皮重值或目标装车量与任务绑定不符", formatUtc(primarySampleAt), "GOOD", verRef, observed);
        }
        if (differentIfBoundDecimal(request.expectedMeasuredLoadedKg(), observed.loadedQtyKg())) {
            return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                    target, kindLabel, outcome, VerdictDecision.FAIL, "WMS_LOADING_QUANTITY_MISMATCH",
                    "WMS 实装量与现场计量不一致", formatUtc(primarySampleAt), "GOOD", verRef, observed);
        }

        if (checkKind == SiloCheckKind.REWEIGH) {
            if (observed.grossWeightKg() == null || observed.grossWeightKg().signum() <= 0
                    || observed.vehicleNetKg() == null || isBlank(observed.grossTicketId())
                    || !validTicket(body, "gross", now)) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.UNKNOWN, "WMS_WEIGHT_EVIDENCE_MISSING",
                        "毛重磅单或复磅净重缺失/质量非 GOOD（缺失值不按 0 处理）",
                        formatUtc(primarySampleAt), "UNCERTAIN", verRef, observed);
            }
            BigDecimal tolerance = BigDecimal.valueOf(Math.max(0, props.getReweighToleranceKg()));
            BigDecimal computedNet = observed.grossWeightKg().subtract(observed.tareWeightKg());
            boolean netConsistent = computedNet.compareTo(observed.vehicleNetKg()) == 0;
            boolean withinLoadedTol = observed.vehicleNetKg().subtract(observed.loadedQtyKg()).abs().compareTo(tolerance) <= 0;
            boolean withinTargetTol = observed.vehicleNetKg().subtract(observed.targetQtyKg()).abs().compareTo(tolerance) <= 0;
            if (differentIfBound(request.expectedGrossTicketId(), observed.grossTicketId())
                    || differentIfBoundDecimal(request.expectedGrossWeightKg(), observed.grossWeightKg())
                    || !netConsistent || !withinLoadedTol || !withinTargetTol) {
                return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                        target, kindLabel, outcome, VerdictDecision.FAIL, "WMS_REWEIGH_MISMATCH",
                        "复磅净重与毛皮差、实装量或目标量偏差超过 ±" + tolerance + "kg 允差",
                        formatUtc(primarySampleAt), "GOOD", verRef, observed);
            }
        }

        return verdict(WmsReadOnlyClient.SILO_ENDPOINT, now, projectId, siteId, taskId, direction,
                target, kindLabel, outcome, VerdictDecision.PASS, null,
                checkKind == SiloCheckKind.REWEIGH ? "筒仓出库复磅只读证据核验通过" : "筒仓出库装车称重只读证据核验通过",
                formatUtc(primarySampleAt), "GOOD", verRef, observed);
    }

    private static WmsEvidenceVerdict verdict(
            String endpoint,
            Instant now,
            String projectId,
            String siteId,
            String taskId,
            String direction,
            String target,
            String checkKind,
            HttpReadOutcome outcome,
            VerdictDecision decision,
            String reasonCode,
            String detail,
            String sampledAtUtc,
            String qualityCode,
            String versionOrTicket,
            Object observed) {
        return new WmsEvidenceVerdict(
                endpoint,
                formatUtc(now),
                projectId,
                siteId,
                taskId,
                direction,
                target,
                checkKind,
                outcome.traceId(),
                outcome.echoedTraceId(),
                outcome.httpStatus(),
                outcome.upstreamCode(),
                decision,
                reasonCode,
                detail,
                sampledAtUtc,
                qualityCode,
                versionOrTicket,
                outcome.latencyMs(),
                false,
                false,
                false,
                observed);
    }

    private static SteelObserved extractSteelObserved(JsonNode body) {
        JsonNode lock = body.path("lock");
        return new SteelObserved(
                textOrNull(body, "span_code"),
                textOrNull(body, "location_code"),
                textOrNull(body, "bay_id"),
                textOrNull(body, "batch_id"),
                textOrNull(body, "ts_event"),
                textOrNull(body, "quality_code"),
                positiveLong(body, "stock_revision"),
                booleanOrNull(body, "inventory_in_progress"),
                booleanOrNull(body, "isolation_active"),
                booleanOrNull(body, "stock_frozen"),
                nonNegativeDecimal(body, "remaining_bearing_kg"),
                booleanOrNull(body, "available_for_picking"),
                lock.isObject() ? textOrNull(lock, "lock_id") : null,
                lock.isObject() ? positiveLong(lock, "lock_revision") : null,
                lock.isObject() ? textOrNull(lock, "task_id") : null,
                lock.isObject() ? textOrNull(lock, "direction") : null,
                lock.isObject() ? textOrNull(lock, "status") : null,
                lock.isObject() ? textOrNull(lock, "valid_until") : null);
    }

    private static SiloObserved extractSiloObserved(JsonNode body) {
        return new SiloObserved(
                textOrNull(body, "silo_id"),
                textOrNull(body, "top_feed_state"),
                textOrNull(body, "bottom_discharge_state"),
                booleanOrNull(body, "silo_enabled"),
                booleanOrNull(body, "stock_frozen"),
                booleanOrNull(body, "maintenance_active"),
                nonNegativeDecimal(body, "book_inventory_kg"),
                nonNegativeDecimal(body, "available_capacity_kg"),
                nonNegativeDecimal(body, "level_pct"),
                textOrNull(body, "level_ts_event"),
                textOrNull(body, "level_quality_code"),
                nonNegativeDecimal(body, "incoming_expected_kg"),
                textOrNull(body, "vehicle_id"),
                textOrNull(body, "vehicle_trip_id"),
                nonNegativeDecimal(body, "target_qty_kg"),
                nonNegativeDecimal(body, "loaded_qty_kg"),
                booleanOrNull(body, "meter_valid"),
                textOrNull(body, "weight_ts_event"),
                textOrNull(body, "weight_quality_code"),
                textOrNull(body, "tare_ticket_id"),
                nonNegativeDecimal(body, "tare_weight_kg"),
                textOrNull(body, "tare_ts_event"),
                textOrNull(body, "tare_quality_code"),
                textOrNull(body, "gross_ticket_id"),
                nonNegativeDecimal(body, "gross_weight_kg"),
                textOrNull(body, "gross_ts_event"),
                textOrNull(body, "gross_quality_code"),
                nonNegativeDecimal(body, "vehicle_net_kg"));
    }

    private static String formatSteelRef(SteelObserved o) {
        StringBuilder sb = new StringBuilder();
        if (o.stockRevision() != null) {
            sb.append("stock_revision=").append(o.stockRevision());
        }
        if (o.lockId() != null) {
            if (!sb.isEmpty()) sb.append(';');
            sb.append("lock=").append(o.lockId());
            if (o.lockRevision() != null) {
                sb.append('#').append(o.lockRevision());
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static String formatSiloRef(SiloObserved o, SiloCheckKind kind) {
        StringBuilder sb = new StringBuilder();
        if (o.siloId() != null) {
            sb.append("silo=").append(o.siloId());
        }
        if (kind == SiloCheckKind.INBOUND && o.incomingExpectedKg() != null) {
            sb.append(";incoming_expected_kg=").append(o.incomingExpectedKg());
        }
        if (o.tareTicketId() != null) {
            sb.append(";tare=").append(o.tareTicketId());
        }
        if (o.grossTicketId() != null) {
            sb.append(";gross=").append(o.grossTicketId());
        }
        if (o.vehicleNetKg() != null) {
            sb.append(";net_kg=").append(o.vehicleNetKg());
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static SiloCheckKind resolveCheckKind(SiloQueryRequest request) {
        if (request == null) {
            return null;
        }
        if (request.checkKind() != null) {
            return request.checkKind();
        }
        if (request.direction() == Direction.INBOUND) {
            return SiloCheckKind.INBOUND;
        }
        if (request.direction() == Direction.OUTBOUND) {
            return SiloCheckKind.OUTBOUND_BOOKING;
        }
        return null;
    }

    private static boolean validTicket(JsonNode body, String prefix, Instant now) {
        String quality = textOrNull(body, prefix + "_quality_code");
        Instant ts = parseInstant(body.path(prefix + "_ts_event"));
        return "GOOD".equals(quality) && ts != null && !ts.isAfter(now);
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode v = node.get(field);
        if (!v.isTextual()) {
            return null;
        }
        String text = v.textValue();
        return (text == null || text.isBlank() || text.length() > 128) ? null : text.trim();
    }

    private static Boolean booleanOrNull(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode v = node.get(field);
        return v.isBoolean() ? v.booleanValue() : null;
    }

    private static Long positiveLong(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode v = node.get(field);
        if (!v.isIntegralNumber() || !v.canConvertToLong()) {
            return null;
        }
        long val = v.longValue();
        return val > 0 ? val : null;
    }

    /** 缺失、null、非数值、非有限或负数均返回 null，严禁将缺失值按 0 处理。 */
    private static BigDecimal nonNegativeDecimal(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode v = node.get(field);
        if (!v.isNumber() || !Double.isFinite(v.doubleValue())) {
            return null;
        }
        BigDecimal d = v.decimalValue();
        if (d.signum() < 0) {
            return null;
        }
        BigDecimal normalized = d.stripTrailingZeros();
        return normalized.scale() < 0 ? normalized.setScale(0) : normalized;
    }

    private static Instant parseInstant(JsonNode node) {
        if (node == null || !node.isTextual() || node.textValue().length() > 40) {
            return null;
        }
        try {
            Instant instant = Instant.parse(node.textValue());
            return (instant.isBefore(Instant.EPOCH) || instant.isAfter(LATEST_VALID_INSTANT)) ? null : instant;
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static boolean differentIfBound(String expected, String observed) {
        if (expected == null || expected.isBlank()) {
            return false;
        }
        return !expected.trim().equals(observed);
    }

    private static boolean differentIfBoundDecimal(BigDecimal expected, BigDecimal observed) {
        if (expected == null) {
            return false;
        }
        return observed == null || expected.compareTo(observed) != 0;
    }

    private void evictSpanHistoryIfNeeded() {
        while (spanHistory.size() > maxSpanHistory) {
            String victimKey = null;
            for (Map.Entry<String, SpanObservation> entry : spanHistory.entrySet()) {
                if (!entry.getValue().isolated()) {
                    victimKey = entry.getKey();
                    break;
                }
            }
            if (victimKey != null) {
                spanHistory.remove(victimKey);
            } else {
                Iterator<Map.Entry<String, SpanObservation>> it = spanHistory.entrySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                } else {
                    break;
                }
            }
        }
    }

    static String validateSteelExpectedQuantities(SteelQueryRequest request) {
        if (request == null) {
            return null;
        }
        if (request.expectedLoadKg() != null && request.expectedLoadKg().signum() <= 0) {
            return "预期载荷 expected_load_kg 必须大于 0";
        }
        return null;
    }

    static String validateSiloExpectedQuantities(SiloQueryRequest request) {
        if (request == null) {
            return null;
        }
        if (request.expectedLoadKg() != null && request.expectedLoadKg().signum() <= 0) {
            return "预期入仓量 expected_load_kg 必须大于 0";
        }
        if (request.expectedTargetQtyKg() != null && request.expectedTargetQtyKg().signum() <= 0) {
            return "预期目标装车量 expected_target_qty_kg 必须大于 0";
        }
        if (request.expectedTareWeightKg() != null && request.expectedTareWeightKg().signum() <= 0) {
            return "预期皮重 expected_tare_weight_kg 必须大于 0";
        }
        if (request.expectedGrossWeightKg() != null && request.expectedGrossWeightKg().signum() <= 0) {
            return "预期毛重 expected_gross_weight_kg 必须大于 0";
        }
        if (request.expectedMeasuredLoadedKg() != null && request.expectedMeasuredLoadedKg().signum() < 0) {
            return "现场实装量 expected_measured_loaded_kg 不得小于 0";
        }
        return null;
    }

    private static String normalizeKeyPart(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }

    private static String effective(String supplied, String fallback) {
        return (supplied != null && !supplied.isBlank()) ? supplied.trim() : fallback;
    }

    private static String safe(String v) {
        return v == null ? "" : v.trim();
    }

    private static String formatUtc(Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant);
    }
}
