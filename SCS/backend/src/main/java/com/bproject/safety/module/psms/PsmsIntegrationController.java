package com.bproject.safety.module.psms;

import com.bproject.safety.module.psms.PsmsIntegrationDtos.ActiveOrdersBoardSnapshot;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.LateStatusCheckResponse;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.LateStatusSignalInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OriginalOrderReviewInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OriginalOrderReviewResponse;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OutboxItemView;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.PermitAssessmentResponse;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.PermitRequestInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevokePermitInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevokePermitResponse;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.SafetyInspectionRecordView;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.WorkOrderTimelineView;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ZoneSignalInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ZoneSignalResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * SCS ↔ S1（工艺管理系统 / PSMS）正式联调对接控制器（受 {@code app.psms-integration.enabled} 开关控制）。
 *
 * <p>包含两类接口：
 * <ul>
 *   <li><strong>SCS 安全看板/复盘/运维操作端点</strong>：同步并查看工艺在制工单、查询工序时间轴、
 *       在隔离环境撤销测试许可、查看/补投撤销发件箱、查看区域工位映射。</li>
 *   <li><strong>S1 → SCS 业务契约端点</strong>（独立校验 S1 服务凭据与项目/区域/场站范围）：
 *       清场许可申请与回查（API_SCS_EX_CLEAR_PERMIT）、工艺工位围栏启停业务信号（API_SCS_EX_ZONE_STATE）、
 *       原单复查、迟到有效消息抑制核验、安全巡检来源核对（GYE052）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/psms")
@ConditionalOnProperty(name = "app.psms-integration.enabled", havingValue = "true")
@Tag(name = "工艺管理系统对接 (S1/PSMS)", description = "在制工单看板、工序时间轴复盘、清场许可、撤销回传、工位围栏业务信号、原单复查与巡检来源核对")
public class PsmsIntegrationController {

    private final PsmsActiveOrderService activeOrders;
    private final PsmsPermitLedgerService permitLedger;
    private final PsmsZoneSignalService zoneSignals;
    private final PsmsRevocationOutboxService revocationOutbox;
    private final PsmsInspectionService inspectionService;
    private final PsmsSiteCatalog siteCatalog;
    private final PsmsScopeValidator scopeValidator;

    public PsmsIntegrationController(PsmsActiveOrderService activeOrders,
                                     PsmsPermitLedgerService permitLedger,
                                     PsmsZoneSignalService zoneSignals,
                                     PsmsRevocationOutboxService revocationOutbox,
                                     PsmsInspectionService inspectionService,
                                     PsmsSiteCatalog siteCatalog,
                                     PsmsScopeValidator scopeValidator) {
        this.activeOrders = activeOrders;
        this.permitLedger = permitLedger;
        this.zoneSignals = zoneSignals;
        this.revocationOutbox = revocationOutbox;
        this.inspectionService = inspectionService;
        this.siteCatalog = siteCatalog;
        this.scopeValidator = scopeValidator;
    }

    // ==================== 第一步：只读工艺数据接入（SCS 安全看板 & 复盘） ====================

    @GetMapping("/active-orders")
    @Operation(summary = "API_SCS_EX_ACTIVE_WO：拉取/查看工艺在制工单并关联 SCS 安全看板")
    public ActiveOrdersBoardSnapshot activeOrders(@RequestParam(defaultValue = "true") boolean refresh) {
        scopeValidator.requireCurrentTenantScope();
        return refresh ? activeOrders.syncAndSnapshot() : activeOrders.currentSnapshot();
    }

    @GetMapping("/work-orders/timeline")
    @Operation(summary = "API_SCS_EX_WO_TIMELINE：按实际工单号查询工艺工序时间轴（无 taskId 返回 400）")
    public WorkOrderTimelineView timelineByQuery(@RequestParam(required = false) String taskId) {
        scopeValidator.requireCurrentTenantScope();
        return activeOrders.queryTimeline(taskId);
    }

    @GetMapping("/work-orders/{taskId}/timeline")
    @Operation(summary = "API_SCS_EX_WO_TIMELINE：按路径工单号查询工艺工序时间轴")
    public WorkOrderTimelineView timelineByPath(@PathVariable String taskId) {
        scopeValidator.requireCurrentTenantScope();
        return activeOrders.queryTimeline(taskId);
    }

    @GetMapping("/site-mappings")
    @Operation(summary = "查看 SCS ↔ S1 区域、工位、电子围栏与设备静态映射表（CAD-ZSB-V1.1）")
    public List<PsmsSiteCatalog.AreaMapping> siteMappings() {
        scopeValidator.requireCurrentTenantScope();
        return siteCatalog.all();
    }

    // ==================== 第二步：许可、撤销、围栏业务信号、原单复查、安全巡检 ====================

    @PostMapping("/permits/requests")
    @Operation(summary = "API_SCS_EX_CLEAR_PERMIT：申请清场安全许可（按 requestId 幂等）")
    public PermitAssessmentResponse requestPermit(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @Valid @RequestBody PermitRequestInput input) {
        scopeValidator.requireCurrentTenantScope();
        scopeValidator.verifyInboundServiceToken(authorization);
        return permitLedger.requestPermit(input);
    }

    @GetMapping("/permits/{permitId}")
    @Operation(summary = "API_SCS_EX_CLEAR_PERMIT：按原许可号回查清场安全许可当前权威状态")
    public PermitAssessmentResponse lookupPermit(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable String permitId,
            @RequestParam String projectId,
            @RequestParam String regionId,
            @RequestParam String siteId) {
        scopeValidator.requireCurrentTenantScope();
        scopeValidator.verifyInboundServiceToken(authorization);
        return permitLedger.lookupPermit(permitId, projectId, regionId, siteId);
    }

    @PostMapping("/permits/{permitId}/revoke")
    @Operation(summary = "撤销安全许可并向 S1 主动回传撤销事件（原许可号幂等、保留未确认事件有界补投）")
    public RevokePermitResponse revokePermit(
            @PathVariable String permitId,
            @Valid @RequestBody RevokePermitInput input) {
        scopeValidator.requireCurrentTenantScope();
        return permitLedger.revokePermit(permitId, input);
    }

    @PostMapping("/permits/late-status-check")
    @Operation(summary = "核验迟到许可状态消息（撤销优先于同一许可的迟到有效消息）")
    public LateStatusCheckResponse verifyLateStatus(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @Valid @RequestBody LateStatusSignalInput input) {
        scopeValidator.requireCurrentTenantScope();
        scopeValidator.verifyInboundServiceToken(authorization);
        return permitLedger.verifyIncomingStatusMessage(input);
    }

    @GetMapping("/revocations/outbox")
    @Operation(summary = "查看撤销主动回传发件箱（含待确认、已确认与超时升级告警记录）")
    public List<OutboxItemView> revocationOutbox(@RequestParam(defaultValue = "false") boolean unconfirmedOnly) {
        scopeValidator.requireCurrentTenantScope();
        return unconfirmedOnly ? revocationOutbox.listUnconfirmed() : revocationOutbox.listAll();
    }

    @PostMapping("/revocations/outbox/dispatch")
    @Operation(summary = "手动触发一次未确认撤销事件的有界补投")
    public List<OutboxItemView> dispatchRevocationOutbox() {
        scopeValidator.requireCurrentTenantScope();
        return revocationOutbox.dispatchDue();
    }

    @PostMapping("/zone-signals")
    @Operation(summary = "API_SCS_EX_ZONE_STATE：接收工艺侧工位围栏启停业务信号（与场站物理传感隔离）")
    public ZoneSignalResponse receiveZoneSignal(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @Valid @RequestBody ZoneSignalInput input) {
        scopeValidator.requireCurrentTenantScope();
        scopeValidator.verifyInboundServiceToken(authorization);
        return zoneSignals.receive(input);
    }

    @GetMapping("/zone-signals")
    @Operation(summary = "查询已接收的工艺侧工位围栏业务信号台账")
    public List<ZoneSignalResponse> listZoneSignals() {
        scopeValidator.requireCurrentTenantScope();
        return zoneSignals.listAll();
    }

    @PostMapping("/permits/{permitId}/reviews")
    @Operation(summary = "原单复查：提交现场实测核实与整改复查（仅整改照片不得自动恢复，闭环后须重申新许可）")
    public OriginalOrderReviewResponse submitReview(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable String permitId,
            @Valid @RequestBody OriginalOrderReviewInput input) {
        scopeValidator.requireCurrentTenantScope();
        scopeValidator.verifyInboundServiceToken(authorization);
        return permitLedger.submitOriginalOrderReview(permitId, input);
    }

    @GetMapping("/permits/{permitId}/reviews")
    @Operation(summary = "原单复查：查询指定原许可的复查记录与不可变撤销快照")
    public List<OriginalOrderReviewResponse> listReviews(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable String permitId,
            @RequestParam String projectId,
            @RequestParam String regionId,
            @RequestParam String siteId) {
        scopeValidator.requireCurrentTenantScope();
        scopeValidator.verifyInboundServiceToken(authorization);
        return permitLedger.listReviews(permitId, projectId, regionId, siteId);
    }

    @GetMapping("/inspections/{sourceEventId}")
    @Operation(summary = "GYE052 安全巡检来源核对：按来源事件号查询 SCS 安全巡检隐患记录")
    public SafetyInspectionRecordView lookupInspection(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable String sourceEventId,
            @RequestParam String projectId,
            @RequestParam String regionId,
            @RequestParam String siteId) {
        scopeValidator.requireCurrentTenantScope();
        scopeValidator.verifyInboundServiceToken(authorization);
        return inspectionService.findBySourceEventId(sourceEventId, projectId, regionId, siteId);
    }

    @GetMapping("/inspections")
    @Operation(summary = "GYE052 安全巡检来源核对：列出 SCS 归口的安全巡检记录")
    public List<SafetyInspectionRecordView> listInspections(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam String projectId,
            @RequestParam String regionId,
            @RequestParam String siteId) {
        scopeValidator.requireCurrentTenantScope();
        scopeValidator.verifyInboundServiceToken(authorization);
        return inspectionService.list(projectId, regionId, siteId);
    }
}
