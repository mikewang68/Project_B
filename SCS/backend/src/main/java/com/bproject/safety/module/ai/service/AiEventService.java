package com.bproject.safety.module.ai.service;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.idempotency.IdempotencyService;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.module.ai.dto.AiDtos.AiEventPage;
import com.bproject.safety.module.ai.dto.AiDtos.AiFacets;
import com.bproject.safety.module.ai.dto.AiDtos.AiMetrics;
import com.bproject.safety.module.ai.dto.AiRequests.AiAssignRequest;
import com.bproject.safety.module.ai.dto.AiRequests.AiIngestRequest;
import com.bproject.safety.module.ai.dto.AiRequests.FalsePositiveRequest;
import com.bproject.safety.module.ai.dto.AiRequests.ProcessRequest;
import com.bproject.safety.module.ai.dto.AiRequests.ReviewRequest;
import com.bproject.safety.module.ai.dto.AiRequests.SimulateRequest;
import com.bproject.safety.module.ai.dto.AiRequests.TriggerEdgeRequest;
import com.bproject.safety.module.ai.dto.AiRequests.UncertainRequest;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.bproject.safety.module.ai.model.AiBox;
import com.bproject.safety.module.ai.model.AiReviewStatuses;
import com.bproject.safety.module.ai.model.AiRiskLevels;
import com.bproject.safety.module.ai.model.AiTimelineEventTypes;
import com.bproject.safety.module.ai.model.AiTimelineNode;
import com.bproject.safety.module.ai.model.CameraInfo;
import com.bproject.safety.module.ai.model.AiPageResult;
import com.bproject.safety.module.ai.model.DemoAiEvent;
import com.bproject.safety.module.ai.realtime.AiChangeNotifier;
import com.bproject.safety.module.ai.repository.AiEventQuery;
import com.bproject.safety.module.ai.repository.AiEventRepository;
import com.bproject.safety.module.ai.seed.AiDemoSeeder;
import com.bproject.safety.module.alert.dto.AlertRequests.AssignRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.ConfirmRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.StartRequest;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertEvidence.AiEvidence;
import com.bproject.safety.module.alert.model.AlertEvidence.DetectionBox;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoDeviceMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData.DemoUser;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI 事件服务：识别事件 / 证据 / 置信度 / 人工复核 / 派单入口。
 *
 * <p>核心边界：AIEvent 与 Alert 不是同一对象。只有「确认违规」才通过 {@link AlertService#createFromAi}
 * 创建关联 Alert 并进入统一处置主链；误报永不建 Alert；重复 confirm 不重复建。</p>
 */
@Service
public class AiEventService implements com.bproject.safety.module.alert.service.AlertClosureListener {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bproject.safety.config.ScsScopedReferenceData centralReferences;

    private static final Logger log = LoggerFactory.getLogger(AiEventService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final AiEventRepository repository;
    private final AlertService alertService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.module.rule.service.RuleRuntimeService ruleRuntime;
    private final IdempotencyService idempotency;
    private final AiChangeNotifier notifier;
    private final DemoUserProperties demoUser;
    private final DemoMasterData masterData;
    private final DemoDeviceMasterData deviceMasterData;
    private final Clock clock;
    private final AiEventNumberGenerator numberGenerator;
    private final LiveEventGate gate;
    /** review-#6：事件级分段锁（替代 synchronized(id.intern())）。 */
    private final com.bproject.safety.support.concurrency.KeyedLock keyedLock =
            new com.bproject.safety.support.concurrency.KeyedLock();
    private final List<CameraInfo> cameras;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @org.springframework.beans.factory.annotation.Value("${app.demo.seed-enabled:false}")
    private boolean demoMetrics;

    @org.springframework.beans.factory.annotation.Autowired
    public AiEventService(AiEventRepository repository, AlertService alertService,
                          IdempotencyService idempotency, AiChangeNotifier notifier,
                          DemoUserProperties demoUser, DemoMasterData masterData,
                          DemoDeviceMasterData deviceMasterData, Clock clock,
                          AiEventNumberGenerator numberGenerator, LiveEventGate gate,
                          @org.springframework.beans.factory.annotation.Autowired(required = false) ObjectMapper objectMapper) {
        this.repository = repository;
        this.alertService = alertService;
        this.idempotency = idempotency;
        this.notifier = notifier == null ? AiChangeNotifier.NOOP : notifier;
        this.demoUser = demoUser;
        this.masterData = masterData;
        this.deviceMasterData = deviceMasterData;
        this.clock = clock;
        this.numberGenerator = numberGenerator;
        this.gate = gate;
        this.objectMapper = (objectMapper != null) ? objectMapper : new ObjectMapper();
        this.httpClient = HttpClient.newBuilder()
                // 强制 HTTP/1.1：Java 默认对 http:// 发 h2c 升级，uvicorn/h11 不支持会把请求体丢弃（422）。
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(1500))
                .build();
        this.cameras = new ArrayList<>(AiDemoSeeder.buildCameras(deviceMasterData));
    }

    public AiEventService(AiEventRepository repository, AlertService alertService,
                          IdempotencyService idempotency, AiChangeNotifier notifier,
                          DemoUserProperties demoUser, DemoMasterData masterData,
                          DemoDeviceMasterData deviceMasterData, Clock clock,
                          AiEventNumberGenerator numberGenerator, LiveEventGate gate) {
        this(repository, alertService, idempotency, notifier, demoUser, masterData,
                deviceMasterData, clock, numberGenerator, gate, null);
    }

    // ---------- 查询 ----------

    public AiEventPage page(AiEventQuery query) {
        AiPageResult result = repository.page(query);
        return new AiEventPage(result.page(), result.pageSize(), result.total(),
                metrics(), facets(), result.list());
    }

    public AiMetrics metrics() {
        boolean demoMetrics=this.demoMetrics&&com.bproject.safety.config.ScsCentralScope.current()==null;
        var counts = repository.counts();
        var start=OffsetDateTime.now(clock.withZone(ZONE)).toLocalDate().atStartOfDay(ZONE).toOffsetDateTime();
        long today=demoMetrics?AiDemoSeeder.BASE_TODAY+Math.max(0,counts.total()-AiDemoSeeder.SEED_COUNT)
                :repository.countOccurredBetween(start,start.plusDays(1));
        return new AiMetrics(Math.toIntExact(today),Math.toIntExact(counts.pending()),
                Math.toIntExact(counts.confirmed()+(demoMetrics?AiDemoSeeder.BASE_CONFIRMED:0)),
                Math.toIntExact(counts.falsePositive()+(demoMetrics?AiDemoSeeder.BASE_FALSE:0)),Math.toIntExact(counts.cameraFault()));
    }

    public AiFacets facets() {
        return new AiFacets(
                repository.distinctAreas(), repository.distinctCameras());
    }

    public DemoAiEvent get(String id) {
        return repository.findById(id).orElseThrow(() -> ApiException.notFound("AI 事件不存在: " + id));
    }

    /** 按关联告警反查 AI 原始事件；无关联时 404（历史/非 AI 告警正常无原始事件）。 */
    public DemoAiEvent findByLinkedAlert(String alertId) {
        if (alertId == null || alertId.isBlank()) {
            throw ApiException.badRequest("告警编号不能为空");
        }
        return repository.findByLinkedAlertId(alertId.trim()).stream()
                .findFirst()
                .orElseThrow(() -> ApiException.notFound("该告警暂无关联 AI 原始事件: " + alertId.trim()));
    }

    public List<CameraInfo> cameras() {
        if(com.bproject.safety.config.ScsCentralScope.current()!=null)
            return centralReferences==null?List.of():centralReferences.visible(com.bproject.safety.config.ScsCentralScope.Root.CAMERA,cameras,CameraInfo::cameraId);
        return List.copyOf(cameras);
    }

    // ---------- 人工复核 ----------

    /** 确认违规：待复核/不确定 → 已确认违规，并创建关联 Alert（幂等防重复创建）。 */
    @Transactional
    public DemoAiEvent confirm(String id, ReviewRequest body, String idemKey) {
        return mutate(id, idemKey, "reviewed",
                List.of(AiReviewStatuses.PENDING, AiReviewStatuses.UNCERTAIN), event -> {
                    String reviewer = pick(body == null ? null : body.reviewer());
                    OffsetDateTime reviewedNow = OffsetDateTime.now(clock.withZone(ZONE));
                    event.statusCode = AiReviewStatuses.CONFIRMED;
                    event.reviewer = reviewer;
                    event.reviewedAt = reviewedNow;
                    event.reviewTime = reviewedNow.format(HMS);
                    appendTimeline(event, reviewer + " 确认违规", "active", AiTimelineEventTypes.CONFIRMED);

                    // 已有关联 Alert（重复 confirm / 派单后回流）不重复创建
                    if (event.linkedAlertId == null) {
                        var matched = ruleRuntime == null
                                ? java.util.Optional.<com.bproject.safety.module.rule.service.RuleRuntimeService.MatchedRule>empty()
                                : ruleRuntime.matchAi(event);
                        DemoAlert alert = alertService.createFromAi(
                                toAlertDraft(event, matched.orElse(null)), event.scope());
                        if (repository.claimLinkedAlert(id, alert.id)) {
                            event.linkedAlertId = alert.id;
                            appendTimeline(event, "已生成安全告警 " + alert.id + "，进入统一处置主链", "done",
                                    AiTimelineEventTypes.ALERT_LINKED);
                            log.info("AI 事件 {} 确认违规，关联告警 {}", id, alert.id);
                        } else {
                            // 复查-D4：并发方已抢占关联——本侧重复告警转 CANCELLED，事件挂既有告警
                            DemoAiEvent winner = repository.findById(id).orElse(event);
                            String winnerAlertId = winner.linkedAlertId;
                            alertService.cancelDuplicateAlert(alert.id,
                                    "AI 事件 " + id + " 的关联告警已由并发方建立（" + winnerAlertId + "）");
                            event.linkedAlertId = winnerAlertId;
                            appendTimeline(event, "并发去重：关联至既有告警 " + winnerAlertId, "done",
                                    AiTimelineEventTypes.ALERT_LINKED);
                            log.info("AI 事件 {} 关联抢占失败，复用既有告警 {}", id, winnerAlertId);
                        }
                    }
                });
    }

    /** 标记误报：永不创建 Alert。 */
    @Transactional
    public DemoAiEvent falsePositive(String id, FalsePositiveRequest body, String idemKey) {
        return mutate(id, idemKey, "reviewed",
                List.of(AiReviewStatuses.PENDING, AiReviewStatuses.UNCERTAIN), event -> {
                    String reviewer = pick(body == null ? null : body.reviewer());
                    String reason = body != null && body.reason() != null && !body.reason().isBlank()
                            ? body.reason() : "遮挡误判";
                    OffsetDateTime reviewedNow = OffsetDateTime.now(clock.withZone(ZONE));
                    event.statusCode = AiReviewStatuses.FALSE_POSITIVE;
                    event.reviewer = reviewer;
                    event.reviewedAt = reviewedNow;
                    event.reviewTime = reviewedNow.format(HMS);
                    event.falseReason = reason;
                    appendTimeline(event, "标记为误报（" + reason + "）", "active",
                            AiTimelineEventTypes.FALSE_POSITIVE);
                });
    }

    /** 暂不确定：进入人工复核队列，不生成 Alert。 */
    @Transactional
    public DemoAiEvent uncertain(String id, UncertainRequest body, String idemKey) {
        return mutate(id, idemKey, "changed", List.of(AiReviewStatuses.PENDING), event -> {
            String reviewer = pick(body == null ? null : body.reviewer());
            OffsetDateTime reviewedNow = OffsetDateTime.now(clock.withZone(ZONE));
            event.statusCode = AiReviewStatuses.UNCERTAIN;
            event.reviewer = reviewer;
            event.reviewedAt = reviewedNow;
            event.reviewTime = reviewedNow.format(HMS);
            appendTimeline(event, "置信度不足，转入人工复核队列", "active",
                    AiTimelineEventTypes.UNCERTAIN);
        });
    }

    /**
     * AI 派单：无关联 Alert 时先创建 Alert 并复用 confirm→assign 主链；
     * 已有关联 Alert 时按其当前状态补齐确认后直接派单。不实现第二套派单系统。
     */
    @Transactional
    public DemoAiEvent assign(String id, AiAssignRequest body, String idemKey) {
        return mutate(id, idemKey, "reviewed",
                List.of(AiReviewStatuses.PENDING, AiReviewStatuses.UNCERTAIN, AiReviewStatuses.CONFIRMED), event -> {
                    // 责任人以 USR code 为权威，姓名由主数据解析（F-02），不信任前端姓名。
                    DemoUser user = masterData.resolveUser(
                            body == null ? null : body.assigneeId(),
                            body == null ? null : body.assignee());
                    if (user == null) {
                        // 兼容旧前端缺省派单：默认王建国（USR-002）
                        user = masterData.user("USR-002");
                    }
                    if (user == null) {
                        throw ApiException.unprocessable("派单必须指定有效责任人（userId 或唯一姓名）");
                    }
                    String priority = "紧急".equals(body == null ? null : body.priority()) ? "紧急" : "普通";
                    String note = body == null ? null : body.note();
                    String reviewer = pick(body == null ? null : body.reviewer());

                    String alertId = event.linkedAlertId;
                    if (alertId == null) {
                        DemoAlert created = alertService.createFromAi(toAlertDraft(event), event.scope());
                        alertId = created.id;
                        event.linkedAlertId = alertId;
                    }
                    // 补齐 Alert 主链：新建的 Alert 处于待确认，先 confirm 再 assign
                    DemoAlert current = alertService.get(alertId);
                    if (List.of(AlertStatuses.PENDING_CONFIRM, AlertStatuses.CONFIRMED)
                            .contains(current.statusCode)) {
                        alertService.confirm(alertId, new ConfirmRequest(reviewer), null);
                        current = alertService.get(alertId);
                    }
                    if (event.reviewer == null) {
                        OffsetDateTime reviewedNow = OffsetDateTime.now(clock.withZone(ZONE));
                        event.reviewer = reviewer;
                        event.reviewedAt = reviewedNow;
                        event.reviewTime = reviewedNow.format(HMS);
                    }
                    if (AlertStatuses.PENDING_ASSIGNMENT.equals(current.statusCode)) {
                        AssignRequest req = new AssignRequest(user.name(), user.id(), user.name(),
                                priority, 15, null, null, note);
                        alertService.assign(alertId, req, null);
                        event.statusCode = AiReviewStatuses.ASSIGNED;
                        event.assigneeUserCode = user.id();
                        event.assignee = user.name();
                        event.assignmentPriority = priority;
                        event.assignmentNote = note;
                        event.processStatus = AlertStatuses.label(AlertStatuses.PENDING_PROCESS);
                        appendTimeline(event, "已派单至" + user.name() + "（" + priority + "优先级）", "active",
                                AiTimelineEventTypes.ASSIGNED);
                    } else {
                        // 复查-2.4：主链已被告警页/移动端直接推进，AI 侧同步对齐而非 409 卡死
                        // （旧逻辑 assign 409 后事件永久停在 CONFIRMED，process/close 均不可达）
                        String aiStage = switch (current.statusCode) {
                            case AlertStatuses.PENDING_PROCESS -> AiReviewStatuses.ASSIGNED;
                            case AlertStatuses.CLOSED -> AiReviewStatuses.CLOSED;
                            default -> AiReviewStatuses.PROCESSING;
                        };
                        event.statusCode = aiStage;
                        event.assigneeUserCode = current.assigneeUserCode;
                        event.assignee = current.assignee;
                        event.processStatus = AlertStatuses.label(current.statusCode);
                        appendTimeline(event, "关联告警已由主链推进至"
                                + AlertStatuses.label(current.statusCode) + "，AI 事件同步对齐",
                                "active", AiTimelineEventTypes.NOTE);
                    }
                });
    }

    /** 标记处理中：同步推进关联 Alert 的 start（待处理 → 处理中）。 */
    @Transactional
    public DemoAiEvent process(String id, ProcessRequest body, String idemKey) {
        return mutate(id, idemKey, "changed", List.of(AiReviewStatuses.ASSIGNED), event -> {
            String operator = pick(body == null ? null : body.operator());
            event.statusCode = AiReviewStatuses.PROCESSING;
            event.processStatus = AlertStatuses.label(AlertStatuses.PROCESSING);
            appendTimeline(event, (event.assignee == null ? "责任人" : event.assignee) + " 开始现场处置", "active",
                    AiTimelineEventTypes.PROCESSING);
            if (event.linkedAlertId != null) {
                DemoAlert alert = alertService.get(event.linkedAlertId);
                if (AlertStatuses.PENDING_PROCESS.equals(alert.statusCode)) {
                    alertService.start(event.linkedAlertId, new StartRequest(operator, operator), null);
                }
            }
        });
    }

    /** 关闭 AI 事件（不联动关闭 Alert，处置闭环仍以 Alert 主链为准）。 */
    @Transactional
    public DemoAiEvent close(String id, ProcessRequest body, String idemKey) {
        return mutate(id, idemKey, "changed", List.of(AiReviewStatuses.PROCESSING), event -> {
            event.statusCode = AiReviewStatuses.CLOSED;
            event.processStatus = "已完成";
            appendTimeline(event, "处置完成，事件关闭", "done", AiTimelineEventTypes.CLOSED);
        });
    }

    // ---------- 边端真实 AI 视觉上报 ----------

    /**
     * 接收边端真实 AI 视觉检测上报事件（支持 YOLO 标注框、置信度、快照等）。
     *
     * <p>写入 openGauss 数据库主表与审计时间线，并触发实时告警广播。</p>
     */
    @Transactional
    public DemoAiEvent ingest(AiIngestRequest body, String idemKey) {
        if (body == null) {
            throw ApiException.badRequest("上报内容不能为空");
        }
        String type = body.eventType() != null && !body.eventType().isBlank()
                ? body.eventType().trim() : "AI 视觉异常";

        String effectiveIdemKey = (idemKey != null && !idemKey.isBlank())
                ? idemKey
                : "EDGE-AI:" + (body.cameraCode() != null ? body.cameraCode().trim() : "CAM-01")
                  + ":" + type + ":" + payloadDigest(body);

        String eventId = idempotency.process(effectiveIdemKey, () -> gate.buffer(() -> {
            DemoAiEvent event = new DemoAiEvent();
            event.id = nextAiId();
            event.type = type;
            event.camera = body.cameraCode() != null && !body.cameraCode().isBlank() ? body.cameraCode().trim() : "CAM-01";
            event.cameraName = body.cameraName() != null && !body.cameraName().isBlank() ? body.cameraName().trim() : event.camera;
            event.area = body.areaCode() != null && !body.areaCode().isBlank() ? body.areaCode().trim() : "现场作业区";
            event.confidence = body.confidence() != null ? body.confidence() : 90.0;
            event.threshold = body.threshold() != null ? body.threshold() : 80.0;
            event.durationSec = body.durationSec() != null ? body.durationSec() : 1.0;
            event.model = body.modelCode() != null && !body.modelCode().isBlank() ? body.modelCode().trim() : "YOLOv8-Edge";

            // 风险等级：若未传入则根据置信度与类型自动推导
            String risk = body.riskCode();
            if (risk == null || risk.isBlank()) {
                risk = event.confidence >= 90.0 ? AiRiskLevels.HIGH : AiRiskLevels.MEDIUM;
            } else if (AiRiskLevels.label(risk) != null) {
                risk = risk.toUpperCase();
            } else {
                risk = AiRiskLevels.fromLabel(risk);
            }
            event.riskCode = risk;

            event.statusCode = AiReviewStatuses.PENDING;
            event.health = "正常";
            event.scene = body.sceneType() != null && !body.sceneType().isBlank()
                    ? body.sceneType().trim() : AiDemoSeeder.sceneOf(type);
            event.boxes = body.boxes() != null ? new ArrayList<>(body.boxes()) : new ArrayList<>();
            event.rule = body.ruleCode() != null && !body.ruleCode().isBlank()
                    ? body.ruleCode().trim() : "作业区安全规范";
            event.relatedPerson = body.relatedPerson() != null && !body.relatedPerson().isBlank()
                    ? body.relatedPerson().trim() : "现场作业人员";
            event.relatedDevice = body.relatedDevice() != null && !body.relatedDevice().isBlank()
                    ? body.relatedDevice().trim() : event.camera;
            event.judgeText = body.judgeText() != null && !body.judgeText().isBlank()
                    ? body.judgeText().trim()
                    : String.format("AI 边缘视觉识别到 %s，置信度 %.1f%%，高于 %.1f%% 判定阈值。",
                    type, event.confidence, event.threshold);

            event.snapshotUrl = com.bproject.safety.common.web.MediaUrlValidator.validateSnapshotUrlOrThrow(
                    body.snapshotUrl());

            OffsetDateTime occurred = body.occurredAt() != null
                    ? body.occurredAt() : OffsetDateTime.now(clock.withZone(ZONE));
            event.occurredAt = occurred;
            event.updatedAt = occurred;
            event.time = occurred.atZoneSameInstant(ZONE).format(HMS);
            event.fresh = Boolean.TRUE;

            // 时间线：检测发现 -> 进入复核队列（显式写入精确 at，避免退化为秒级 HH:mm:ss 反推）
            event.timeline = List.of(
                    AiTimelineNode.of(occurred, event.time, "AI 边缘视觉引擎检测到违规行为：" + type, "done",
                            AiTimelineEventTypes.DETECTED, 1),
                    AiTimelineNode.of(occurred, event.time, "事件已进入人工复核队列", "active",
                            AiTimelineEventTypes.QUEUED, 2)
            );

            repository.save(event);
            notifier.changed("new", event);
            log.info("边端 AI 视觉事件上报成功 id={} type={} camera={}", event.id, type, event.camera);
            return event.id;
        }));

        return eventId == null ? null : get(eventId);
    }

    // ---------- Demo 模拟 ----------

    /** 模拟新 AI 事件 / 低置信度 / 摄像头异常（SIMULATED，默认不生成 Alert）。 */
    @Transactional
    public DemoAiEvent simulate(SimulateRequest body, String idemKey) {
        String kind = body == null || body.kind() == null ? "new" : body.kind();
        String[] createdId = new String[1];
        idempotency.process(idemKey, () -> {
            DemoAiEvent event = switch (kind) {
                case "low-confidence" -> buildLowConfidence();
                case "camera-fault" -> buildCameraFault();
                default -> buildNewEvent();
            };
            repository.save(event);
            notifier.changed("new", event);
            createdId[0] = event.id;
            log.info("模拟 AI 事件 kind={} id={}", kind, event.id);
            return "simulate:" + event.id;
        });
        // 幂等回放时 createdId[0] 为空，回退到该类别的最新一条
        if (createdId[0] == null) {
            createdId[0] = latestSimulatedId(kind);
        }
        return createdId[0] == null ? null : get(createdId[0]);
    }

    private String latestSimulatedId(String kind) {
        return repository.findAll().stream()
                .filter(e -> kind.equals("low-confidence") ? "翻越护栏".equals(e.type) && e.confidence < 70
                        : kind.equals("camera-fault") ? "摄像头异常".equals(e.type)
                        : "CAM-07".equals(e.camera))
                .map(e -> e.id).findFirst().orElse(null);
    }

    private DemoAiEvent buildNewEvent() {
        OffsetDateTime now = OffsetDateTime.now(clock.withZone(ZONE));
        String time = now.format(HMS);
        DemoAiEvent e = baseSim("未佩戴安全帽", "CAM-07", "装卸区 B 球机", "装卸区 B",
                96.2, 1.4, "PPE-Detection-v2.4.1", 85, "高", "正常", now, time);
        e.boxes = List.of(
                new AiBox("person", "PERSON", 97.4, 40, 44, 23, 44, "person"),
                new AiBox("helmet", "NO HELMET", 96.2, 45, 42, 13, 14, "violation"));
        e.rule = "装卸作业区域必须佩戴安全帽";
        e.judgeText = "连续 1.4 秒未检测到安全帽，置信度 96.2%，高于 85% 规则阈值。";
        e.relatedPerson = "现场待确认人员";
        return e;
    }

    private DemoAiEvent buildLowConfidence() {
        OffsetDateTime now = OffsetDateTime.now(clock.withZone(ZONE));
        String time = now.format(HMS);
        DemoAiEvent e = baseSim("翻越护栏", "CAM-05", "铁路线 B 枪机", "铁路装卸线 B",
                61, 0.9, "Fence-Guard-v1.8.2", 85, "中", "正常", now, time);
        e.statusCode = AiReviewStatuses.UNCERTAIN;
        e.boxes = List.of(
                new AiBox("person", "PERSON", 61.0, 55, 26, 21, 42, "person"),
                new AiBox("rail", "FENCE LINE", null, 12, 60, 76, 7, "zone"));
        e.rule = "禁止翻越装卸线安全护栏（阈值 85%）";
        e.judgeText = "动作与翻越模型部分匹配，但置信度仅 61%，低于 85% 阈值，不自动升级为严重告警，转人工复核。";
        e.relatedPerson = "现场待确认人员";
        e.timeline = List.of(
                AiTimelineNode.of(now, time, "AI 检测到疑似翻越护栏", "done", AiTimelineEventTypes.DETECTED, 1),
                AiTimelineNode.of(now, time, "置信度不足，转入人工复核队列", "active", AiTimelineEventTypes.QUEUED, 2));
        return e;
    }

    private DemoAiEvent buildCameraFault() {
        OffsetDateTime now = OffsetDateTime.now(clock.withZone(ZONE));
        String time = now.format(HMS);
        DemoAiEvent e = baseSim("摄像头异常", "CAM-03", "装卸区 A 球机", "装卸区 A",
                0, 0, "Camera-Health-v1.2.0", 0, "中", "画面质量下降", now, time);
        e.relatedDevice = "摄像头 CAM-03";
        e.rule = "画面清晰度低于可用阈值时降级";
        e.judgeText = "检测到画面遮挡 / 清晰度下降，AI 识别能力受限；摄像头异常不代表现场无违规。";
        e.timeline = List.of(
                AiTimelineNode.of(now, time, "摄像头画面质量下降", "done", AiTimelineEventTypes.NOTE, 1),
                AiTimelineNode.of(now, time, "AI 能力受限，等待人工核查", "active", AiTimelineEventTypes.NOTE, 2));
        return e;
    }

    private DemoAiEvent baseSim(String type, String camera, String cameraName, String area,
                                double confidence, double duration, String model, double threshold,
                                String risk, String health, OffsetDateTime now, String time) {
        DemoAiEvent e = new DemoAiEvent();
        e.id = nextAiId();
        e.type = type;
        e.camera = camera;
        e.cameraName = cameraName;
        e.area = area;
        e.confidence = confidence;
        e.durationSec = duration;
        e.model = model;
        e.threshold = threshold;
        e.time = time;
        e.statusCode = AiReviewStatuses.PENDING;
        e.riskCode = AiRiskLevels.fromLabel(risk);
        e.health = health;
        e.scene = AiDemoSeeder.sceneOf(type);
        e.boxes = new ArrayList<>();
        e.relatedPerson = "现场待确认人员";
        e.relatedDevice = "—";
        e.judgeText = "";
        e.timeline = List.of(
                AiTimelineNode.of(now, time, "AI 检测到疑似" + type, "done", AiTimelineEventTypes.DETECTED, 1),
                AiTimelineNode.of(now, time, "事件进入复核队列", "active", AiTimelineEventTypes.QUEUED, 2));
        e.occurredAt = now;
        e.updatedAt = now;
        e.fresh = Boolean.TRUE;
        return e;
    }

    private String nextAiId() {
        return numberGenerator.nextAiEventNumber();
    }

    // ---------- D6: 告警闭环镜像同步 ----------

    /** 关联告警进入 CLOSED 时，把 linked AI 事件同步闭环（幂等：已 CLOSED 的跳过）。 */
    @Override
    public void onAlertClosed(com.bproject.safety.module.alert.model.DemoAlert alert) {
        if (alert == null || alert.id == null || alert.id.isBlank()) {
            return;
        }
        try {
            for (DemoAiEvent event : repository.findByLinkedAlertId(alert.id)) {
                if (AiReviewStatuses.CLOSED.equals(event.statusCode)) {
                    continue;
                }
                event.statusCode = AiReviewStatuses.CLOSED;
                event.processStatus = "已完成";
                appendTimeline(event, "关联告警 " + alert.id + " 已关闭，AI 事件同步闭环",
                        "done", AiTimelineEventTypes.CLOSED);
                repository.save(event);
                notifier.changed("closed", event);
                log.info("AI 事件 {} 随关联告警 {} 关闭同步闭环", event.id, alert.id);
            }
        } catch (Exception ex) {
            // 镜像同步失败不回滚主链（告警关闭是权威事实）；留痕排查
            log.warn("AI 事件关闭镜像同步失败 alert={} err={}", alert.id, ex.getMessage());
        }
    }

    // ---------- 内部辅助 ----------

    /**
     * AI 命令统一入口：load → changer（可能跨聚合写 Alert）→ save AI → 发布事件。
     * Phase B：整个持久化阶段由 {@link LiveEventGate} 缓冲，Alert / AI 全部 save 成功后才统一广播，
     * 避免“alert.new 已推送、AI 事件尚未回写”的半流程广播；未来 JDBC 阶段 gate.flush 即 AFTER_COMMIT 替换点。
     */
    private DemoAiEvent mutate(String id, String idemKey, String op, List<String> allowed,
                               java.util.function.Consumer<DemoAiEvent> changer) {
        return exclusively(id, () -> {
            idempotency.process(idemKey, () -> {
                gate.buffer(() -> {
                    DemoAiEvent event = requireEventForUpdate(id, allowed);
                    changer.accept(event);
                    event.updatedAt = OffsetDateTime.now(clock);
                    repository.save(event);
                    notifier.changed(op, event);
                });
                return op + ":" + id;
            });
            return get(id);
        });
    }

    /**
     * 对同一条事件的“读取 → 校验状态 → 回写”互斥执行（与 AlertService 同一取舍）：
     * 事务内由数据库行锁跨副本互斥，此时不再套进程内锁，避免两种锁交叉等待而数据库检测不到；
     * 进程内锁只留给没有行锁的内存实现。
     */
    private <T> T exclusively(String id, java.util.function.Supplier<T> action) {
        if (repository.supportsRowLock()
                && org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            return action.get();
        }
        return keyedLock.execute(id, action);
    }

    /**
     * 占用事件并校验状态。已关联告警的事件先占告警、再占事件，与告警关闭的加锁顺序一致；
     * 等锁期间才被别人关联上告警的，此时补占告警会颠倒顺序，直接让本次操作刷新后重试。
     */
    private DemoAiEvent requireEventForUpdate(String id, List<String> allowed) {
        String linkedBefore = get(id).linkedAlertId;
        alertService.holdForLinkedChange(linkedBefore);
        DemoAiEvent event = repository.findByIdForUpdate(id)
                .orElseThrow(() -> ApiException.notFound("AI 事件不存在: " + id));
        if (!allowed.contains(event.statusCode)) {
            throw ApiException.conflict("当前状态不允许执行该操作（当前状态："
                    + AiReviewStatuses.label(event.statusCode) + "）");
        }
        if (!java.util.Objects.equals(linkedBefore, event.linkedAlertId)) {
            throw ApiException.conflict("该事件刚被其他人处理，请刷新后重试（当前状态："
                    + AiReviewStatuses.label(event.statusCode) + "）");
        }
        return event;
    }

    private void appendTimeline(DemoAiEvent event, String text, String state) {
        appendTimeline(event, text, state, AiTimelineEventTypes.NOTE);
    }

    private void appendTimeline(DemoAiEvent event, String text, String state, String eventType) {
        List<AiTimelineNode> nodes = new ArrayList<>(event.timeline);
        nodes.replaceAll(n -> "active".equals(n.state())
                ? new AiTimelineNode(n.time(), n.text(), "done",
                        n.eventType(), n.sequenceNo(), n.at()) : n);
        OffsetDateTime now = OffsetDateTime.now(clock.withZone(ZONE));
        String hms = now.format(HMS);
        int sequenceNo = nodes.stream()
                .mapToInt(n -> n.sequenceNo() == null ? 0 : n.sequenceNo()).max().orElse(0) + 1;
        nodes.add(new AiTimelineNode(hms, text, state, eventType, sequenceNo, now));
        event.timeline = List.copyOf(nodes);
    }

    /** AI 事件 → Alert 新建草稿（AI 风险等级 / 类型映射到统一告警口径）。 */
    private AlertService.NewAlertFromAi toAlertDraft(DemoAiEvent e) {
        return toAlertDraft(e, null);
    }

    /** AI 事件 → Alert 新建草稿；匹配到运行时规则时把规则编号/版本写入 Alert。 */
    private AlertService.NewAlertFromAi toAlertDraft(DemoAiEvent e,
            com.bproject.safety.module.rule.service.RuleRuntimeService.MatchedRule matchedRule) {
        Map<String, String[]> titleMap = Map.of(
                "未佩戴安全帽", new String[]{"作业人员未佩戴安全帽（AI 复核确认）", "未佩戴安全帽"},
                "未穿反光衣", new String[]{"作业人员未穿反光衣（AI 复核确认）", "未穿反光衣"},
                "翻越护栏", new String[]{"人员翻越安全护栏（AI 复核确认）", "翻越护栏"},
                "闯入危险区域", new String[]{"人员闯入危险区域（AI 复核确认）", "危险区域闯入"},
                "人员滞留", new String[]{"人员长时间滞留作业区域（AI 复核确认）", "人员滞留"},
                "摄像头异常", new String[]{"摄像头画面质量下降（AI 复核确认）", "视频设备异常"});
        String[] naming = titleMap.getOrDefault(e.type, new String[]{e.type + "（AI 复核确认）", e.type});
        String alertRiskCode = mapAlertRiskCode(e);
        String target = e.relatedPerson != null && !"—".equals(e.relatedPerson) ? e.relatedPerson : e.camera;
        List<DetectionBox> boxes = e.boxes.stream()
                .map(b -> new DetectionBox(b.id(), b.label(), b.score() == null ? 0.0 : b.score(),
                        (int) b.x(), (int) b.y(), (int) b.w(), (int) b.h(), b.tone()))
                .toList();
        AiEvidence evidence = AiEvidence.of(e.scene, boxes, e.confidence, e.model, e.camera, e.time,
                e.snapshotUrl);
        int duration = (int) Math.round(e.durationSec);
        return new AlertService.NewAlertFromAi(e.id, naming[0], naming[1], alertRiskCode, e.area, target,
                duration,
                matchedRule != null ? matchedRule.code() : null,
                matchedRule != null ? matchedRule.version() : null,
                e.model, null, evidence);
    }

    /** AI 事件类型 → Alert 四级风险 code：闯入/翻越/未戴帽为严重，滞留为预警，其余一般。 */
    private String mapAlertRiskCode(DemoAiEvent e) {
        return switch (e.type) {
            case "闯入危险区域", "翻越护栏", "未佩戴安全帽" -> RiskLevels.SEVERE;
            case "人员滞留" -> RiskLevels.WARNING;
            default -> RiskLevels.NORMAL;
        };
    }

    // ---------- 边端视觉服务代理与控制 ----------

    /** 查询边缘 AI 视觉服务运行状态与推流状态。 */
    public Map<String, Object> getEdgeStatus(String edgeUrl) {
        String base = (edgeUrl != null && !edgeUrl.isBlank()) ? edgeUrl : "http://127.0.0.1:18090";
        String url = base + "/health";
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofMillis(1500))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                Map<String, Object> json = objectMapper.readValue(res.body(), new TypeReference<Map<String, Object>>() {});
                boolean streamRunning = false;
                try {
                    HttpRequest sReq = HttpRequest.newBuilder()
                            .uri(URI.create(base + "/api/v1/stream/status"))
                            .timeout(Duration.ofMillis(1000))
                            .GET()
                            .build();
                    HttpResponse<String> sRes = httpClient.send(sReq, HttpResponse.BodyHandlers.ofString());
                    if (sRes.statusCode() == 200) {
                        Map<String, Object> sJson = objectMapper.readValue(sRes.body(), new TypeReference<Map<String, Object>>() {});
                        if (Boolean.TRUE.equals(sJson.get("running"))) {
                            streamRunning = true;
                        }
                    }
                } catch (Exception ignored) {
                }
                return Map.of(
                        "online", true,
                        "service", json.getOrDefault("service", "scs-edge-ai"),
                        "streamRunning", streamRunning,
                        "detail", json
                );
            }
        } catch (Exception e) {
            log.debug("Edge AI service unreachable at {}: {}", url, e.getMessage());
        }
        return Map.of(
                "online", false,
                "service", "scs-edge-ai",
                "streamRunning", false,
                "message", "Edge AI 服务未就绪或未启动"
        );
    }

    /** 触发边缘 AI 视觉推理（调用 Python 端点运行真实检测并自动上报落库，支持平滑降级）。 */
    public Map<String, Object> triggerEdge(String edgeUrl, TriggerEdgeRequest body, String idemKey) {
        String base = (edgeUrl != null && !edgeUrl.isBlank()) ? edgeUrl : "http://127.0.0.1:18090";
        String scenario = (body != null && body.scenario() != null) ? body.scenario() : "no_helmet";
        String cameraCode = (body != null && body.cameraCode() != null) ? body.cameraCode() : "CAM-01";
        String personName = (body != null && body.personName() != null) ? body.personName() : "张伟";

        try {
            Map<String, Object> payload = Map.of(
                    "scenario", scenario,
                    "camera_code", cameraCode,
                    "person_name", personName
            );
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/api/v1/simulate/trigger"))
                    .timeout(Duration.ofSeconds(6))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<Map<String, Object>>() {});
            }
        } catch (Exception e) {
            log.warn("Edge AI trigger failed, falling back to simulated event: {}", e.getMessage());
        }

        // 自动平滑降级：服务未启动时使用内部模拟器，保证系统可用性
        DemoAiEvent simulated = simulate(new SimulateRequest("new"), idemKey);
        return Map.of(
                "status", "ok",
                "fallback", true,
                "event_id", simulated.id,
                "detail", "边缘 AI 服务连接失败，已自动降级为内置模拟事件"
        );
    }

    /** 控制边缘 AI 视频巡检连续推流 (start/stop)。 */
    public Map<String, Object> controlEdgeStream(String edgeUrl, String action, Integer intervalSec) {
        String base = (edgeUrl != null && !edgeUrl.isBlank()) ? edgeUrl : "http://127.0.0.1:18090";
        int interval = (intervalSec != null && intervalSec > 0) ? intervalSec : 5;
        String act = "start".equalsIgnoreCase(action) ? "start" : "stop";

        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/api/v1/stream/" + act + (act.equals("start") ? "?interval_sec=" + interval : "")))
                    .timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                return objectMapper.readValue(res.body(), new TypeReference<Map<String, Object>>() {});
            }
        } catch (Exception e) {
            log.warn("Edge AI stream control failed: {}", e.getMessage());
        }
        return Map.of("status", "error", "running", false, "message", "边缘 AI 推流控制失败");
    }

    /**
     * 复查-2.5：兜底幂等键的载荷摘要。旧实现按 10 秒时间桶——同摄像头同类型的第二条
     * 真实上报会被静默去重丢弃；改为对完整载荷取哈希，同载荷重试仍收敛为一次建单，
     * 不同内容各自成立。
     */
    private String payloadDigest(AiIngestRequest body) {
        try {
            byte[] bytes = objectMapper.writeValueAsBytes(body);
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            return String.valueOf(java.util.Objects.hashCode(body));
        }
    }

    /** 获取边缘抓拍图片字节流（代理转发至 edge-ai /snapshots/ 静态端点）。 */
    public ResponseEntity<byte[]> getSnapshot(String edgeUrl, String filename) {
        if(com.bproject.safety.config.ScsCentralScope.current()!=null&&(centralReferences==null||!centralReferences.snapshotVisible(filename)))
            return ResponseEntity.notFound().build();
        if (filename == null || filename.isBlank() || filename.contains("..") || filename.contains("/")
                || filename.contains("\\") || filename.contains(":")) {
            // 复查-6.4：冒号拦截 Windows 盘符相对路径（C:x）逃逸
            return ResponseEntity.badRequest().build();
        }
        String base = (edgeUrl != null && !edgeUrl.isBlank()) ? edgeUrl : "http://127.0.0.1:18090";
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/snapshots/" + filename))
                    .timeout(Duration.ofSeconds(4))
                    .GET()
                    .build();
            HttpResponse<byte[]> res = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() == 200) {
                return ResponseEntity.ok()
                        .contentType(MediaType.IMAGE_JPEG)
                        .cacheControl(CacheControl.maxAge(Duration.ofHours(1)))
                        .body(res.body());
            }
        } catch (Exception e) {
            log.debug("Proxy snapshot {} from {} failed: {}", filename, base, e.getMessage());
        }

        // 尝试从本地路径加载（开发环境本地支持）
        try {
            java.nio.file.Path localPath = java.nio.file.Paths.get("storage/temp/snapshots", filename);
            if (java.nio.file.Files.exists(localPath)) {
                byte[] bytes = java.nio.file.Files.readAllBytes(localPath);
                return ResponseEntity.ok()
                        .contentType(MediaType.IMAGE_JPEG)
                        .body(bytes);
            }
        } catch (Exception ignored) {
        }

        return ResponseEntity.notFound().build();
    }

    /**
     * 审计操作人：请求体显式指定优先；否则取当前会话主体（真实登录人）；
     * 无请求上下文（定时任务 / 测试 / Demo）才回落到演示用户。
     */
    private String pick(String explicit) {
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        return com.bproject.safety.config.ScsRequestActor.displayName()
                .or(() -> Optional.ofNullable(demoUser).map(DemoUserProperties::name))
                .orElse("李娜");
    }

    private String nowHms() {
        return OffsetDateTime.now(clock.withZone(ZONE)).format(HMS);
    }
}
