package com.bproject.safety.module.psms;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.SafetyInspectionRecordView;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 安全巡检来源核对服务（GYE052，仅安全巡检来源）。
 *
 * <p>基于 SCS 移动端现场安全巡检隐患上报（{@code POST /api/v1/mobile/hazards}，落库于 {@link AlertRepository}，
 * {@code source="现场上报"} / {@code ruleId="MOBILE_HAZARD"}）按来源事件号提供只读核对，
 * 明确标注责任归口方与铁路边界（铁路股道与摘挂由铁路侧提供），避免与现场岗位重复上报。</p>
 */
@Service
@ConditionalOnProperty(name = "app.psms-integration.enabled", havingValue = "true")
public class PsmsInspectionService {

    private static final String DUPLICATE_GUARD = "SCS 仅归口上报经安全巡检通道登记的隐患事件；若现场岗位已在班组台账登记，请按 authorityOwner 归口，避免重复上报";
    private static final String RAILWAY_BOUNDARY = "铁路股道状态与摘挂巡检由铁路侧系统提供，不属于 SCS 安全巡检上报范围";

    private final AlertRepository alertRepository;
    private final PsmsSiteCatalog catalog;
    private final PsmsScopeValidator scopeValidator;

    public PsmsInspectionService(AlertRepository alertRepository,
                                 PsmsSiteCatalog catalog,
                                 PsmsScopeValidator scopeValidator) {
        this.alertRepository = alertRepository;
        this.catalog = catalog;
        this.scopeValidator = scopeValidator;
    }

    public SafetyInspectionRecordView findBySourceEventId(String sourceEventId,
                                                          String projectId,
                                                          String regionId,
                                                          String siteId) {
        scopeValidator.verifySiteScope(projectId, regionId, siteId);
        if (!PsmsEndpointGuard.isSafeIdentifier(sourceEventId)) {
            throw ApiException.badRequest("须提供合法的安全巡检来源事件号 sourceEventId");
        }
        String key = sourceEventId.trim();
        var scope = new com.bproject.iam.context.ScopeTriple(projectId.trim(), regionId.trim(), "SCS");
        return com.bproject.safety.config.ScsCentralScope.callInBackgroundScope(scope, () -> {
            Optional<DemoAlert> byId = alertRepository.findById(key).filter(this::isSafetyInspectionAlert);
            if (byId.isPresent()) {
                return toView(byId.get(), byId.get().id);
            }
            DemoAlert byDedup = alertRepository.findAll().stream()
                    .filter(this::isSafetyInspectionAlert)
                    .filter(a -> key.equals(a.dedupKey) || (a.dedupKey != null && a.dedupKey.endsWith(":" + key)))
                    .findFirst()
                    .orElseThrow(() -> ApiException.notFound("未找到对应的 SCS 安全巡检来源记录: " + key));
            String canonicalSourceId = key.equals(byDedup.dedupKey) ? key : byDedup.id;
            return toView(byDedup, canonicalSourceId);
        });
    }

    public List<SafetyInspectionRecordView> list(String projectId, String regionId, String siteId) {
        scopeValidator.verifySiteScope(projectId, regionId, siteId);
        var scope = new com.bproject.iam.context.ScopeTriple(projectId.trim(), regionId.trim(), "SCS");
        return com.bproject.safety.config.ScsCentralScope.callInBackgroundScope(scope, () ->
                alertRepository.findAll().stream()
                        .filter(this::isSafetyInspectionAlert)
                        .map(a -> toView(a, a.id))
                        .toList());
    }

    private boolean isSafetyInspectionAlert(DemoAlert alert) {
        if (alert == null || AlertStatuses.CANCELLED.equals(alert.statusCode)) {
            return false;
        }
        // 铁路股道与摘挂巡检由铁路侧提供，严禁归口为 SCS 安全巡检
        if (isRailwayBoundaryRecord(alert)) {
            return false;
        }
        return "MOBILE_HAZARD".equals(alert.ruleId)
                || "现场上报".equals(alert.source)
                || "安全巡检".equals(alert.source)
                || (alert.dedupKey != null && alert.dedupKey.startsWith("MOBILE_HAZARD:"));
    }

    private boolean isRailwayBoundaryRecord(DemoAlert alert) {
        String source = alert.source == null ? "" : alert.source.toUpperCase(java.util.Locale.ROOT);
        String rule = alert.ruleId == null ? "" : alert.ruleId.toUpperCase(java.util.Locale.ROOT);
        String dedup = alert.dedupKey == null ? "" : alert.dedupKey.toUpperCase(java.util.Locale.ROOT);
        return source.contains("RAIL") || source.contains("铁路") || source.contains("摘挂")
                || rule.startsWith("RAIL") || dedup.startsWith("RAIL:");
    }

    private SafetyInspectionRecordView toView(DemoAlert alert, String sourceEventId) {
        var areaOpt = catalog.findByAreaCode(alert.area);
        String areaCode = areaOpt.map(PsmsSiteCatalog.AreaMapping::canonicalAreaCode).orElse(alert.area);
        String areaName = areaOpt.map(PsmsSiteCatalog.AreaMapping::areaName).orElse(alert.area);

        String conclusion;
        if (AlertStatuses.CLOSED.equals(alert.statusCode)) {
            conclusion = "CLOSED";
        } else if (AlertStatuses.PROCESSING.equals(alert.statusCode)
                || AlertStatuses.PENDING_REVIEW.equals(alert.statusCode)) {
            conclusion = "RECTIFYING";
        } else {
            conclusion = "HAZARD_FOUND";
        }

        List<String> evidenceRefs = new ArrayList<>();
        evidenceRefs.add("ALERT:" + alert.id);
        if (alert.evidence instanceof AlertEvidence.MetricEvidence metric && metric.photos() != null) {
            metric.photos().stream()
                    .map(p -> p == null ? null : p.id())
                    .filter(Objects::nonNull)
                    .forEach(photoId -> evidenceRefs.add("PHOTO:" + photoId));
        }
        if (alert.treatment != null && alert.treatment.photos() != null) {
            alert.treatment.photos().stream()
                    .map(p -> p == null ? null : p.id())
                    .filter(Objects::nonNull)
                    .forEach(photoId -> evidenceRefs.add("TREATMENT_PHOTO:" + photoId));
        }

        List<String> affectedLocations = new ArrayList<>();
        if (areaOpt.isPresent()) {
            affectedLocations.addAll(areaOpt.get().storageCodes());
        } else if (alert.area != null && !alert.area.isBlank()) {
            affectedLocations.add(alert.area);
        }

        String hazardSummary = alert.title;
        if (alert.evidence instanceof AlertEvidence.MetricEvidence metric
                && metric.description() != null && !metric.description().isBlank()) {
            hazardSummary = metric.description();
        } else if (alert.timeline != null && !alert.timeline.isEmpty()
                && alert.timeline.get(0).text() != null && !alert.timeline.get(0).text().isBlank()) {
            hazardSummary = alert.timeline.get(0).text();
        }

        String responsibleRole = (alert.assignee != null && !alert.assignee.isBlank() && !"待分配".equals(alert.assignee.trim()))
                ? alert.assignee.trim() : "现场安全巡检岗";

        return new SafetyInspectionRecordView(
                sourceEventId,
                "SCS_MOBILE_HAZARD_INSPECTION",
                "SCS_SAFETY_INSPECTION",
                areaCode,
                areaName,
                alert.target != null && !alert.target.isBlank() ? alert.target : areaName,
                responsibleRole,
                conclusion,
                conclusion,
                hazardSummary,
                List.copyOf(affectedLocations),
                alert.occurredAt == null ? null : alert.occurredAt.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                List.copyOf(evidenceRefs),
                DUPLICATE_GUARD,
                RAILWAY_BOUNDARY);
    }
}
