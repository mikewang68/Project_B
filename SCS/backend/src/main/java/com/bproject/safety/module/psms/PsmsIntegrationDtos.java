package com.bproject.safety.module.psms;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * SCS ↔ S1（工艺管理系统 / PSMS）对接业务契约 DTO。
 */
public final class PsmsIntegrationDtos {

    private PsmsIntegrationDtos() {
    }

    // ==================== 1. 只读在制工单 & 工序时间轴 ====================

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RawActiveOrderRow(
            String taskId,
            Integer version,
            String cargo,
            String spec,
            String stage,
            Integer step,
            String node,
            String device,
            String workPosition,
            String storage,
            Boolean blocked,
            String updatedAt) {
    }

    public record RawActiveOrdersEnvelope(
            Long revision,
            List<RawActiveOrderRow> data) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RawTimelineRow(
            String taskId,
            Integer version,
            String stage,
            String action,
            String node,
            String commandId,
            String occurredAt,
            String receivedAt,
            String location,
            String exceptionId) {
    }

    public record RawTimelineEnvelope(
            Long revision,
            List<RawTimelineRow> data) {
    }

    /** 安全看板使用的在制工单视图（含匹配校验状态、单调版本防回退与安全语义声明）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BoardWorkOrder(
            String taskId,
            int version,
            String cargo,
            String spec,
            String stage,
            Integer step,
            String node,
            String device,
            String workPosition,
            String storage,
            boolean processBlocked,
            String updatedAt,
            String matchedAreaCode,
            String matchedAreaName,
            List<String> matchedFenceIds,
            String matchStatus,
            String matchLabel,
            List<String> matchNotes,
            String activePermitId,
            String activePermitStatus,
            boolean safetyClearanceInferred) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ActiveOrdersBoardSnapshot(
            String connectionStatus,
            String connectionNote,
            Long ledgerRevision,
            String syncedAt,
            int staleVersionIgnoredCount,
            boolean safetyInferredFromEmptyOrDisconnect,
            List<BoardWorkOrder> activeOrders,
            List<String> archivedTaskIds) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WorkOrderTimelineView(
            String taskId,
            String connectionStatus,
            String connectionNote,
            Long ledgerRevision,
            String queriedAt,
            boolean archivedFromActiveList,
            List<RawTimelineRow> events) {
    }

    // ==================== 2. 许可申请、回查与撤销 ====================

    public record PermitRequestInput(
            @NotBlank @Size(max = 128) String requestId,
            @NotBlank @Size(max = 128) String taskId,
            @NotNull @Positive Integer taskVersion,
            @NotBlank @Size(max = 64) String stage,
            @NotBlank @Size(max = 64) String action,
            @NotBlank @Size(max = 64) String areaCode,
            @NotBlank @Size(max = 64) String workPosition,
            @NotBlank @Size(max = 64) String deviceId,
            @NotBlank @Size(max = 64) String projectId,
            @NotBlank @Size(max = 64) String regionId,
            @NotBlank @Size(max = 64) String siteId,
            @Size(max = 64) String requestedAt,
            @Size(max = 128) String originalPermitId) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClearanceScope(
            String areaCode,
            String areaName,
            String workPosition,
            List<String> fenceIds,
            String deviceId) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConditionCheck(
            String key,
            String target,
            String result,
            String reasonCode,
            String detail,
            String evidenceRef) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RevocationRecord(
            String eventId,
            String taskId,
            String permitId,
            int permitRevision,
            String areaCode,
            String workPosition,
            String action,
            String status,
            String statusCode,
            String occurredAt,
            String reason,
            String evidenceRef,
            String triggeredBy) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PermitAssessmentResponse(
            String requestId,
            String taskId,
            Integer taskVersion,
            String stage,
            String action,
            String projectId,
            String regionId,
            String siteId,
            String riskLevel,
            String riskLabel,
            ClearanceScope clearanceScope,
            String clearanceConclusion,
            String psmsClearanceLabel,
            String verifierRole,
            String permitStatus,
            String psmsPermitLabel,
            String permitId,
            Integer permitRevision,
            String issuedAt,
            String validUntil,
            String assessedAt,
            List<String> reasonCodes,
            List<String> reasons,
            List<String> evidenceRefs,
            List<ConditionCheck> conditions,
            RevocationRecord revocation,
            boolean idempotentReplay) {
    }

    public record RevokePermitInput(
            @Size(max = 128) String eventId,
            @NotBlank @Size(max = 256) String reason,
            @NotBlank @Size(max = 128) String evidenceRef,
            @NotBlank @Size(max = 64) String projectId,
            @NotBlank @Size(max = 64) String regionId,
            @NotBlank @Size(max = 64) String siteId,
            @Size(max = 64) String triggeredBy) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RevokePermitResponse(
            boolean duplicateRevocation,
            RevocationRecord revocation,
            OutboxItemView delivery) {
    }

    public record LateStatusSignalInput(
            @NotBlank @Size(max = 128) String permitId,
            @Positive int permitRevision,
            @NotBlank @Size(max = 32) String reportedStatus,
            @NotBlank @Size(max = 64) String projectId,
            @NotBlank @Size(max = 64) String regionId,
            @NotBlank @Size(max = 64) String siteId,
            @Size(max = 64) String occurredAt) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LateStatusCheckResponse(
            String permitId,
            int authoritativeRevision,
            String authoritativeStatus,
            String psmsPermitLabel,
            boolean accepted,
            String reasonCode,
            String detail) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OutboxItemView(
            String eventId,
            String taskId,
            String permitId,
            int permitRevision,
            String deliveryState,
            int attemptCount,
            int maxAttempts,
            String firstAttemptAt,
            String lastAttemptAt,
            String nextAttemptAt,
            String acknowledgedAt,
            String lastHttpStatus,
            String lastError,
            String alertId) {
    }

    // ==================== 3. 工艺工位围栏启停业务信号 (API_SCS_EX_ZONE_STATE) ====================

    public enum FenceOperation {
        ENABLE, DISABLE
    }

    public record ZoneSignalInput(
            @NotBlank @Size(max = 128) String eventId,
            @NotBlank @Size(max = 64) String source,
            @NotBlank @Size(max = 64) String projectId,
            @NotBlank @Size(max = 64) String regionId,
            @NotBlank @Size(max = 64) String siteId,
            @NotBlank @Size(max = 128) String taskId,
            @NotNull @Positive Integer taskVersion,
            @NotBlank @Size(max = 64) String areaCode,
            @NotBlank @Size(max = 64) String workPosition,
            @NotNull FenceOperation operation,
            @NotBlank @Size(max = 64) String effectiveAt,
            @Size(max = 64) String fenceCode) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ZoneSignalResponse(
            String eventId,
            String source,
            String taskId,
            int taskVersion,
            String areaCode,
            String canonicalAreaCode,
            String workPosition,
            String operation,
            String effectiveAt,
            String receivedAt,
            String applyStatus,
            boolean duplicate,
            boolean physicalControlLinked,
            String isolationNote) {
    }

    // ==================== 4. 原单复查 ====================

    public record OriginalOrderReviewInput(
            @NotBlank @Size(max = 128) String reviewRequestId,
            @NotBlank @Size(max = 128) String taskId,
            @NotBlank @Size(max = 64) String projectId,
            @NotBlank @Size(max = 64) String regionId,
            @NotBlank @Size(max = 64) String siteId,
            List<@NotBlank String> rectificationEvidenceRefs,
            List<@NotBlank String> fieldVerificationEvidenceRefs,
            @Size(max = 64) String fieldVerifiedBy,
            @Size(max = 64) String fieldVerificationRole,
            @Size(max = 64) String fieldVerifiedAt,
            @Size(max = 256) String authorizationBasis,
            @Positive Integer reviewValidSeconds) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ObservedOccupancyView(
            String areaCode,
            String areaName,
            String sensorZoneCode,
            boolean sensorOnline,
            Boolean personnelWorking,
            Boolean vehiclePresent,
            int fenceInsidePersonCount,
            int fenceBufferPersonCount,
            String occupancyConclusion,
            String observedAt) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OriginalOrderReviewResponse(
            String reviewId,
            String reviewRequestId,
            String taskId,
            String originalPermitId,
            String originalPermitStatus,
            RevocationRecord originalRevocation,
            ObservedOccupancyView observedOccupancy,
            List<ConditionCheck> continuousConditions,
            List<String> rectificationEvidenceRefs,
            List<String> fieldVerificationEvidenceRefs,
            String fieldVerifiedBy,
            String fieldVerificationRole,
            String fieldVerifiedAt,
            String authorizationBasis,
            String reviewStatus,
            boolean reapplyAllowed,
            String reviewValidUntil,
            String reviewedAt,
            List<String> blockingReasons,
            boolean originalRevocationImmutable,
            boolean idempotentReplay) {
    }

    // ==================== 5. 安全巡检来源核对 (GYE052) ====================

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SafetyInspectionRecordView(
            String sourceEventId,
            String sourceChannel,
            String authorityOwner,
            String areaCode,
            String areaName,
            String inspectionPoint,
            String responsibleRole,
            String inspectionConclusion,
            String conclusion,
            String hazardSummary,
            List<String> affectedLocations,
            String occurredAt,
            List<String> evidenceRefs,
            String duplicateReportGuard,
            String railwayBoundaryNote) {
    }
}
