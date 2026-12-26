package com.bproject.safety.module.wms;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * 第四阶段 WMS 正式只读接口契约 DTO（严格只读、缺省字段不按 0 处理）。
 */
public final class WmsDtos {

    private WmsDtos() {
    }

    public enum Direction {
        INBOUND,
        OUTBOUND
    }

    public enum SiloCheckKind {
        INBOUND,
        OUTBOUND_BOOKING,
        LOADING,
        REWEIGH
    }

    public enum VerdictDecision {
        PASS,
        FAIL,
        UNKNOWN
    }

    /** 钢材货位只读查询与核验参数（不附带 task_revision）。 */
    public record SteelQueryRequest(
            String projectId,
            String siteId,
            String taskId,
            Direction direction,
            String spanCode,
            String locationCode,
            String expectedBayId,
            String expectedBatchId,
            String expectedLockId,
            BigDecimal expectedLoadKg,
            Instant fieldClearanceAt,
            String traceId) {
    }

    /** 筒仓计量只读查询与核验参数（入库不传车辆参数，出库必传车号与趟次，不附带 task_revision）。 */
    public record SiloQueryRequest(
            String projectId,
            String siteId,
            String taskId,
            Direction direction,
            String siloId,
            String vehicleId,
            String vehicleTripId,
            SiloCheckKind checkKind,
            BigDecimal expectedLoadKg,
            BigDecimal expectedTargetQtyKg,
            String expectedTareTicketId,
            BigDecimal expectedTareWeightKg,
            BigDecimal expectedMeasuredLoadedKg,
            String expectedGrossTicketId,
            BigDecimal expectedGrossWeightKg,
            String traceId) {
    }

    /** 底层只读 HTTP 响应封装（不含任何认证头明文）。 */
    public record HttpReadOutcome(
            boolean ok,
            Integer httpStatus,
            String traceId,
            String echoedTraceId,
            String upstreamCode,
            String errorReason,
            String errorDetail,
            JsonNode body,
            long latencyMs) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SteelObserved(
            String spanCode,
            String locationCode,
            String bayId,
            String batchId,
            String tsEvent,
            String qualityCode,
            Long stockRevision,
            Boolean inventoryInProgress,
            Boolean isolationActive,
            Boolean stockFrozen,
            BigDecimal remainingBearingKg,
            Boolean availableForPicking,
            String lockId,
            Long lockRevision,
            String lockTaskId,
            String lockDirection,
            String lockStatus,
            String lockValidUntil) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SiloObserved(
            String siloId,
            String topFeedState,
            String bottomDischargeState,
            Boolean siloEnabled,
            Boolean stockFrozen,
            Boolean maintenanceActive,
            BigDecimal bookInventoryKg,
            BigDecimal availableCapacityKg,
            BigDecimal levelPct,
            String levelTsEvent,
            String levelQualityCode,
            BigDecimal incomingExpectedKg,
            String vehicleId,
            String vehicleTripId,
            BigDecimal targetQtyKg,
            BigDecimal loadedQtyKg,
            Boolean meterValid,
            String weightTsEvent,
            String weightQualityCode,
            String tareTicketId,
            BigDecimal tareWeightKg,
            String tareTsEvent,
            String tareQualityCode,
            String grossTicketId,
            BigDecimal grossWeightKg,
            String grossTsEvent,
            String grossQualityCode,
            BigDecimal vehicleNetKg) {
    }

    /**
     * 只读证据查询与判定对账记录。
     *
     * <p>遵循 ★1.3.1 / ★9.3.2 安全边界：{@code permitIssued}、{@code callbackSent}、
     * {@code deviceActionDispatched} 恒为 {@code false}。</p>
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WmsEvidenceVerdict(
            String endpoint,
            String evaluatedAtUtc,
            String projectId,
            String siteId,
            String taskId,
            String direction,
            String targetCode,
            String checkKind,
            String traceId,
            String echoedTraceId,
            Integer httpStatus,
            String upstreamCode,
            VerdictDecision decision,
            String reasonCode,
            String detail,
            String sampledAtUtc,
            String qualityCode,
            String versionOrTicket,
            long latencyMs,
            boolean permitIssued,
            boolean callbackSent,
            boolean deviceActionDispatched,
            Object observed) {
    }

    /** 客户端运行态观测视图（脱敏：绝不暴露密钥或令牌）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WmsClientStatusView(
            boolean enabled,
            boolean configured,
            String configurationIssue,
            String projectId,
            String regionId,
            String siteId,
            String baseUrlOrigin,
            String jwtIssuer,
            String jwtSubject,
            String jwtAudience,
            String jwtScope,
            int jwtTtlSeconds,
            int timeoutMs,
            int maxResponseBytes,
            long steelMaxAgeMs,
            long levelMaxAgeMs,
            long weightMaxAgeMs,
            int reweighToleranceKg,
            boolean readOnly,
            int recordedVerdicts) {
    }
}
