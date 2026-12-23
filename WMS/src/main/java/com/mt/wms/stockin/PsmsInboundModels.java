package com.mt.wms.stockin;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/** Version-one contract. Quantities are integral stocking units, never an implicit unit conversion. */
public final class PsmsInboundModels {
    private PsmsInboundModels() {}
    public record TaskRequest(
            @NotNull @Pattern(regexp="1\\.0") String schemaVersion,
            @NotBlank @Size(max=96) String eventId,
            @NotNull @Pattern(regexp="[A-Za-z0-9_.:-]{1,64}") String taskId,
            @NotNull @Min(1) @Max(1) Integer version,
            @NotBlank @Size(max=64) String planId,
            @NotBlank @Size(max=64) String workOrderId,
            @NotBlank @Size(max=64) String companyCode,
            @NotBlank @Size(max=64) String ownerCode,
            @NotNull OffsetDateTime expectedArrivalAt,
            @NotEmpty @Size(max=100) List<@NotNull @Valid TaskLineRequest> lines,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Valid PlanContext planContext) {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void extra(String key,Object value) {
            if(key.toLowerCase(java.util.Locale.ROOT).contains("callback"))
                throw new IllegalArgumentException("回调由服务端统一配置");
        }
        public TaskRequest(String schemaVersion,String eventId,String taskId,Integer version,String planId,String workOrderId,
                           String companyCode,String ownerCode,OffsetDateTime expectedArrivalAt,List<TaskLineRequest> lines) {
            this(schemaVersion,eventId,taskId,version,planId,workOrderId,companyCode,ownerCode,expectedArrivalAt,lines,null);
        }
    }
    public record PlanContext(@NotBlank @Size(max=100) String planBatchNo,
                              @NotBlank @Size(max=100) String trainNo,
                              @NotBlank @Size(max=50) String trackNo) {}
    public record TaskLineRequest(
            @NotBlank @Size(max=64) String lineId,
            @NotBlank @Size(max=64) String goodCode,
            @NotNull @DecimalMin("1") @DecimalMax("999999999") BigDecimal plannedQty,
            @NotBlank @Size(max=32) String unit,
            @Size(max=64) String batchCode,
            @Size(max=64) String supplierCode) {}
    public record Accepted(String taskId,int version,String status) {}
    public record ConfirmRequest(@NotBlank @Size(max=64) String warehouseCode,
                                 @NotBlank @Size(max=64) String ownerCode,
                                 @Valid ArrangementRequest arrangement) {
        public ConfirmRequest(String warehouseCode, String ownerCode) { this(warehouseCode, ownerCode, null); }
    }
    public record ArrangementRequest(@NotNull @Positive Long leaderId,
            @NotNull @Size(max=30) List<@NotNull @Positive Long> memberIds,
            @NotEmpty @Size(max=100) List<@NotNull @Valid PlannedLocation> locations,
            @Size(max=256) String note) {}
    public record PlannedLocation(@NotBlank @Size(max=64) String lineId,
                                  @NotBlank @Size(max=64) String locationCode) {}
    public record StaffOption(long id, String name, String username) {}
    public record ArrangementOptions(String warehouseCode, String ownerCode,
                                     List<String> locationCodes, List<StaffOption> staff) {}
    public record ArrangementView(String leaderName, List<String> members, String note,
                                  String arrangedBy, OffsetDateTime arrangedAt, List<PlannedLocation> locations) {}
    public record LineView(String lineId,String goodCode,String goodName,String specification,String unit,BigDecimal plannedQty,
                           BigDecimal receivedQty,BigDecimal remainingQty,String batchCode,String supplierCode) {}
    public record TaskView(String taskId,int version,String planId,String workOrderId,
                           String companyCode,String ownerCode,OffsetDateTime expectedArrivalAt,String status,
                           String warehouseCode,String wmsOrderCode,Long wmsOrderId,int lastSequence,
                           List<LineView> lines,String deliveryState,String deliveryError,PlanContext planContext,
                           @JsonInclude(JsonInclude.Include.NON_NULL) ArrangementView arrangement) {}
    public record ReceiptLine(String lineId,String goodCode,String unit,BigDecimal receivedDelta,
                              BigDecimal receivedQty,BigDecimal remainingQty) {}
    public record InboundEvent(String schemaVersion,String eventId,String taskId,int version,int sequence,
                               String eventType,OffsetDateTime occurredAt,String companyCode,String ownerCode,
                               String warehouseCode,String wmsOrderCode,@JsonInclude(JsonInclude.Include.ALWAYS) String receiptOperationCode,
                               List<ReceiptLine> lines) {}
}
