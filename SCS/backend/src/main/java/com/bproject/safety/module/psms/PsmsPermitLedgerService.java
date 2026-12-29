package com.bproject.safety.module.psms;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.FenceRepository;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ClearanceScope;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ConditionCheck;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.FenceOperation;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.LateStatusCheckResponse;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.LateStatusSignalInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ObservedOccupancyView;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OriginalOrderReviewInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OriginalOrderReviewResponse;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OutboxItemView;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.PermitAssessmentResponse;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.PermitRequestInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevocationRecord;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevokePermitInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevokePermitResponse;
import com.bproject.safety.module.zone.model.ZonePresence;
import com.bproject.safety.module.zone.model.ZoneSnapshot;
import com.bproject.safety.module.zone.service.ZonePresenceService;
import com.bproject.safety.module.zone.service.ZoneStateService;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 安全侧许可评估、回查、撤销、迟到有效消息抑制及原单复查服务。
 *
 * <p>严格遵循以下安全红线：
 * <ol>
 *   <li>严禁拿区域占用查询充当许可；无经确认的权威清场判定来源时明确返回 {@code INDETERMINATE}（不可判定），
 *       绝不自行编造放行规则。</li>
 *   <li>工艺侧映射规则：仅 {@code VALID} 且未过期可映射为“有效”，{@code UNKNOWN}/{@code INDETERMINATE}/{@code EXPIRED}
 *       一律映射为“拒绝/未通过”，绝不得映射为有效。</li>
 *   <li>撤销优先于同一许可的迟到有效消息；原撤销记录不可变，重复撤销幂等返回原记录。</li>
 *   <li>恢复必须经原单复查闭环（不能仅凭整改照片自动恢复），且闭环后须重新申请新许可（新 permitId）。</li>
 * </ol>
 */
@Service
@ConditionalOnProperty(name = "app.psms-integration.enabled", havingValue = "true")
public class PsmsPermitLedgerService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String VERIFIER_ROLE = "安全联锁系统(SCS)/现场安全核验岗";

    private static final class PermitRecord {
        final String permitId;
        final String requestId;
        final String taskId;
        final Integer taskVersion;
        final String stage;
        final String action;
        final String projectId;
        final String regionId;
        final String siteId;
        final String areaCode;
        final String canonicalAreaCode;
        final String workPosition;
        final String deviceId;
        final ClearanceScope clearanceScope;
        final Instant issuedAt;
        final Instant validUntil;
        final String assessedAt;
        final List<ConditionCheck> issuedConditions;
        final List<String> issuedEvidenceRefs;
        int permitRevision = 1;
        String status = "VALID";
        RevocationRecord revocation;
        /** 原撤销许可完成复查并签发替代新许可后记录替代许可号；原撤销状态与 revocation 保持不可变。 */
        String supersededByPermitId;

        PermitRecord(String permitId, PermitRequestInput input, String canonicalAreaCode,
                     ClearanceScope clearanceScope, Instant issuedAt, Instant validUntil,
                     String assessedAt, List<ConditionCheck> issuedConditions, List<String> issuedEvidenceRefs) {
            this.permitId = permitId;
            this.requestId = input.requestId();
            this.taskId = input.taskId().trim();
            this.taskVersion = input.taskVersion();
            this.stage = input.stage().trim();
            this.action = input.action().trim();
            this.projectId = input.projectId().trim();
            this.regionId = input.regionId().trim();
            this.siteId = input.siteId().trim();
            this.areaCode = input.areaCode().trim();
            this.canonicalAreaCode = canonicalAreaCode;
            this.workPosition = input.workPosition().trim();
            this.deviceId = input.deviceId().trim();
            this.clearanceScope = clearanceScope;
            this.issuedAt = issuedAt;
            this.validUntil = validUntil;
            this.assessedAt = assessedAt;
            this.issuedConditions = List.copyOf(issuedConditions);
            this.issuedEvidenceRefs = List.copyOf(issuedEvidenceRefs);
        }
    }

    private record StoredPermitRequest(PermitRequestInput input, PermitAssessmentResponse response) {
    }

    private record StoredReviewRequest(OriginalOrderReviewInput input, OriginalOrderReviewResponse response,
                                       Instant validUntilInstant) {
    }

    private final PsmsIntegrationProperties props;
    private final PsmsScopeValidator scopeValidator;
    private final PsmsSiteCatalog catalog;
    private final PsmsZoneSignalService zoneSignalService;
    private final PsmsRevocationOutboxService revocationOutbox;
    private final ZoneStateService zoneStateService;
    private final ZonePresenceService zonePresenceService;
    private final FenceRepository fenceRepository;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.module.platform.SysTaskEventReporter taskEventReporter;

    private static final DateTimeFormatter RUN_TAG_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    /** 启动代次标识（时间+随机4位十六进制），保证内存隔离模式重启后不复用历史许可号与复查号。 */
    private final String bootRunTag = OffsetDateTime.now(SHANGHAI).format(RUN_TAG_TIME)
            + "-" + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT);
    private final AtomicLong permitSeq = new AtomicLong(100);
    private final AtomicLong reviewSeq = new AtomicLong(100);
    private final Map<String, StoredPermitRequest> requestsById = new LinkedHashMap<>();
    private final Map<String, PermitRecord> permitsById = new LinkedHashMap<>();
    private final Map<String, StoredReviewRequest> reviewsByRequestId = new LinkedHashMap<>();
    private final Map<String, List<StoredReviewRequest>> reviewsByPermitId = new LinkedHashMap<>();

    public PsmsPermitLedgerService(PsmsIntegrationProperties props,
                                   PsmsScopeValidator scopeValidator,
                                   PsmsSiteCatalog catalog,
                                   PsmsZoneSignalService zoneSignalService,
                                   PsmsRevocationOutboxService revocationOutbox,
                                   ZoneStateService zoneStateService,
                                   ZonePresenceService zonePresenceService,
                                   FenceRepository fenceRepository,
                                   Clock clock) {
        this.props = props;
        this.scopeValidator = scopeValidator;
        this.catalog = catalog;
        this.zoneSignalService = zoneSignalService;
        this.revocationOutbox = revocationOutbox;
        this.zoneStateService = zoneStateService;
        this.zonePresenceService = zonePresenceService;
        this.fenceRepository = fenceRepository;
        this.clock = clock;
    }

    /** API_SCS_EX_CLEAR_PERMIT：申请清场安全许可（按 requestId 幂等，payload 不一致 409）。 */
    public synchronized PermitAssessmentResponse requestPermit(PermitRequestInput input) {
        scopeValidator.verifySiteScope(input.projectId(), input.regionId(), input.siteId());
        scopeValidator.verifyAreaAllowed(input.areaCode());
        com.bproject.safety.module.ops.service.AuditWriteInterceptor.bindTaskId(input.taskId());

        Instant now = clock.instant();
        refreshExpiredLocked(now);

        StoredPermitRequest existing = requestsById.get(input.requestId());
        if (existing != null) {
            if (!existing.input().equals(input)) {
                throw ApiException.conflict("许可申请 requestId 已存在且报文内容不一致: " + input.requestId());
            }
            return projectWithCurrentPermitState(existing.response(), true, now);
        }

        List<ConditionCheck> conditions = new ArrayList<>();
        List<String> reasonCodes = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        List<String> evidenceRefs = new ArrayList<>();

        Optional<PsmsSiteCatalog.AreaMapping> areaOpt = catalog.findByAreaCode(input.areaCode());
        if (areaOpt.isEmpty()) {
            conditions.add(new ConditionCheck("AREA_MAPPING", input.areaCode(), "FAIL",
                    "UNKNOWN_AREA_CODE", "区域编码未在 SCS CAD-ZSB-V1.1 映射表中登记", null));
            reasonCodes.add("UNKNOWN_AREA_CODE");
            reasons.add("未知区域编码，拒绝签发许可: " + input.areaCode());
            return storeNonIssuedAssessment(input, null, "UNKNOWN", "REJECTED",
                    "HIGH", "高风险", conditions, reasonCodes, reasons, evidenceRefs, now);
        }
        PsmsSiteCatalog.AreaMapping area = areaOpt.get();
        ClearanceScope scope = new ClearanceScope(
                area.canonicalAreaCode(), area.areaName(), input.workPosition().trim(),
                area.fenceIds(), input.deviceId().trim());

        // 1. 错工位校验
        if (!catalog.supportsWorkPosition(area, input.workPosition())) {
            conditions.add(new ConditionCheck("WORK_POSITION_MATCH", input.workPosition(), "FAIL",
                    "WORK_POSITION_MISMATCH",
                    "工位 " + input.workPosition() + " 不属于区域 " + area.canonicalAreaCode() + "（" + area.areaName() + "）",
                    null));
            reasonCodes.add("WORK_POSITION_MISMATCH");
            reasons.add("错工位：请求工位与目标作业区域不匹配，拒绝签发许可");
        } else {
            conditions.add(new ConditionCheck("WORK_POSITION_MATCH", input.workPosition(), "PASS",
                    null, "工位与区域映射核验通过", "CATALOG:" + area.canonicalAreaCode() + ":" + input.workPosition().trim()));
            evidenceRefs.add("CATALOG:" + area.canonicalAreaCode() + ":" + input.workPosition().trim());
        }

        // 2. 设备匹配校验（无法唯一匹配 -> 不可判定，绝不编造放行）
        if (!catalog.supportsDevice(area, input.deviceId())) {
            conditions.add(new ConditionCheck("DEVICE_MATCH", input.deviceId(), "UNKNOWN",
                    "DEVICE_UNMATCHED_PENDING_VERIFICATION",
                    "设备 " + input.deviceId() + " 未在区域 " + area.canonicalAreaCode() + " 映射台账中唯一匹配（待核对）",
                    null));
            reasonCodes.add("DEVICE_UNMATCHED_PENDING_VERIFICATION");
            reasons.add("设备无法唯一匹配当前作业区域，标为待核对/不可判定");
        } else {
            conditions.add(new ConditionCheck("DEVICE_MATCH", input.deviceId(), "PASS",
                    null, "设备与作业区域匹配通过", "DEVICE:" + input.deviceId().trim()));
            evidenceRefs.add("DEVICE:" + input.deviceId().trim());
        }

        // 3. 工艺侧工位围栏启停业务信号校验（绝不从步骤号推断）
        var signalOpt = zoneSignalService.latestFor(input.taskId(), area.canonicalAreaCode(), input.workPosition());
        if (signalOpt.isEmpty()) {
            conditions.add(new ConditionCheck("PSMS_ZONE_FENCE_SIGNAL", input.workPosition(), "FAIL",
                    "ZONE_FENCE_SIGNAL_MISSING", "未收到工艺侧显式工位围栏启动信号（禁止由步骤号推断）", null));
            reasonCodes.add("ZONE_FENCE_SIGNAL_MISSING");
            reasons.add("缺少工艺侧工位围栏启动信号，拒绝签发许可");
        } else if (signalOpt.get().operation() != FenceOperation.ENABLE) {
            conditions.add(new ConditionCheck("PSMS_ZONE_FENCE_SIGNAL", input.workPosition(), "FAIL",
                    "ZONE_FENCE_SIGNAL_DISABLED", "工艺侧工位围栏信号当前为关闭态（DISABLE）", signalOpt.get().eventId()));
            reasonCodes.add("ZONE_FENCE_SIGNAL_DISABLED");
            reasons.add("工位围栏业务信号未处于启用态");
            evidenceRefs.add("SIGNAL:" + signalOpt.get().eventId());
        } else {
            conditions.add(new ConditionCheck("PSMS_ZONE_FENCE_SIGNAL", input.workPosition(), "PASS",
                    null, "已接收工艺侧工位围栏 ENABLE 业务信号", signalOpt.get().eventId()));
            evidenceRefs.add("SIGNAL:" + signalOpt.get().eventId());
        }

        // 4. 电子围栏生效校验（绑定 PSMS 目标租户作用域，防止 svc-psms 跨租户读取围栏）
        List<DemoFence> areaFences = findAreaFences(area, input.projectId(), input.regionId());
        boolean anyEffectiveFence = areaFences.stream().anyMatch(f -> FenceStatuses.EFFECTIVE.equals(f.statusCode));
        if (!anyEffectiveFence) {
            conditions.add(new ConditionCheck("SCS_FENCE_EFFECTIVE", area.canonicalAreaCode(), "UNKNOWN",
                    "FENCE_NOT_EFFECTIVE", "区域关联电子围栏尚未处于已生效态（无经确认的围栏防护来源）", null));
            reasonCodes.add("FENCE_NOT_EFFECTIVE");
            reasons.add("区域关联电子围栏未生效，无法判定清场安全");
        } else {
            List<String> effIds = areaFences.stream()
                    .filter(f -> FenceStatuses.EFFECTIVE.equals(f.statusCode))
                    .map(f -> f.id)
                    .toList();
            conditions.add(new ConditionCheck("SCS_FENCE_EFFECTIVE", area.canonicalAreaCode(), "PASS",
                    null, "关联电子围栏已生效: " + String.join(",", effIds), "FENCES:" + String.join(",", effIds)));
            evidenceRefs.add("FENCES:" + String.join(",", effIds));
        }

        // 5. 场站实测清场与权威传感来源校验（区域无人但无权威传感/离线/陈旧 -> 不可判定，绝不放行！）
        ObservedOccupancyView occupancy = observeOccupancy(area, now, input.projectId(), input.regionId());
        String clearanceConclusion;
        if ("OCCUPIED".equals(occupancy.occupancyConclusion())) {
            clearanceConclusion = "OCCUPIED";
            String occupiedDetail = describeOccupiedDetail("区域实测存在占用", occupancy);
            conditions.add(new ConditionCheck("AUTHORITATIVE_CLEARANCE", area.canonicalAreaCode(), "FAIL",
                    "ZONE_OCCUPIED",
                    occupiedDetail,
                    "OCCUPANCY:" + occupancy.observedAt()));
            reasonCodes.add("ZONE_OCCUPIED");
            reasons.add("清场未通过：" + occupiedDetail);
            evidenceRefs.add("OCCUPANCY:" + occupancy.observedAt());
        } else if ("CLEAR".equals(occupancy.occupancyConclusion())) {
            clearanceConclusion = "CLEAR";
            conditions.add(new ConditionCheck("AUTHORITATIVE_CLEARANCE", area.canonicalAreaCode(), "PASS",
                    null,
                    "权威传感在线且新鲜、围栏实时在场人数为 0，确认区域清场",
                    "SENSOR:" + occupancy.sensorZoneCode() + "@" + occupancy.observedAt()));
            evidenceRefs.add("SENSOR:" + occupancy.sensorZoneCode() + "@" + occupancy.observedAt());
        } else {
            clearanceConclusion = "UNKNOWN";
            conditions.add(new ConditionCheck("AUTHORITATIVE_CLEARANCE", area.canonicalAreaCode(), "UNKNOWN",
                    "AUTHORITATIVE_CLEARANCE_SOURCE_UNAVAILABLE",
                    "区域缺少经确认且在线新鲜的实测清场传感来源（禁止仅凭人员数为 0 或占位态推断清场有效）",
                    null));
            reasonCodes.add("AUTHORITATIVE_CLEARANCE_SOURCE_UNAVAILABLE");
            reasons.add("缺少经确认的许可判定来源，返回不可判定（不得映射为有效）");
        }

        // 6. 前序撤销许可与显式 originalPermitId 复查闭环校验（撤销后必须复查闭环才可新申许可，不能仅凭照片或直接重申恢复；
        //    已签发替代许可的历史撤销单视为已闭环，不再因复查有效期届满而阻塞后续正常续签，且禁止二次重放）
        Optional<PermitRecord> lastRevoked = findLatestUnresolvedRevokedForTaskSlot(
                input.taskId().trim(), area.canonicalAreaCode(), input.workPosition().trim());
        PermitRecord requiredRevoked = lastRevoked.orElse(null);
        if (!isBlank(input.originalPermitId())) {
            String origId = input.originalPermitId().trim();
            PermitRecord referenced = permitsById.get(origId);
            if (referenced == null
                    || !"REVOKED".equals(referenced.status)
                    || referenced.supersededByPermitId != null
                    || !referenced.taskId.equals(input.taskId().trim())
                    || !referenced.canonicalAreaCode.equalsIgnoreCase(area.canonicalAreaCode())
                    || !referenced.workPosition.equalsIgnoreCase(input.workPosition().trim())
                    || (lastRevoked.isPresent() && !lastRevoked.get().permitId.equals(referenced.permitId))) {
                String mismatchMsg = (referenced != null && referenced.supersededByPermitId != null)
                        ? "重申携带的 originalPermitId=" + origId + " 已由替代许可 "
                                + referenced.supersededByPermitId + " 完成闭环替代，禁止重复引用"
                        : "重申携带的 originalPermitId=" + origId + " 与当前工单/工位最新待闭环已撤销许可不匹配";
                conditions.add(new ConditionCheck("ORIGINAL_PERMIT_MATCH", origId, "FAIL",
                        "ORIGINAL_PERMIT_MISMATCH",
                        mismatchMsg,
                        origId));
                reasonCodes.add("ORIGINAL_PERMIT_MISMATCH");
                reasons.add("重申携带的原撤销许可号不匹配或已闭环替代，拒绝签发新许可");
                requiredRevoked = null;
            } else {
                requiredRevoked = referenced;
            }
        }
        if (requiredRevoked != null) {
            PermitRecord revokedPermit = requiredRevoked;
            Optional<StoredReviewRequest> closedReview = findValidClosedReview(revokedPermit.permitId, now);
            if (closedReview.isEmpty()) {
                conditions.add(new ConditionCheck("RECOVERY_REVIEW_CLOSURE", revokedPermit.permitId, "FAIL",
                        "RECOVERY_REVIEW_REQUIRED",
                        "原许可 " + revokedPermit.permitId + " 已撤销且尚未完成有效期内原单复查闭环（含现场实测核实与有效授权），禁止直接恢复或重新放行",
                        revokedPermit.revocation == null ? null : revokedPermit.revocation.eventId()));
                reasonCodes.add("RECOVERY_REVIEW_REQUIRED");
                reasons.add("存在未闭环或复查已过期的撤销许可 " + revokedPermit.permitId + "，须先完成原单复查再申请新许可");
            } else {
                String reviewId = closedReview.get().response().reviewId();
                conditions.add(new ConditionCheck("RECOVERY_REVIEW_CLOSURE", revokedPermit.permitId, "PASS",
                        null, "原撤销许可已完成原单复查闭环，允许签发新许可（原撤销记录不变）", reviewId));
                evidenceRefs.add("REVIEW:" + reviewId);
            }
        }

        // 7. 同工位已有有效许可冲突检查
        Optional<PermitRecord> activeConflict = findActivePermitForSlot(area.canonicalAreaCode(), input.workPosition().trim(), now);
        if (activeConflict.isPresent()) {
            conditions.add(new ConditionCheck("ACTIVE_PERMIT_EXCLUSIVITY", input.workPosition(), "FAIL",
                    "ACTIVE_PERMIT_CONFLICT",
                    "该工位已存在生效许可 " + activeConflict.get().permitId + "（工单 " + activeConflict.get().taskId + "）",
                    activeConflict.get().permitId));
            reasonCodes.add("ACTIVE_PERMIT_CONFLICT");
            reasons.add("同工位已存在生效许可，禁止重复签发");
        }

        boolean anyFail = conditions.stream().anyMatch(c -> "FAIL".equals(c.result()));
        boolean anyUnknown = conditions.stream().anyMatch(c -> "UNKNOWN".equals(c.result()));

        if (anyFail) {
            return storeNonIssuedAssessment(input, scope, clearanceConclusion, "REJECTED",
                    "HIGH", "高风险", conditions, reasonCodes, reasons, evidenceRefs, now);
        }
        if (anyUnknown) {
            return storeNonIssuedAssessment(input, scope, clearanceConclusion, "INDETERMINATE",
                    "MEDIUM", "待核定", conditions, reasonCodes, reasons, evidenceRefs, now);
        }

        // 全部条件经权威来源核验 PASS -> 签发新许可（含启动代次防跨重启编号复用）
        String permitId = "P-" + bootRunTag + "-" + permitSeq.incrementAndGet();
        Instant validUntil = now.plusSeconds(Math.max(10, props.getPermitTtlSeconds()));
        String assessedAt = iso(now);
        PermitRecord permit = new PermitRecord(
                permitId, input, area.canonicalAreaCode(), scope,
                now, validUntil, assessedAt, conditions, evidenceRefs);
        permitsById.put(permitId, permit);
        if (requiredRevoked != null) {
            // 原撤销记录保持不可变，仅标记已完成替代闭环，避免复查有效期届满后误阻断后续正常续签
            requiredRevoked.supersededByPermitId = permitId;
        }

        PermitAssessmentResponse response = new PermitAssessmentResponse(
                input.requestId(),
                permit.taskId,
                permit.taskVersion,
                permit.stage,
                permit.action,
                permit.projectId,
                permit.regionId,
                permit.siteId,
                "LOW",
                "受控低风险",
                scope,
                "CLEAR",
                "通过",
                VERIFIER_ROLE,
                "VALID",
                "有效",
                permit.permitId,
                permit.permitRevision,
                iso(permit.issuedAt),
                iso(permit.validUntil),
                assessedAt,
                List.of(),
                List.of("经权威传感与联锁条件核验通过，签发限时清场许可"),
                List.copyOf(evidenceRefs),
                List.copyOf(conditions),
                null,
                false);
        requestsById.put(input.requestId(), new StoredPermitRequest(input, response));
        reportPermitTaskEvent(
                com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_BIZ_STEP,
                "PERMIT_ISSUE",
                permit.taskId,
                permit.projectId,
                permit.regionId,
                permit.permitId,
                permit.deviceId,
                permit.canonicalAreaCode,
                "SUCCESS",
                "签发限时清场作业许可 " + permit.permitId + "（工位 " + permit.workPosition + "）",
                null,
                Map.of("permitId", permit.permitId, "permitRevision", permit.permitRevision,
                        "permitStatus", "VALID", "workPosition", permit.workPosition, "action", permit.action));
        return response;
    }

    /** API_SCS_EX_CLEAR_PERMIT：按原许可号回查许可当前权威态（动态检查过期，撤销优先）。 */
    public synchronized PermitAssessmentResponse lookupPermit(String permitId,
                                                              String projectId,
                                                              String regionId,
                                                              String siteId) {
        scopeValidator.verifySiteScope(projectId, regionId, siteId);
        PermitRecord permit = requirePermit(permitId);
        scopeValidator.verifyAreaAllowed(permit.canonicalAreaCode);
        Instant now = clock.instant();
        refreshExpiredLocked(now);
        return buildPermitView(permit, false, now);
    }

    /** 隔离环境撤销指定许可：持久化不可变撤销记录，并向 S1 主动回传撤销事件（重复撤销幂等）。 */
    public RevokePermitResponse revokePermit(String permitId, RevokePermitInput input) {
        scopeValidator.verifySiteScope(input.projectId(), input.regionId(), input.siteId());
        if (input.eventId() != null && !input.eventId().isBlank()
                && !PsmsEndpointGuard.isSafeAsciiIdentifier(input.eventId())) {
            throw ApiException.badRequest("撤销事件号 eventId 仅允许可见 ASCII 安全字符（禁止空白、控制字符或非 ASCII 字符）");
        }
        RevocationRecord revocation;
        boolean duplicate;
        String deviceId;
        synchronized (this) {
            PermitRecord permit = requirePermit(permitId);
            scopeValidator.verifyAreaAllowed(permit.canonicalAreaCode);
            com.bproject.safety.module.ops.service.AuditWriteInterceptor.bindTaskId(permit.taskId);
            deviceId = permit.deviceId;
            if ("REVOKED".equals(permit.status) && permit.revocation != null) {
                duplicate = true;
                revocation = permit.revocation;
            } else {
                duplicate = false;
                Instant now = clock.instant();
                permit.status = "REVOKED";
                permit.permitRevision = permit.permitRevision + 1;
                String eventId = (input.eventId() == null || input.eventId().isBlank())
                        ? "REV-" + permit.permitId
                        : input.eventId().trim();
                String operator = (input.triggeredBy() == null || input.triggeredBy().isBlank())
                        ? VERIFIER_ROLE
                        : input.triggeredBy().trim();
                revocation = new RevocationRecord(
                        eventId,
                        permit.taskId,
                        permit.permitId,
                        permit.permitRevision,
                        permit.areaCode,
                        permit.workPosition,
                        permit.action,
                        "撤销",
                        "REVOKED",
                        iso(now),
                        input.reason().trim(),
                        input.evidenceRef().trim(),
                        operator);
                permit.revocation = revocation;
            }
        }
        OutboxItemView delivery = revocationOutbox.enqueueAndAttempt(revocation);
        if (!duplicate && revocation != null) {
            reportPermitTaskEvent(
                    com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_EXCEPTION,
                    "PERMIT_REVOKE",
                    revocation.taskId(),
                    input.projectId().trim(),
                    input.regionId().trim(),
                    revocation.permitId(),
                    deviceId,
                    revocation.areaCode(),
                    "SUCCESS",
                    "撤销作业许可 " + revocation.permitId() + "：" + revocation.reason(),
                    revocation.triggeredBy(),
                    Map.of("permitId", revocation.permitId(), "permitRevision", revocation.permitRevision(),
                            "revocationEventId", revocation.eventId(), "reason", revocation.reason(),
                            "workPosition", revocation.workPosition()));
        }
        return new RevokePermitResponse(duplicate, revocation, delivery);
    }

    /**
     * 迟到有效消息抑制校验：撤销优先于同一许可的迟到有效消息。
     * 一旦许可已撤销（或已过期），任何声称该许可仍为 VALID 的迟到消息一律拒绝并维持权威态。
     */
    public synchronized LateStatusCheckResponse verifyIncomingStatusMessage(LateStatusSignalInput input) {
        scopeValidator.verifySiteScope(input.projectId(), input.regionId(), input.siteId());
        PermitRecord permit = requirePermit(input.permitId());
        Instant now = clock.instant();
        refreshExpiredLocked(now);

        String reported = input.reportedStatus().trim().toUpperCase(Locale.ROOT);
        if ("REVOKED".equals(permit.status)) {
            return new LateStatusCheckResponse(
                    permit.permitId,
                    permit.permitRevision,
                    permit.status,
                    mapPsmsPermitLabel(permit.status, permit.validUntil, now),
                    false,
                    "LATE_VALID_IGNORED_REVOCATION_WINS",
                    "原许可已撤销（revision=" + permit.permitRevision + "），撤销优先于迟到的 " + reported
                            + " 消息（revision=" + input.permitRevision() + "），禁止恢复有效");
        }
        if ("EXPIRED".equals(permit.status)) {
            return new LateStatusCheckResponse(
                    permit.permitId,
                    permit.permitRevision,
                    permit.status,
                    mapPsmsPermitLabel(permit.status, permit.validUntil, now),
                    false,
                    "LATE_VALID_IGNORED_PERMIT_EXPIRED",
                    "原许可已过期，不得通过迟到消息恢复有效");
        }
        if (input.permitRevision() < permit.permitRevision) {
            return new LateStatusCheckResponse(
                    permit.permitId,
                    permit.permitRevision,
                    permit.status,
                    mapPsmsPermitLabel(permit.status, permit.validUntil, now),
                    false,
                    "STALE_PERMIT_REVISION_IGNORED",
                    "迟到的旧版次消息已忽略");
        }
        return new LateStatusCheckResponse(
                permit.permitId,
                permit.permitRevision,
                permit.status,
                mapPsmsPermitLabel(permit.status, permit.validUntil, now),
                true,
                null,
                "许可状态与当前权威版次一致");
    }

    /** 原单复查：核对原许可、实测占用、持续工况、整改与现场核实证据、有效期及授权依据。 */
    public synchronized OriginalOrderReviewResponse submitOriginalOrderReview(String permitId,
                                                                              OriginalOrderReviewInput input) {
        scopeValidator.verifySiteScope(input.projectId(), input.regionId(), input.siteId());
        PermitRecord permit = requirePermit(permitId);
        scopeValidator.verifyAreaAllowed(permit.canonicalAreaCode);
        com.bproject.safety.module.ops.service.AuditWriteInterceptor.bindTaskId(permit.taskId);
        if (!permit.taskId.equals(input.taskId().trim())) {
            throw ApiException.conflict("复查工单号与原许可归属工单不一致: expected=" + permit.taskId);
        }

        StoredReviewRequest existing = reviewsByRequestId.get(input.reviewRequestId());
        if (existing != null) {
            if (!existing.input().equals(input)) {
                throw ApiException.conflict("复查请求号 reviewRequestId 已存在且内容不一致: " + input.reviewRequestId());
            }
            OriginalOrderReviewResponse prev = existing.response();
            return new OriginalOrderReviewResponse(
                    prev.reviewId(), prev.reviewRequestId(), prev.taskId(), prev.originalPermitId(),
                    permit.status, permit.revocation, prev.observedOccupancy(), prev.continuousConditions(),
                    prev.rectificationEvidenceRefs(), prev.fieldVerificationEvidenceRefs(),
                    prev.fieldVerifiedBy(), prev.fieldVerificationRole(), prev.fieldVerifiedAt(),
                    prev.authorizationBasis(), prev.reviewStatus(), prev.reapplyAllowed(),
                    prev.reviewValidUntil(), prev.reviewedAt(), prev.blockingReasons(), true, true);
        }

        Instant now = clock.instant();
        refreshExpiredLocked(now);
        PsmsSiteCatalog.AreaMapping area = catalog.findByAreaCode(permit.canonicalAreaCode).orElseThrow();
        ObservedOccupancyView occupancy = observeOccupancy(area, now, input.projectId(), input.regionId());

        List<ConditionCheck> continuous = new ArrayList<>();
        List<String> blocking = new ArrayList<>();

        // 0. 仅允许针对已撤销许可执行原单复查闭环
        if (!"REVOKED".equals(permit.status) || permit.revocation == null) {
            blocking.add("ORIGINAL_PERMIT_NOT_REVOKED");
        }

        // 1. 持续工况：围栏信号与实测占用
        var sigOpt = zoneSignalService.latestFor(permit.taskId, permit.canonicalAreaCode, permit.workPosition);
        if (sigOpt.isPresent() && sigOpt.get().operation() == FenceOperation.ENABLE) {
            continuous.add(new ConditionCheck("PSMS_ZONE_FENCE_SIGNAL", permit.workPosition, "PASS",
                    null, "工艺工位围栏业务信号处于 ENABLE 态", sigOpt.get().eventId()));
        } else {
            continuous.add(new ConditionCheck("PSMS_ZONE_FENCE_SIGNAL", permit.workPosition, "FAIL",
                    "ZONE_FENCE_SIGNAL_NOT_ENABLED", "复查时工艺工位围栏信号未处于 ENABLE 态", null));
            blocking.add("ZONE_FENCE_SIGNAL_NOT_ENABLED");
        }

        Instant revokedAtInstant = permit.revocation == null ? null
                : PsmsZoneSignalService.parseTimestamp(permit.revocation.occurredAt(), "revokedAt");
        if ("CLEAR".equals(occupancy.occupancyConclusion())) {
            Instant observedAtInstant = occupancy.observedAt() == null ? null
                    : PsmsZoneSignalService.parseTimestamp(occupancy.observedAt(), "observedAt");
            if (revokedAtInstant != null && (observedAtInstant == null || observedAtInstant.isBefore(revokedAtInstant))) {
                continuous.add(new ConditionCheck("OBSERVED_OCCUPANCY", permit.canonicalAreaCode, "FAIL",
                        "POST_REVOCATION_SENSOR_OBSERVATION_REQUIRED",
                        "复查引用的传感观测早于撤销时刻，须在撤销后重新实测清场", null));
                blocking.add("POST_REVOCATION_SENSOR_OBSERVATION_REQUIRED");
            } else {
                continuous.add(new ConditionCheck("OBSERVED_OCCUPANCY", permit.canonicalAreaCode, "PASS",
                        null, "现场实测无占用且权威传感在线新鲜", "SENSOR:" + occupancy.sensorZoneCode()));
            }
        } else if ("OCCUPIED".equals(occupancy.occupancyConclusion())) {
            continuous.add(new ConditionCheck("OBSERVED_OCCUPANCY", permit.canonicalAreaCode, "FAIL",
                    "OCCUPANCY_STILL_PRESENT", describeOccupiedDetail("复查实测区域仍存在占用", occupancy), null));
            blocking.add("OCCUPANCY_STILL_PRESENT");
        } else {
            continuous.add(new ConditionCheck("OBSERVED_OCCUPANCY", permit.canonicalAreaCode, "UNKNOWN",
                    "AUTHORITATIVE_CLEARANCE_SOURCE_UNAVAILABLE", "复查实测传感离线或未知，不能判定已清场", null));
            blocking.add("AUTHORITATIVE_CLEARANCE_SOURCE_UNAVAILABLE");
        }

        // 2. 整改与现场核实证据（红线：不能仅凭整改照片自动恢复！）
        List<String> rectRefs = input.rectificationEvidenceRefs() == null ? List.of() : List.copyOf(input.rectificationEvidenceRefs());
        List<String> fieldRefs = input.fieldVerificationEvidenceRefs() == null ? List.of() : List.copyOf(input.fieldVerificationEvidenceRefs());
        if (rectRefs.isEmpty()) {
            blocking.add("RECTIFICATION_EVIDENCE_MISSING");
        }
        if (fieldRefs.isEmpty() || isBlank(input.fieldVerifiedBy()) || isBlank(input.fieldVerificationRole())) {
            blocking.add("FIELD_VERIFICATION_REQUIRED_PHOTO_ONLY_PROHIBITED");
        }
        if (isBlank(input.authorizationBasis())) {
            blocking.add("AUTHORIZATION_BASIS_MISSING");
        }
        if (!isBlank(input.fieldVerifiedAt())) {
            Instant verifiedAtInstant = PsmsZoneSignalService.parseTimestamp(input.fieldVerifiedAt(), "fieldVerifiedAt");
            if (revokedAtInstant != null && !verifiedAtInstant.isAfter(revokedAtInstant)) {
                blocking.add("POST_REVOCATION_FIELD_VERIFICATION_REQUIRED");
            }
            long futureSkewSeconds = Math.max(0L, props.getFieldVerifiedFutureSkewSeconds());
            if (verifiedAtInstant.isAfter(now.plusSeconds(futureSkewSeconds))) {
                blocking.add("FIELD_VERIFIED_AT_IN_FUTURE");
            }
        } else {
            blocking.add("FIELD_VERIFIED_AT_MISSING");
        }

        boolean closed = blocking.isEmpty();
        String reviewStatus;
        if (closed) {
            reviewStatus = "CLOSED_READY_FOR_REAPPLY";
        } else if (blocking.contains("OCCUPANCY_STILL_PRESENT")) {
            reviewStatus = "REJECTED_OCCUPANCY_PRESENT";
        } else {
            reviewStatus = "OPEN_PENDING_FIELD_VERIFICATION";
        }
        int validSec = input.reviewValidSeconds() == null ? 300 : input.reviewValidSeconds();
        Instant reviewValidUntil = closed ? now.plusSeconds(validSec) : null;
        String reviewId = "REVW-" + bootRunTag + "-" + reviewSeq.incrementAndGet();

        OriginalOrderReviewResponse response = new OriginalOrderReviewResponse(
                reviewId,
                input.reviewRequestId(),
                permit.taskId,
                permit.permitId,
                permit.status,
                permit.revocation,
                occupancy,
                List.copyOf(continuous),
                rectRefs,
                fieldRefs,
                input.fieldVerifiedBy(),
                input.fieldVerificationRole(),
                input.fieldVerifiedAt(),
                input.authorizationBasis(),
                reviewStatus,
                closed,
                reviewValidUntil == null ? null : iso(reviewValidUntil),
                iso(now),
                List.copyOf(blocking),
                true,
                false);
        StoredReviewRequest stored = new StoredReviewRequest(input, response, reviewValidUntil);
        reviewsByRequestId.put(input.reviewRequestId(), stored);
        reviewsByPermitId.computeIfAbsent(permit.permitId, k -> new ArrayList<>()).add(stored);
        reportPermitTaskEvent(
                closed ? com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_BIZ_STEP
                        : com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_EXCEPTION,
                closed ? "PERMIT_RECOVERY_CONFIRMED" : "PERMIT_RECOVERY_PENDING",
                permit.taskId,
                permit.projectId,
                permit.regionId,
                permit.permitId,
                permit.deviceId,
                permit.canonicalAreaCode,
                closed ? "SUCCESS" : "BLOCKED",
                closed ? "撤销许可原单复查闭环通过，允许重新申请新许可（原撤销记录不变）"
                        : "撤销许可原单复查未通过，阻断恢复：" + String.join(",", blocking),
                input.fieldVerifiedBy(),
                Map.of("reviewId", reviewId, "permitId", permit.permitId, "reviewStatus", reviewStatus,
                        "reapplyAllowed", closed, "blockingReasons", List.copyOf(blocking)));
        return response;
    }

    /** 查询指定原许可的历史复查记录（附带原许可不可变撤销记录）。 */
    public synchronized List<OriginalOrderReviewResponse> listReviews(String permitId,
                                                                      String projectId,
                                                                      String regionId,
                                                                      String siteId) {
        scopeValidator.verifySiteScope(projectId, regionId, siteId);
        PermitRecord permit = requirePermit(permitId);
        scopeValidator.verifyAreaAllowed(permit.canonicalAreaCode);
        return reviewsByPermitId.getOrDefault(permit.permitId, List.of()).stream()
                .map(StoredReviewRequest::response)
                .toList();
    }

    public synchronized Optional<PermitAssessmentResponse> findLatestPermitForTask(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        refreshExpiredLocked(now);
        PermitRecord latest = null;
        for (PermitRecord p : permitsById.values()) {
            if (taskId.trim().equals(p.taskId)) {
                latest = p;
            }
        }
        return latest == null ? Optional.empty() : Optional.of(buildPermitView(latest, false, now));
    }

    synchronized void resetForTest() {
        requestsById.clear();
        permitsById.clear();
        reviewsByRequestId.clear();
        reviewsByPermitId.clear();
    }

    private PermitAssessmentResponse storeNonIssuedAssessment(PermitRequestInput input,
                                                              ClearanceScope scope,
                                                              String clearanceConclusion,
                                                              String permitStatus,
                                                              String riskLevel,
                                                              String riskLabel,
                                                              List<ConditionCheck> conditions,
                                                              List<String> reasonCodes,
                                                              List<String> reasons,
                                                              List<String> evidenceRefs,
                                                              Instant now) {
        String psmsClearance = "未通过";
        String psmsPermit = mapPsmsPermitLabel(permitStatus, null, now);
        PermitAssessmentResponse response = new PermitAssessmentResponse(
                input.requestId(),
                input.taskId().trim(),
                input.taskVersion(),
                input.stage().trim(),
                input.action().trim(),
                input.projectId().trim(),
                input.regionId().trim(),
                input.siteId().trim(),
                riskLevel,
                riskLabel,
                scope,
                clearanceConclusion,
                psmsClearance,
                VERIFIER_ROLE,
                permitStatus,
                psmsPermit,
                null,
                null,
                null,
                null,
                iso(now),
                List.copyOf(reasonCodes),
                List.copyOf(reasons),
                List.copyOf(evidenceRefs),
                List.copyOf(conditions),
                null,
                false);
        requestsById.put(input.requestId(), new StoredPermitRequest(input, response));
        String actionCode = "INDETERMINATE".equals(permitStatus) ? "PERMIT_HOLD" : "PERMIT_REJECT";
        reportPermitTaskEvent(
                com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_EXCEPTION,
                actionCode,
                input.taskId().trim(),
                input.projectId().trim(),
                input.regionId().trim(),
                input.requestId(),
                input.deviceId().trim(),
                scope != null ? scope.areaCode() : input.areaCode().trim(),
                permitStatus,
                "作业许可评估未通过（" + permitStatus + "）：" + String.join("；", reasons),
                null,
                Map.of("permitStatus", permitStatus, "reasonCodes", List.copyOf(reasonCodes),
                        "workPosition", input.workPosition().trim(), "action", input.action().trim()));
        return response;
    }

    private PermitAssessmentResponse projectWithCurrentPermitState(PermitAssessmentResponse original,
                                                                   boolean idempotentReplay,
                                                                   Instant now) {
        if (original.permitId() != null && permitsById.containsKey(original.permitId())) {
            return buildPermitView(permitsById.get(original.permitId()), idempotentReplay, now);
        }
        return new PermitAssessmentResponse(
                original.requestId(), original.taskId(), original.taskVersion(), original.stage(), original.action(),
                original.projectId(), original.regionId(), original.siteId(), original.riskLevel(), original.riskLabel(),
                original.clearanceScope(), original.clearanceConclusion(), original.psmsClearanceLabel(),
                original.verifierRole(), original.permitStatus(), original.psmsPermitLabel(),
                original.permitId(), original.permitRevision(), original.issuedAt(), original.validUntil(),
                original.assessedAt(), original.reasonCodes(), original.reasons(), original.evidenceRefs(),
                original.conditions(), original.revocation(), idempotentReplay);
    }

    private PermitAssessmentResponse buildPermitView(PermitRecord permit, boolean idempotentReplay, Instant now) {
        boolean validNow = "VALID".equals(permit.status) && now.isBefore(permit.validUntil);
        String effectiveStatus = "VALID".equals(permit.status) && !now.isBefore(permit.validUntil)
                ? "EXPIRED" : permit.status;
        String psmsPermitLabel = mapPsmsPermitLabel(effectiveStatus, permit.validUntil, now);
        String clearanceConclusion = validNow ? "CLEAR" : "UNKNOWN";
        String psmsClearanceLabel = validNow ? "通过" : "未通过";
        String riskLevel = validNow ? "LOW" : "REVOKED".equals(effectiveStatus) ? "CRITICAL" : "HIGH";
        String riskLabel = validNow ? "受控低风险" : "REVOKED".equals(effectiveStatus) ? "已撤销高危" : "已失效";
        List<String> reasonCodes = switch (effectiveStatus) {
            case "VALID" -> List.of();
            case "REVOKED" -> List.of("PERMIT_REVOKED");
            case "EXPIRED" -> List.of("PERMIT_EXPIRED");
            default -> List.of("PERMIT_NOT_VALID");
        };
        List<String> reasons = switch (effectiveStatus) {
            case "VALID" -> List.of("许可在有效期内");
            case "REVOKED" -> List.of(permit.revocation == null ? "许可已撤销" : "许可已撤销: " + permit.revocation.reason());
            case "EXPIRED" -> List.of("许可已过期，禁止继续作为有效依据");
            default -> List.of("许可未生效");
        };
        return new PermitAssessmentResponse(
                permit.requestId,
                permit.taskId,
                permit.taskVersion,
                permit.stage,
                permit.action,
                permit.projectId,
                permit.regionId,
                permit.siteId,
                riskLevel,
                riskLabel,
                permit.clearanceScope,
                clearanceConclusion,
                psmsClearanceLabel,
                VERIFIER_ROLE,
                effectiveStatus,
                psmsPermitLabel,
                permit.permitId,
                permit.permitRevision,
                iso(permit.issuedAt),
                iso(permit.validUntil),
                permit.assessedAt,
                reasonCodes,
                reasons,
                permit.issuedEvidenceRefs,
                permit.issuedConditions,
                permit.revocation,
                idempotentReplay);
    }

    /** 工艺侧状态映射：仅 VALID 且未过期可映射为“有效”；REVOKED 映射为“撤销”；未知与过期一律映射为“拒绝”。 */
    static String mapPsmsPermitLabel(String permitStatus, Instant validUntil, Instant now) {
        if ("REVOKED".equals(permitStatus)) {
            return "撤销";
        }
        if ("VALID".equals(permitStatus) && validUntil != null && now.isBefore(validUntil)) {
            return "有效";
        }
        return "拒绝";
    }

    private ObservedOccupancyView observeOccupancy(PsmsSiteCatalog.AreaMapping area,
                                                   Instant now,
                                                   String projectId,
                                                   String regionId) {
        // 1. 电子围栏实时在场人数（在 PSMS 目标租户作用域下读库，避免 svc-psms 跨租户串读围栏/人员）
        List<ZonePresence> presences = callInTenantScope(projectId, regionId, zonePresenceService::list);
        int insideCount = 0;
        int bufferCount = 0;
        for (ZonePresence p : presences) {
            if ("fence".equals(p.kind()) && p.fenceId() != null && area.fenceIds().contains(p.fenceId())) {
                insideCount += p.personCount();
                bufferCount += p.bufferCount();
            }
        }

        // 2. 场站网关传感快照（物理传感事实，非工艺伪造；保持在背景作用域之外避免触发 ScsScopedReferenceData JDBC 探测）
        ZoneSnapshot snapshot = null;
        if (area.sensorZoneCode() != null) {
            for (ZoneSnapshot s : zoneStateService.list()) {
                if (area.sensorZoneCode().equalsIgnoreCase(s.code())) {
                    snapshot = s;
                    break;
                }
            }
        }
        boolean sensorOnline = snapshot != null && snapshot.online() && isFresh(snapshot.updatedAt(), now);
        Boolean personnelWorking = snapshot == null ? null : snapshot.personnelWorking();
        Boolean vehiclePresent = snapshot == null ? null : snapshot.vehiclePresent();

        String conclusion;
        if (insideCount > 0 || bufferCount > 0
                || Boolean.TRUE.equals(personnelWorking) || Boolean.TRUE.equals(vehiclePresent)) {
            conclusion = "OCCUPIED";
        } else if (isAuthoritativeSensorClear(area, snapshot, sensorOnline)) {
            conclusion = "CLEAR";
        } else {
            // 即使 insideCount == 0，只要权威传感通道未接入/离线/陈旧/未知，严禁推断清场通过！
            conclusion = "UNKNOWN";
        }

        return new ObservedOccupancyView(
                area.canonicalAreaCode(),
                area.areaName(),
                area.sensorZoneCode(),
                sensorOnline,
                personnelWorking,
                vehiclePresent,
                insideCount,
                bufferCount,
                conclusion,
                snapshot != null && snapshot.updatedAt() != null ? snapshot.updatedAt() : iso(now));
    }

    /**
     * 按区域实际绑定的权威传感通道判定清场（对齐 {@link ZoneSnapshot} / {@link ZoneStateService} 单通道建模）：
     * <ul>
     *   <li>{@code LOADING-A}（限位开关）：权威通道为 {@code personnelWorking}，须为 {@code false} 且 {@code vehiclePresent} 非 {@code true}；</li>
     *   <li>{@code LOADING-B}（位置传感器）：权威通道为 {@code vehiclePresent}，须为 {@code false} 且 {@code personnelWorking} 非 {@code true}；</li>
     *   <li>其余区域：保守要求双通道均为 {@code false}。</li>
     * </ul>
     */
    static boolean isAuthoritativeSensorClear(PsmsSiteCatalog.AreaMapping area,
                                              ZoneSnapshot snapshot,
                                              boolean sensorOnline) {
        if (!sensorOnline || snapshot == null) {
            return false;
        }
        Boolean personnelWorking = snapshot.personnelWorking();
        Boolean vehiclePresent = snapshot.vehiclePresent();
        if (Boolean.TRUE.equals(personnelWorking) || Boolean.TRUE.equals(vehiclePresent)) {
            return false;
        }
        String zoneCode = area != null && area.sensorZoneCode() != null
                ? area.sensorZoneCode().trim().toUpperCase(Locale.ROOT)
                : (snapshot.code() == null ? "" : snapshot.code().trim().toUpperCase(Locale.ROOT));
        String sensorType = snapshot.sensorType() == null ? "" : snapshot.sensorType().trim();
        if ("LOADING-A".equals(zoneCode) || sensorType.contains("限位开关")) {
            return Boolean.FALSE.equals(personnelWorking);
        }
        if ("LOADING-B".equals(zoneCode) || sensorType.contains("位置传感器")) {
            return Boolean.FALSE.equals(vehiclePresent);
        }
        return Boolean.FALSE.equals(personnelWorking) && Boolean.FALSE.equals(vehiclePresent);
    }

    private boolean isFresh(String updatedAtIso, Instant now) {
        if (updatedAtIso == null || updatedAtIso.isBlank()) {
            return false;
        }
        try {
            Instant ts = OffsetDateTime.parse(updatedAtIso).toInstant();
            long ageMs = now.toEpochMilli() - ts.toEpochMilli();
            return ageMs >= -500L && ageMs <= Math.max(1000L, props.getSensorMaxAgeMs());
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private List<DemoFence> findAreaFences(PsmsSiteCatalog.AreaMapping area, String projectId, String regionId) {
        return callInTenantScope(projectId, regionId, fenceRepository::findAll).stream()
                .filter(f -> !f.isDeleted && area.fenceIds().contains(f.id))
                .toList();
    }

    private static <T> T callInTenantScope(String projectId, String regionId, java.util.function.Supplier<T> action) {
        if (isBlank(projectId) || isBlank(regionId)) {
            return action.get();
        }
        var scope = new com.bproject.iam.context.ScopeTriple(projectId.trim(), regionId.trim(), "SCS");
        return com.bproject.safety.config.ScsCentralScope.callInBackgroundScope(scope, action);
    }

    private Optional<PermitRecord> findLatestUnresolvedRevokedForTaskSlot(
            String taskId, String canonicalAreaCode, String workPosition) {
        PermitRecord matched = null;
        for (PermitRecord p : permitsById.values()) {
            if ("REVOKED".equals(p.status)
                    && p.supersededByPermitId == null
                    && p.taskId.equals(taskId)
                    && p.canonicalAreaCode.equalsIgnoreCase(canonicalAreaCode)
                    && p.workPosition.equalsIgnoreCase(workPosition)) {
                matched = p;
            }
        }
        return Optional.ofNullable(matched);
    }

    private static String describeOccupiedDetail(String prefix, ObservedOccupancyView occupancy) {
        List<String> triggers = new ArrayList<>();
        if (occupancy.fenceInsidePersonCount() > 0) {
            triggers.add("围栏内人员占用(" + occupancy.fenceInsidePersonCount() + "人)");
        }
        if (occupancy.fenceBufferPersonCount() > 0) {
            triggers.add("缓冲区人员占用(" + occupancy.fenceBufferPersonCount() + "人)");
        }
        if (Boolean.TRUE.equals(occupancy.personnelWorking())) {
            triggers.add("传感人员作业(personnelWorking=true)");
        }
        if (Boolean.TRUE.equals(occupancy.vehiclePresent())) {
            triggers.add("车辆占用(vehiclePresent=true)");
        }
        String triggerPart = triggers.isEmpty() ? "" : "[" + String.join("、", triggers) + "]";
        return prefix + triggerPart
                + "（围栏内人数=" + occupancy.fenceInsidePersonCount()
                + "，缓冲区人数=" + occupancy.fenceBufferPersonCount()
                + "，传感 personnelWorking=" + occupancy.personnelWorking()
                + "，vehiclePresent=" + occupancy.vehiclePresent() + "）";
    }

    private Optional<StoredReviewRequest> findValidClosedReview(String originalPermitId, Instant now) {
        List<StoredReviewRequest> list = reviewsByPermitId.get(originalPermitId);
        if (list == null || list.isEmpty()) {
            return Optional.empty();
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            StoredReviewRequest r = list.get(i);
            if (r.response().reapplyAllowed()
                    && r.validUntilInstant() != null
                    && now.isBefore(r.validUntilInstant())) {
                return Optional.of(r);
            }
        }
        return Optional.empty();
    }

    private Optional<PermitRecord> findActivePermitForSlot(String canonicalAreaCode, String workPosition, Instant now) {
        for (PermitRecord p : permitsById.values()) {
            if ("VALID".equals(p.status) && now.isBefore(p.validUntil)
                    && p.canonicalAreaCode.equalsIgnoreCase(canonicalAreaCode)
                    && p.workPosition.equalsIgnoreCase(workPosition)) {
                return Optional.of(p);
            }
        }
        return Optional.empty();
    }

    private void refreshExpiredLocked(Instant now) {
        for (PermitRecord p : permitsById.values()) {
            if ("VALID".equals(p.status) && !now.isBefore(p.validUntil)) {
                p.status = "EXPIRED";
            }
        }
    }

    private PermitRecord requirePermit(String permitId) {
        if (permitId == null || permitId.isBlank()) {
            throw ApiException.badRequest("必须提供 permitId");
        }
        PermitRecord permit = permitsById.get(permitId.trim());
        if (permit == null) {
            throw ApiException.notFound("未找到对应的安全许可: " + permitId);
        }
        return permit;
    }

    private void reportPermitTaskEvent(String actionType, String actionCode, String taskId,
                                       String projectId, String regionId, String objectId,
                                       String deviceCode, String locationCode, String statusCode,
                                       String summary, String explicitOperator, Map<String, Object> params) {
        if (taskEventReporter == null) {
            return;
        }
        taskEventReporter.reportAfterCommit(new com.bproject.safety.module.platform.SysTaskEventReporter.EventInput(
                null,
                taskId,
                projectId,
                regionId,
                actionType,
                actionCode,
                "PSMS_PERMIT",
                objectId,
                deviceCode,
                locationCode,
                statusCode,
                summary,
                null,
                explicitOperator,
                params));
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }

    private static String iso(Instant value) {
        return OffsetDateTime.ofInstant(value, SHANGHAI).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }
}
