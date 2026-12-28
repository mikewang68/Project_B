package com.bproject.safety.module.review;

import com.bproject.iam.context.ScopeSql;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.DeviceCodeNormalizer;
import com.bproject.safety.module.alert.model.TaskIdResolver;
import com.bproject.safety.module.alert.model.TimelineEvent;
import com.bproject.safety.module.alert.repository.AlertQuery;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.service.AlertReviewService;
import com.bproject.safety.module.ops.service.AuditLogService;
import com.bproject.safety.module.psms.PsmsActiveOrderService;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OutboxItemView;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RawTimelineRow;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.WorkOrderTimelineView;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ZoneSignalResponse;
import com.bproject.safety.module.psms.PsmsIntegrationProperties;
import com.bproject.safety.module.psms.PsmsPermitLedgerService;
import com.bproject.safety.module.psms.PsmsRevocationOutboxService;
import com.bproject.safety.module.psms.PsmsZoneSignalService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 以 TaskID（工单号）为主线的只读复盘聚合服务（规格书 2.6 / 8.3 / 议题四）。
 *
 * <p>把任务下发、工序执行、状态变化、告警与操作日志串成一条可动画回放的时间轴。
 * 严格只读：本服务与对外接口不产生任何控制写操作（★1.3.1），
 * 不下发驱动/停机指令、不读写安全保护寄存器。</p>
 */
@Service
public class TaskReviewService {

    private static final Logger log = LoggerFactory.getLogger(TaskReviewService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int DEFAULT_LIMIT = 500;
    private static final int DEFAULT_MAX_LIMIT = 2000;
    private static final int DEFAULT_ALERT_SCAN_LIMIT = 2000;
    private static final int DEFAULT_AUDIT_SCAN_PAGE_SIZE = 200;
    private static final int DEFAULT_AUDIT_SCAN_MAX_PAGES = 10;
    private static final String TASK_ID_PATTERN = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}";

    public static final String CATEGORY_TASK = "TASK";
    public static final String CATEGORY_PERMIT = "PERMIT";
    public static final String CATEGORY_ALERT = "ALERT";
    public static final String CATEGORY_OPERATION = "OPERATION";
    public static final String CATEGORY_AUDIT = "AUDIT";
    public static final String CATEGORY_EXTERNAL = "EXTERNAL";

    private final AlertRepository alerts;
    private final AuditLogService auditLogService;
    private final AlertReviewService alertReviewService;
    private final ObjectProvider<PsmsActiveOrderService> activeOrders;
    private final ObjectProvider<PsmsPermitLedgerService> permitLedger;
    private final ObjectProvider<PsmsRevocationOutboxService> revocationOutbox;
    private final ObjectProvider<PsmsZoneSignalService> zoneSignals;
    private final ObjectProvider<PsmsIntegrationProperties> psmsProperties;
    private final Clock clock;
    private final int defaultLimit;
    private final int maxLimit;
    private final int alertScanLimit;
    private final int auditScanPageSize;
    private final int auditScanMaxPages;
    private final AtomicLong seq = new AtomicLong();

    @Autowired
    public TaskReviewService(AlertRepository alerts,
                             AuditLogService auditLogService,
                             AlertReviewService alertReviewService,
                             ObjectProvider<PsmsActiveOrderService> activeOrders,
                             ObjectProvider<PsmsPermitLedgerService> permitLedger,
                             ObjectProvider<PsmsRevocationOutboxService> revocationOutbox,
                             ObjectProvider<PsmsZoneSignalService> zoneSignals,
                             ObjectProvider<PsmsIntegrationProperties> psmsProperties,
                             Clock clock,
                             @Value("${app.review.default-limit:500}") int defaultLimit,
                             @Value("${app.review.max-limit:2000}") int maxLimit,
                             @Value("${app.review.alert-scan-limit:2000}") int alertScanLimit,
                             @Value("${app.review.audit-scan-page-size:200}") int auditScanPageSize,
                             @Value("${app.review.audit-scan-max-pages:10}") int auditScanMaxPages,
                             @Value("${app.review.task-id-pattern:}") String taskIdPattern) {
        this.alerts = alerts;
        this.auditLogService = auditLogService;
        this.alertReviewService = alertReviewService;
        this.activeOrders = activeOrders;
        this.permitLedger = permitLedger;
        this.revocationOutbox = revocationOutbox;
        this.zoneSignals = zoneSignals;
        this.psmsProperties = psmsProperties;
        this.clock = clock;
        this.defaultLimit = Math.max(10, defaultLimit);
        this.maxLimit = Math.max(this.defaultLimit, maxLimit);
        this.alertScanLimit = Math.max(100, alertScanLimit);
        this.auditScanPageSize = Math.max(20, Math.min(200, auditScanPageSize));
        this.auditScanMaxPages = Math.max(1, auditScanMaxPages);
        if (taskIdPattern != null && !taskIdPattern.isBlank()) {
            TaskIdResolver.configureBarePattern(taskIdPattern);
        }
    }

    /** 兼容既有单元测试的 8 参构造。 */
    public TaskReviewService(AlertRepository alerts,
                             AuditLogService auditLogService,
                             AlertReviewService alertReviewService,
                             ObjectProvider<PsmsActiveOrderService> activeOrders,
                             ObjectProvider<PsmsPermitLedgerService> permitLedger,
                             ObjectProvider<PsmsRevocationOutboxService> revocationOutbox,
                             ObjectProvider<PsmsZoneSignalService> zoneSignals,
                             Clock clock) {
        this(alerts, auditLogService, alertReviewService, activeOrders, permitLedger, revocationOutbox,
                zoneSignals, null, clock, DEFAULT_LIMIT, DEFAULT_MAX_LIMIT, DEFAULT_ALERT_SCAN_LIMIT,
                DEFAULT_AUDIT_SCAN_PAGE_SIZE, DEFAULT_AUDIT_SCAN_MAX_PAGES, null);
    }

    public record TimelineItem(String at, long seq, String category, String type, String title,
                               String detail, String refId, String source) {}

    public record Summary(int eventCount, int alertCount, int operationCount, String startAt, String endAt) {}

    public record AlertBrief(String alertId, String title, String risk, String status, String occurredAt,
                             String deviceCode, String area, String eventType, String source) {}

    public record TaskTimeline(String taskId, String generatedAt, boolean readonly, Summary summary,
                               List<AlertBrief> alerts, List<TimelineItem> operations, List<TimelineItem> timeline,
                               List<String> warnings) {}

    public record AlertPackSummary(String alertId, String eventType, String deviceCode, String occurredAt,
                                   String workOrderStatus, String deviceSnapshotStatus, String handlingStatus,
                                   String videoIndexStatus, String detailPath) {}

    public record VideoIndexEntry(String alertId, String status, String reason, Object data) {}

    public record TaskReviewPack(String taskId, String generatedAt, boolean readonly, Map<String, Object> task,
                                 List<AlertPackSummary> alerts, TaskTimeline timeline,
                                 List<VideoIndexEntry> videoIndex, List<String> warnings) {}

    private record TimelineBuild(TaskTimeline timeline, Map<String, Object> taskSummary) {}

    /** 时间轴查询（只读）。from / to 可选 ISO-8601；limit 默认 500、上限 2000；includeExternal 默认 true。 */
    public TaskTimeline timeline(String taskId, String from, String to, Integer limit, Boolean includeExternal) {
        return buildTimeline(taskId, from, to, limit, includeExternal).timeline();
    }

    private TimelineBuild buildTimeline(String taskId, String from, String to, Integer limit, Boolean includeExternal) {
        String cleanId = normalizeTaskId(taskId);
        OffsetDateTime fromAt = parseOptional(from, "from");
        OffsetDateTime toAt = parseOptional(to, "to");
        if (fromAt != null && toAt != null && fromAt.isAfter(toAt)) {
            throw ApiException.badRequest("开始时间 from 不能晚于结束时间 to");
        }
        int max = limit == null || limit < 1 ? defaultLimit : Math.min(limit, maxLimit);
        boolean withExternal = includeExternal == null || includeExternal;

        List<String> warnings = new ArrayList<>();
        List<AlertBrief> alertBriefs = new ArrayList<>();
        List<TimelineItem> operations = new ArrayList<>();
        List<TimelineItem> all = new ArrayList<>();
        Map<String, Object> taskSummary = new LinkedHashMap<>();

        collectAlerts(cleanId, alertBriefs, all);
        boolean psmsAllowed = isPsmsAllowedInCurrentScope();
        if (psmsAllowed) {
            collectPermitAndSignals(cleanId, taskSummary, all, warnings);
        }
        collectAudit(cleanId, fromAt == null ? null : fromAt.toString(), toAt == null ? null : toAt.toString(),
                operations, all, warnings);
        if (withExternal) {
            if (psmsAllowed) {
                collectExternal(cleanId, taskSummary, all, warnings);
            } else {
                warnings.add("当前租户作用域不在工艺系统（PSMS）联锁对接范围内，已跳过跨租户工艺台账拉取");
            }
        }

        List<TimelineItem> filtered = new ArrayList<>();
        for (TimelineItem item : all) {
            OffsetDateTime at = parseQuiet(item.at());
            if (at != null && fromAt != null && at.toInstant().isBefore(fromAt.toInstant())) continue;
            if (at != null && toAt != null && at.toInstant().isAfter(toAt.toInstant())) continue;
            filtered.add(item);
        }
        filtered.sort(Comparator
                .comparing((TimelineItem i) -> {
                    OffsetDateTime odt = parseQuiet(i.at());
                    return odt == null ? null : odt.toInstant();
                }, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingLong(TimelineItem::seq));
        if (filtered.size() > max) {
            warnings.add("时间轴共 " + filtered.size() + " 条，已按 limit 截断至 " + max + " 条（按时间升序保留最早的记录）");
            filtered = new ArrayList<>(filtered.subList(0, max));
        }

        String startAt = filtered.isEmpty() ? null : filtered.get(0).at();
        String endAt = filtered.isEmpty() ? null : filtered.get(filtered.size() - 1).at();
        Summary summary = new Summary(filtered.size(), alertBriefs.size(), operations.size(), startAt, endAt);
        TaskTimeline timeline = new TaskTimeline(cleanId, nowIso(), true, summary, List.copyOf(alertBriefs),
                List.copyOf(operations), List.copyOf(filtered), List.copyOf(warnings));
        return new TimelineBuild(timeline, taskSummary);
    }

    /** 任务复盘包：任务概要（含许可与工艺连接摘要）+ 关联告警复盘摘要 + 合并只读时间轴 + 视频索引汇总。 */
    public TaskReviewPack reviewPack(String taskId, String from, String to, Integer limit, Boolean includeExternal) {
        String cleanId = normalizeTaskId(taskId);
        TimelineBuild built = buildTimeline(cleanId, from, to, limit, includeExternal);
        TaskTimeline timeline = built.timeline();
        List<String> warnings = new ArrayList<>(timeline.warnings());
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("taskId", cleanId);
        task.put("readonly", true);
        task.put("boundaryNote", "只读复盘：不下发驱动/停机指令、不读写安全保护寄存器（★1.3.1）");
        task.putAll(built.taskSummary());

        List<AlertPackSummary> alertPacks = new ArrayList<>();
        List<VideoIndexEntry> videos = new ArrayList<>();
        for (AlertBrief brief : timeline.alerts()) {
            try {
                AlertReviewService.ReviewPack pack = alertReviewService.review(brief.alertId());
                alertPacks.add(new AlertPackSummary(pack.eventId(), pack.eventType(), pack.deviceCode(),
                        pack.occurredAt() == null ? null : pack.occurredAt().toString(),
                        pack.workOrder().status(), pack.deviceSnapshot().status(),
                        pack.handling().status(), pack.videoIndex().status(),
                        "/api/v1/alerts/" + pack.eventId() + "/review-pack"));
                videos.add(new VideoIndexEntry(pack.eventId(), pack.videoIndex().status(),
                        pack.videoIndex().reason(), pack.videoIndex().data()));
            } catch (Exception ex) {
                warnings.add("告警 " + brief.alertId() + " 复盘摘要获取失败：" + ex.getMessage());
                alertPacks.add(new AlertPackSummary(brief.alertId(), brief.eventType(), brief.deviceCode(),
                        brief.occurredAt(), "UNAVAILABLE", "UNAVAILABLE", "UNAVAILABLE", "UNAVAILABLE",
                        "/api/v1/alerts/" + brief.alertId() + "/review-pack"));
            }
        }
        task.put("alertCount", alertPacks.size());
        task.put("eventCount", timeline.summary().eventCount());
        task.put("startAt", timeline.summary().startAt());
        task.put("endAt", timeline.summary().endAt());
        return new TaskReviewPack(cleanId, nowIso(), true, task, List.copyOf(alertPacks), timeline,
                List.copyOf(videos), List.copyOf(warnings));
    }

    private void collectAlerts(String taskId, List<AlertBrief> briefs, List<TimelineItem> all) {
        List<DemoAlert> candidates;
        try {
            candidates = alerts.filterRecent(new AlertQuery(null, null, null, null, null, null, null,
                    null, null, null, 1, 200, null), alertScanLimit);
        } catch (Exception ex) {
            log.warn("读取告警失败 task={}: {}", taskId, ex.getMessage());
            return;
        }
        for (DemoAlert alert : candidates) {
            Optional<String> resolved = TaskIdResolver.resolve(alert);
            if (resolved.isEmpty() || !taskId.equalsIgnoreCase(resolved.get().trim())) continue;
            String normalizedDevice = DeviceCodeNormalizer.normalize(alert.target);
            briefs.add(new AlertBrief(alert.id, alert.title, alert.getRisk(), alert.getStatus(),
                    alert.occurredAt == null ? null : alert.occurredAt.toString(),
                    normalizedDevice != null ? normalizedDevice : alert.target,
                    alert.area, alert.eventType, alert.source));
            all.add(new TimelineItem(alert.occurredAt == null ? null : alert.occurredAt.toString(),
                    nextSeq(), CATEGORY_ALERT, "ALERT_CREATED",
                    "告警产生：" + safe(alert.title),
                    "设备 " + safe(alert.target) + " · 区域 " + safe(alert.area) + " · 等级 " + safe(alert.getRisk()),
                    alert.id, "SCS_ALERT"));
            List<TimelineEvent> timeline = alert.timeline == null ? List.of() : alert.timeline;
            for (TimelineEvent event : timeline) {
                all.add(new TimelineItem(event.at() == null ? null : event.at().toString(), nextSeq(),
                        CATEGORY_ALERT, event.eventType() == null ? "ALERT_TIMELINE" : event.eventType(),
                        "告警处置：" + safe(event.text()),
                        "状态 " + safe(alert.getStatus()), alert.id, "SCS_ALERT"));
            }
        }
    }

    private void collectPermitAndSignals(String taskId, Map<String, Object> taskSummary,
                                         List<TimelineItem> all, List<String> warnings) {
        PsmsPermitLedgerService ledger = permitLedger.getIfAvailable();
        if (ledger != null) {
            try {
                ledger.findLatestPermitForTask(taskId).ifPresent(permit -> {
                    taskSummary.put("latestPermitId", permit.permitId());
                    taskSummary.put("latestPermitStatus", permit.permitStatus());
                    taskSummary.put("latestPermitIssuedAt", permit.issuedAt());
                    taskSummary.put("latestPermitValidUntil", permit.validUntil());
                    all.add(new TimelineItem(permit.assessedAt(), nextSeq(), CATEGORY_PERMIT, "PERMIT_ASSESSED",
                            "许可评估：" + safe(permit.permitStatus()),
                            "区域 " + safe(permit.clearanceScope() == null ? null : permit.clearanceScope().areaCode())
                                    + " · 工位 " + safe(permit.clearanceScope() == null ? null : permit.clearanceScope().workPosition())
                                    + " · 动作 " + safe(permit.action()),
                            permit.permitId(), "SCS_PERMIT_LEDGER"));
                    if (permit.revocation() != null) {
                        all.add(new TimelineItem(permit.revocation().occurredAt(), nextSeq(), CATEGORY_PERMIT,
                                "PERMIT_REVOKED", "许可撤销：" + safe(permit.revocation().statusCode()),
                                safe(permit.revocation().reason()), permit.permitId(), "SCS_PERMIT_LEDGER"));
                    }
                });
            } catch (Exception ex) {
                warnings.add("联锁许可台账读取失败：" + ex.getMessage());
            }
        }
        PsmsRevocationOutboxService outbox = revocationOutbox.getIfAvailable();
        if (outbox != null) {
            try {
                for (OutboxItemView item : outbox.listAll()) {
                    if (!taskId.equalsIgnoreCase(String.valueOf(item.taskId()))) continue;
                    all.add(new TimelineItem(item.firstAttemptAt(), nextSeq(), CATEGORY_PERMIT, "REVOCATION_OUTBOX",
                            "撤销回传：" + safe(item.deliveryState()),
                            "尝试 " + item.attemptCount() + "/" + item.maxAttempts()
                                    + (item.lastError() == null ? "" : " · " + item.lastError()),
                            item.eventId(), "SCS_REVOCATION_OUTBOX"));
                }
            } catch (Exception ex) {
                warnings.add("撤销发件箱读取失败：" + ex.getMessage());
            }
        }
        PsmsZoneSignalService signals = zoneSignals.getIfAvailable();
        if (signals != null) {
            try {
                for (ZoneSignalResponse signal : signals.listAll()) {
                    if (!taskId.equalsIgnoreCase(String.valueOf(signal.taskId()))) continue;
                    all.add(new TimelineItem(signal.effectiveAt(), nextSeq(), CATEGORY_TASK, "ZONE_SIGNAL",
                            "围栏业务信号：" + safe(signal.operation()),
                            "区域 " + safe(signal.canonicalAreaCode()) + " · 工位 " + safe(signal.workPosition())
                                    + " · 状态 " + safe(signal.applyStatus()),
                            signal.eventId(), "SCS_ZONE_SIGNAL"));
                }
            } catch (Exception ex) {
                warnings.add("围栏业务信号读取失败：" + ex.getMessage());
            }
        }
    }

    private void collectAudit(String taskId, String from, String to, List<TimelineItem> operations,
                              List<TimelineItem> all, List<String> warnings) {
        try {
            for (int page = 1; page <= auditScanMaxPages; page++) {
                AuditLogService.AuditQueryResult result = auditLogService.query(null, null, null, null, taskId,
                        from, to, page, auditScanPageSize);
                if (result == null || result.list() == null || result.list().isEmpty()) break;
                for (AuditLogService.AuditRecord record : result.list()) {
                    TimelineItem item = new TimelineItem(record.time(), nextSeq(), CATEGORY_AUDIT,
                            record.actionCode(), "操作留痕：" + safe(record.actionCode()),
                            safe(record.summary()), record.id(), "SCS_AUDIT_" + safe(record.origin()));
                    operations.add(item);
                    all.add(item);
                }
                if (page * auditScanPageSize >= result.total()) break;
            }
        } catch (Exception ex) {
            warnings.add("审计台账读取失败：" + ex.getMessage());
        }
    }

    /**
     * 校验当前登录作用域是否有权读取 PSMS 单场站内存台账与外部工艺时间轴，防止跨租户读取他场站工单。
     */
    private boolean isPsmsAllowedInCurrentScope() {
        var ctx = ScsCentralScope.current();
        if (ctx == null || ctx.global()) {
            return true;
        }
        if (ctx.scopeMode() != ScopeSql.Mode.SCOPED || ctx.activeScope() == null || ctx.activeScope().isEmpty()) {
            return false;
        }
        PsmsIntegrationProperties props = psmsProperties == null ? null : psmsProperties.getIfAvailable();
        if (props == null || props.getProjectId().isBlank() || props.getRegionId().isBlank()) {
            return false;
        }
        for (var tuple : ctx.activeScope()) {
            if (props.getProjectId().equals(tuple.projectId())
                    && props.getRegionId().equals(tuple.regionId())
                    && "SCS".equals(tuple.subsystemCode())) {
                return true;
            }
        }
        return false;
    }

    private void collectExternal(String taskId, Map<String, Object> taskSummary, List<TimelineItem> all,
                                 List<String> warnings) {
        PsmsActiveOrderService service = activeOrders.getIfAvailable();
        if (service == null) {
            warnings.add("工艺工序时间轴未接入（app.psms-integration.enabled 未开启），仅展示本地数据");
            return;
        }
        WorkOrderTimelineView view;
        try {
            view = service.queryTimeline(taskId);
        } catch (Exception ex) {
            warnings.add("工艺工序时间轴拉取失败，已降级为仅本地数据：" + ex.getMessage());
            return;
        }
        if (view == null) {
            warnings.add("工艺工序时间轴返回为空，已降级为仅本地数据");
            return;
        }
        taskSummary.put("externalConnectionStatus", view.connectionStatus());
        taskSummary.put("externalConnectionNote", view.connectionNote());
        taskSummary.put("externalLedgerRevision", view.ledgerRevision());
        taskSummary.put("externalQueriedAt", view.queriedAt());
        taskSummary.put("archivedFromActiveList", view.archivedFromActiveList());
        if (!"CONNECTED".equals(view.connectionStatus())) {
            warnings.add("工艺工序时间轴暂不可用（" + safe(view.connectionNote()) + "），已降级为仅本地数据");
            return;
        }
        List<RawTimelineRow> events = view.events() == null ? List.of() : view.events();
        taskSummary.put("externalEventCount", events.size());
        for (RawTimelineRow row : events) {
            all.add(new TimelineItem(row.occurredAt(), nextSeq(), CATEGORY_EXTERNAL, "PROCESS_STEP",
                    "工序：" + safe(row.stage()) + " / " + safe(row.action()),
                    "节点 " + safe(row.node()) + (row.location() == null ? "" : " · 位置 " + row.location())
                            + (row.exceptionId() == null ? "" : " · 异常 " + row.exceptionId()),
                    row.commandId(), "PSMS_TIMELINE"));
        }
    }

    private String normalizeTaskId(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw ApiException.badRequest("必须提供工单号 taskId");
        }
        String clean = taskId.trim();
        if (!clean.matches(TASK_ID_PATTERN)) {
            throw ApiException.badRequest("工单号格式不合法（仅允许字母、数字与 _ . : - ，最长 128 位）");
        }
        return clean;
    }

    private OffsetDateTime parseOptional(String value, String name) {
        if (value == null || value.isBlank()) return null;
        try {
            return OffsetDateTime.parse(value.trim());
        } catch (DateTimeParseException ex) {
            throw ApiException.badRequest("时间参数 " + name + " 需为 ISO-8601（如 2026-12-25T00:00:00+08:00）: " + value);
        }
    }

    private static OffsetDateTime parseQuiet(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return OffsetDateTime.parse(value.trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private long nextSeq() {
        return seq.incrementAndGet();
    }

    private String nowIso() {
        return OffsetDateTime.now(clock.withZone(SHANGHAI)).toString();
    }

    private static String safe(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
