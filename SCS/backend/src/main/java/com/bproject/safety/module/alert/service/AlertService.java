package com.bproject.safety.module.alert.service;

import com.bproject.iam.context.ScopeTriple;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.idempotency.IdempotencyService;
import com.bproject.safety.module.alert.dto.AlertRequests.AssignRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.ConfirmRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.EscalateRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.LinkageRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.ReviewRejectRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.ReviewRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.StartRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.TakeoverRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.TreatmentRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.TransferRequest;
import com.bproject.safety.module.alert.model.AlertPageResult;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertEvidence.PersonnelEvidence;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.LinkageStep;
import com.bproject.safety.module.alert.model.MobileStages;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.model.TimelineEvent;
import com.bproject.safety.module.alert.model.AlertTimelineEventTypes;
import com.bproject.safety.module.alert.model.TreatmentRecord;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.repository.AlertQuery;
import com.bproject.safety.module.alert.repository.AlertScopeSummary;
import java.util.Map;
import com.bproject.safety.module.alert.seed.AlertDemoSeeder;
import com.bproject.safety.support.concurrency.KeyedLock;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData.DemoUser;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 告警中心业务服务（Backend Demo）：状态流转、时间线追加、SLA 计算、指标聚合、幂等包装。
 *
 * <p>落库前语义收口：内部状态 / 风险判断一律使用机器 code（{@link AlertStatuses} /
 * {@link RiskLevels}），中文仅作为响应展示标签由模型 getter 派生；派单责任人以 USR-xxx code
 * 为权威关联、姓名为快照；时间线节点携带 eventType / sequenceNo。</p>
 *
 * <p>主链路：PENDING_CONFIRM →(confirm) PENDING_ASSIGNMENT →(assign) PENDING_PROCESS
 * →(start) PROCESSING →(treatment) PENDING_REVIEW →(review) CLOSED；非法流转抛 409。</p>
 */
@Service
public class AlertService {

    private static final Logger log = LoggerFactory.getLogger(AlertService.class);
    /** 性能计时日志（P03 告警推送起点）：记录告警生成与落库时刻的毫秒时间戳。 */
    private static final Logger perfLog = LoggerFactory.getLogger("PERF");
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final String STATE_MSG = "当前状态不允许执行该操作";
    private static final String UNASSIGNED = "待分配";

    private final AlertRepository repository;
    private final IdempotencyService idempotency;
    private final DemoUserProperties demoUser;
    private final DemoMasterData masterData;
    private final Clock clock;
    private final AlertChangeNotifier notifier;
    private final AlertNumberGenerator numberGenerator;
    private final TransactionTemplate transactionTemplate;
    private final KeyedLock keyedLock;
    @Autowired(required = false)
    private SimulatedAlarmLight simulatedAlarmLight;
    @Autowired(required = false)
    private com.bproject.safety.module.platform.SysTaskEventReporter taskEventReporter;
    @Autowired
    private AlertPhotoStore photoStore;
    /** 未注入时按“模拟关闭”处理。 */
    @Autowired(required = false)
    private com.bproject.safety.support.demo.DemoFeatureGuard demoGuard;
    /** 复查-D6：告警闭环监听器（AI 事件镜像同步等）；ObjectProvider 惰性解析避免构造期循环依赖。 */
    private final org.springframework.beans.factory.ObjectProvider<AlertClosureListener> closureListeners;

    /** 兼容历史测试直连的 9 参构造（无闭环监听器）。 */
    public AlertService(AlertRepository repository, IdempotencyService idempotency,
                        DemoUserProperties demoUser, DemoMasterData masterData, Clock clock,
                        AlertChangeNotifier notifier, AlertNumberGenerator numberGenerator,
                        @Nullable PlatformTransactionManager transactionManager,
                        @Nullable KeyedLock keyedLock) {
        this(repository, idempotency, demoUser, masterData, clock, notifier, numberGenerator,
                transactionManager, keyedLock, null);
    }

    /** 复查-D6：全参构造（Spring 使用，注入闭环监听器）。 */
    @Autowired
    public AlertService(AlertRepository repository, IdempotencyService idempotency,
                        DemoUserProperties demoUser, DemoMasterData masterData, Clock clock,
                        AlertChangeNotifier notifier, AlertNumberGenerator numberGenerator,
                        @Nullable PlatformTransactionManager transactionManager,
                        @Nullable KeyedLock keyedLock,
                        @Nullable org.springframework.beans.factory.ObjectProvider<AlertClosureListener> closureListeners) {
        this.repository = repository;
        this.idempotency = idempotency;
        this.demoUser = demoUser;
        this.masterData = masterData;
        this.clock = clock;
        this.notifier = notifier == null ? AlertChangeNotifier.NOOP : notifier;
        this.numberGenerator = numberGenerator;
        this.transactionTemplate = transactionManager != null ? new TransactionTemplate(transactionManager) : null;
        this.keyedLock = keyedLock != null ? keyedLock : new KeyedLock();
        this.closureListeners = closureListeners;
    }

    /** 兼容历史测试直接初始化的 7 参数构造函数 */
    public AlertService(AlertRepository repository, IdempotencyService idempotency,
                        DemoUserProperties demoUser, DemoMasterData masterData, Clock clock,
                        AlertChangeNotifier notifier, AlertNumberGenerator numberGenerator) {
        this(repository, idempotency, demoUser, masterData, clock, notifier, numberGenerator, null, null);
    }

    private <T> T executeInTransaction(Supplier<T> action) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    /**
     * 对同一条告警的“读取 → 校验状态 → 回写”互斥执行。
     *
     * <p>数据库实现靠行锁跨副本互斥，此时不能再套进程内锁：外层事务可能已持有行锁（如 AI 派单在一个事务里
     * 先确认再派单），两种锁交叉等待时数据库检测不到死锁。进程内锁只留给没有行锁的内存实现。</p>
     */
    private <T> T exclusively(String alertId, Supplier<T> action) {
        if (transactionTemplate != null && repository.supportsRowLock()) {
            return executeInTransaction(action);
        }
        return keyedLock.execute(alertId, () -> executeInTransaction(action));
    }

    /**
     * 供关联方（AI 事件）在自己的事务里先占住告警行。告警关闭是“先告警、后 AI 事件”，
     * AI 侧若反过来先占事件再改告警，两边会互相等死；因此改动已关联的事件前先调用本方法。
     */
    public void holdForLinkedChange(String id) {
        if (id != null && !id.isBlank()) {
            repository.findByIdForUpdate(id);
        }
    }

    // ---------- 查询 ----------

    public AlertPageResult page(AlertQuery query) {
        AlertPageResult result = repository.page(query);
        result.list().forEach(this::refreshSla);
        return result;
    }

    public DemoAlert get(String id) {
        DemoAlert alert = requireAlert(id);
        refreshSla(alert);
        return alert;
    }

    /** 顶部统计（压测打磨：两个 GROUP BY 计数组合，替代全量加载后内存计数——6 万行 444ms → 毫秒级）。 */
    public AlertMetrics metrics() {
        Map<String, Long> byStatus = repository.countByStatus();
        long total = byStatus.values().stream().mapToLong(Long::longValue).sum();
        long pending = byStatus.getOrDefault(AlertStatuses.PENDING_CONFIRM, 0L);
        long active = AlertStatuses.ACTIVE.stream().mapToLong(s -> byStatus.getOrDefault(s, 0L)).sum();
        long closed = byStatus.getOrDefault(AlertStatuses.CLOSED, 0L);
        Map<String, Long> byRiskOpen = repository.countOpenByRisk();
        long severe = byRiskOpen.getOrDefault(RiskLevels.SEVERE, 0L);
        long urgent = byRiskOpen.getOrDefault(RiskLevels.URGENT, 0L);
        return new AlertMetrics((int) total, (int) pending, (int) active, (int) severe, (int) urgent, (int) closed);
    }

    // ---------- 写操作 ----------

    /** 复查-D4：并发双建去重兜底——重复告警转 CANCELLED（状态流转，兼容防删护栏）。 */
    @Transactional
    public DemoAlert cancelDuplicateAlert(String id, String reason) {
        return mutate(id, null, "cancel-duplicate",
                List.of(AlertStatuses.PENDING_CONFIRM, AlertStatuses.CONFIRMED, AlertStatuses.PENDING_ASSIGNMENT,
                        AlertStatuses.PENDING_PROCESS, AlertStatuses.PROCESSING, AlertStatuses.PENDING_REVIEW),
                alert -> {
                    alert.statusCode = AlertStatuses.CANCELLED;
                    alert.mobileStage = null;
                    alert.slaDeadline = null;
                    alert.slaRemainingSec = null;
                    alert.closedAt = OffsetDateTime.now(clock);
                    addEvent(alert, AlertTimelineEventTypes.CLOSED, "done",
                            "重复告警已取消：" + (reason == null ? "并发去重" : reason));
                    return alert;
                });
    }

    /** 确认事件：待确认（兼容已确认）→ 待派单。 */
    @Transactional
    public DemoAlert confirm(String id, ConfirmRequest req, String idemKey) {
        long startNs = System.nanoTime();
        String operator = pickOperator(req == null ? null : req.operator());
        java.util.concurrent.atomic.AtomicBoolean executed = new java.util.concurrent.atomic.AtomicBoolean(false);
        DemoAlert result = mutate(id, idemKey, "confirm",
                List.of(AlertStatuses.PENDING_CONFIRM, AlertStatuses.CONFIRMED), alert -> {
                    // 复查-1.3：兼容"重复确认"只前推状态，不重写确认人/不追加第二条 CONFIRMED 时间线
                    boolean firstConfirm = AlertStatuses.PENDING_CONFIRM.equals(alert.statusCode);
                    alert.statusCode = AlertStatuses.PENDING_ASSIGNMENT;
                    if (firstConfirm) {
                        OffsetDateTime confirmedNow = OffsetDateTime.now(clock);
                        alert.confirmUser = operator;
                        alert.confirmedAt = confirmedNow;
                        alert.confirmTime = confirmedNow.format(HMS);
                        addEvent(alert, AlertTimelineEventTypes.CONFIRMED, "active",
                                operator + " 确认事件，等待派单");
                    }
                    executed.set(true);
                    return alert;
                });
        if (executed.get()) {
            reportTaskEvent(result, com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_BIZ_STEP,
                    "ALERT_CONFIRM", operator, operator + " 确认安全告警，等待派单",
                    elapsedMs(startNs), Map.of("operatorConfirm", true));
        }
        return result;
    }

    /** 派单：待派单 → 待处理，写入责任人 code / 姓名快照、优先级与 SLA 截止时间。 */
    @Transactional
    public DemoAlert assign(String id, AssignRequest req, String idemKey) {
        long startNs = System.nanoTime();
        java.util.concurrent.atomic.AtomicBoolean executed = new java.util.concurrent.atomic.AtomicBoolean(false);
        DemoAlert result = mutate(id, idemKey, "assign", List.of(AlertStatuses.PENDING_ASSIGNMENT), alert -> {
            DemoUser user = resolveAssignee(
                    req == null ? null : req.assigneeId(),
                    req == null ? null : firstNonBlank(req.assignee(), req.assigneeName()));
            if (user == null) {
                throw ApiException.unprocessable("派单必须指定有效责任人（userId 或唯一姓名）");
            }
            String priority = firstNonBlank(req == null ? null : req.priority(), "普通");
            int limitMin = req != null && req.limitMin() != null ? req.limitMin()
                    : req != null && req.slaLimitMin() != null ? req.slaLimitMin()
                    : alert.slaLimitMin != null ? alert.slaLimitMin : 15;
            // 复查-1.4 & P2-04：非正数或超上界（43200 分钟 = 30 天）会导致立即超时或年份溢出，拒绝
            if (limitMin <= 0 || limitMin > 43_200) {
                throw ApiException.unprocessable("SLA 时限必须在 1 ~ 43200 分钟之间: " + limitMin);
            }
            alert.assigneeUserCode = user.id();
            alert.assignee = user.name();
            alert.priority = priority;
            alert.slaLimitMin = limitMin;
            OffsetDateTime now = OffsetDateTime.now(clock);
            alert.slaDeadline = now.plusMinutes(limitMin);
            alert.slaRemainingSec = (long) limitMin * 60;
            alert.statusCode = AlertStatuses.PENDING_PROCESS;
            alert.mobileStage = MobileStages.PENDING;
            String note = req != null && req.note() != null && !req.note().isBlank()
                    ? "，备注：" + req.note() : "";
            addEvent(alert, AlertTimelineEventTypes.ASSIGNED, "active",
                    "事件已派发给" + user.name() + "（" + priority + "优先级，时限" + limitMin + "分钟）" + note);
            executed.set(true);
            return alert;
        });
        if (executed.get()) {
            String assigneeCode = result.assigneeUserCode == null ? "" : result.assigneeUserCode;
            reportTaskEvent(result, com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_BIZ_STEP,
                    "ALERT_ASSIGN", null, "告警已派发给 " + result.assignee + "（时限 " + result.slaLimitMin + " 分钟）",
                    elapsedMs(startNs), Map.of("assigneeCode", assigneeCode,
                            "slaLimitMin", result.slaLimitMin == null ? 0 : result.slaLimitMin));
        }
        return result;
    }

    /** 接单 / 开始处理：待处理 → 处理中。 */
    @Transactional
    public DemoAlert start(String id, StartRequest req, String idemKey) {
        long startNs = System.nanoTime();
        String explicit = req == null ? null : firstNonBlank(req.handler(), req.operator());
        java.util.concurrent.atomic.AtomicBoolean executed = new java.util.concurrent.atomic.AtomicBoolean(false);
        DemoAlert result = mutate(id, idemKey, "start", List.of(AlertStatuses.PENDING_PROCESS), alert -> {
            alert.statusCode = AlertStatuses.PROCESSING;
            alert.acceptTime = nowHms();
            alert.mobileStage = MobileStages.PROCESSING;
            String handler = pickOperator(explicit);
            addEvent(alert, AlertTimelineEventTypes.STARTED, "active", handler + " 接单，开始现场处置");
            executed.set(true);
            return alert;
        });
        if (executed.get()) {
            String handler = pickOperator(explicit);
            reportTaskEvent(result, com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_BIZ_STEP,
                    "ALERT_START", handler, handler + " 接单，开始现场处置", elapsedMs(startNs), Map.of());
        }
        return result;
    }

    /** 移动端接单：主状态保持待处理，仅推进 mobileStage 至 ACCEPTED。 */
    @Transactional
    public DemoAlert mobileAccept(String id, StartRequest req, String idemKey) {
        String operator = pickOperator(req == null ? null : firstNonBlank(req.handler(), req.operator()));
        return mutate(id, idemKey, "accept", List.of(AlertStatuses.PENDING_PROCESS), alert -> {
            if (alert.mobileStage != null && !MobileStages.PENDING.equals(alert.mobileStage)) {
                throw ApiException.conflict(STATE_MSG + "（当前移动端阶段：" + alert.mobileStage + "）");
            }
            alert.mobileStage = MobileStages.ACCEPTED;
            alert.acceptedAt = OffsetDateTime.now(clock);
            addEvent(alert, AlertTimelineEventTypes.ACCEPTED, "active", operator + " 已移动端接单，正在赶赴现场");
            return alert;
        });
    }

    /** 移动端确认到场：mobileStage ACCEPTED → ARRIVED，主状态保持待处理。 */
    @Transactional
    public DemoAlert mobileArrive(String id, StartRequest req, String idemKey) {
        String operator = pickOperator(req == null ? null : firstNonBlank(req.handler(), req.operator()));
        return mutate(id, idemKey, "arrive", List.of(AlertStatuses.PENDING_PROCESS), alert -> {
            if (!MobileStages.ACCEPTED.equals(alert.mobileStage)) {
                throw ApiException.conflict(STATE_MSG + "（需先移动端接单）");
            }
            alert.mobileStage = MobileStages.ARRIVED;
            alert.arrivedAt = OffsetDateTime.now(clock);
            addEvent(alert, AlertTimelineEventTypes.ARRIVED, "active", operator + " 已到达现场");
            return alert;
        });
    }

    /** 提交处置结果：处理中 → 待复核（严重/紧急事件必须再经 review 才能关闭）。 */
    @Transactional
    public DemoAlert treatment(String id, TreatmentRequest req, String idemKey) {
        if (req == null || req.measures() == null || req.measures().isEmpty()) {
            throw ApiException.unprocessable("处置措施不能为空");
        }
        long startNs = System.nanoTime();
        java.util.concurrent.atomic.AtomicBoolean executed = new java.util.concurrent.atomic.AtomicBoolean(false);
        DemoAlert result = mutate(id, idemKey, "treatment", List.of(AlertStatuses.PROCESSING), alert -> {
            // 处置人以实际提交的登录主体为准；无会话主体时才回落责任人
            String handler = firstNonBlank(
                    com.bproject.safety.config.ScsRequestActor.displayName().orElse(null),
                    alert.assignee, demoUser.name());
            var submittedPhotos = req.photoIds() == null ? List.<com.bproject.safety.module.alert.model.AlertPhoto>of()
                    : photoStore.resolve(req.photoIds(), id);
            if (!submittedPhotos.isEmpty()) {
                photoStore.bindToAlert(submittedPhotos.stream()
                        .map(com.bproject.safety.module.alert.model.AlertPhoto::id)
                        .toList(), id);
            }
            var photos = new java.util.LinkedHashSet<com.bproject.safety.module.alert.model.AlertPhoto>();
            if (alert.treatment != null) photos.addAll(alert.treatment.photos());
            photos.addAll(submittedPhotos);
            OffsetDateTime submittedNow = OffsetDateTime.now(clock);
            TreatmentRecord record = new TreatmentRecord(
                    List.copyOf(req.measures()),
                    treatmentResult(req),
                    // 没有附件就如实留空，不生成占位附件名
                    req.photoIds() == null ? firstNonBlank(req.attachment(), req.evidence()) : req.attachment(),
                    req.note(), submittedNow.format(HMS), handler, List.copyOf(photos), submittedNow);
            alert.treatment = record;
            alert.statusCode = AlertStatuses.PENDING_REVIEW;
            boolean highRisk = RiskLevels.isHigh(alert.riskCode);
            addEvent(alert, AlertTimelineEventTypes.TREATMENT_SUBMITTED, "active",
                    "提交处置结果：" + String.join("、", req.measures())
                            + "，" + (highRisk ? "等待管理复核" : "等待复核"));
            executed.set(true);
            return alert;
        });
        if (executed.get()) {
            reportTaskEvent(result, com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_BIZ_STEP,
                    "ALERT_TREATMENT", result.treatment.handler(),
                    "提交告警处置结果：" + String.join("、", req.measures()),
                    elapsedMs(startNs), Map.of("measures", List.copyOf(req.measures()),
                            "result", treatmentResult(req)));
        }
        return result;
    }

    private static String treatmentResult(TreatmentRequest req) {
        return firstNonBlank(req.result(), Boolean.FALSE.equals(req.riskResolved()) ? "仍需观察" : "风险已解除");
    }

    /** 复核通过并关闭：待复核 → 已关闭。 */
    @Transactional
    public DemoAlert review(String id, ReviewRequest req, String idemKey) {
        long startNs = System.nanoTime();
        String reviewer = pickOperator(req == null ? null : firstNonBlank(req.reviewer(), req.operator()));
        java.util.concurrent.atomic.AtomicBoolean executed = new java.util.concurrent.atomic.AtomicBoolean(false);
        DemoAlert closed = mutate(id, idemKey, "review", List.of(AlertStatuses.PENDING_REVIEW), alert -> {
            alert.statusCode = AlertStatuses.CLOSED;
            // 复查-1.2：关闭后移动端工作流缓存不再有意义，清空防残留显示"处理中"
            alert.mobileStage = null;
            // 复查-D2：闭环事实时间戳（处置时长可由 closedAt - occurredAt 派生）
            alert.closedAt = OffsetDateTime.now(clock);
            alert.reviewUser = reviewer;
            alert.reviewTime = nowHms();
            alert.reviewNote = req == null ? null : firstNonBlank(req.note(), req.reviewNote());
            alert.slaDeadline = null;
            alert.slaRemainingSec = null;
            addEvent(alert, AlertTimelineEventTypes.CLOSED, "done", "复核完成，事件关闭");
            executed.set(true);
            return alert;
        });
        if (executed.get()) {
            boolean interlockAlert = isInterlockAlert(closed);
            String actionCode = interlockAlert ? "INTERLOCK_MANUAL_CONFIRM" : "ALERT_REVIEW_CLOSE";
            String summary = interlockAlert
                    ? reviewer + " 完成联锁异常人工复核确认并归档（★1.3.1/★2.5.2）"
                    : reviewer + " 复核通过并归档安全告警";
            reportTaskEvent(closed, com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_BIZ_STEP,
                    actionCode, reviewer, summary, elapsedMs(startNs),
                    Map.of("operatorConfirm", true, "interlockAlert", interlockAlert));
        }
        fireClosed(closed);
        return closed;
    }

    /** 人员位置风险复核解除时同步关闭关联的未关闭越界/靠近告警。 */
    @Transactional
    public DemoAlert closeByPersonnelZoneReview(String id, String reviewer, String note) {
        long startNs = System.nanoTime();
        String resolvedReviewer = pickOperator(reviewer);
        List<String> openStatuses = List.of(
                AlertStatuses.PENDING_CONFIRM, AlertStatuses.CONFIRMED, AlertStatuses.PENDING_ASSIGNMENT,
                AlertStatuses.PENDING_PROCESS, AlertStatuses.PROCESSING, AlertStatuses.PENDING_REVIEW,
                AlertStatuses.ESCALATED);
        DemoAlert closed = mutate(id, null, "review", openStatuses, alert -> {
            alert.statusCode = AlertStatuses.CLOSED;
            alert.mobileStage = null;
            alert.closedAt = OffsetDateTime.now(clock);
            alert.reviewUser = resolvedReviewer;
            alert.reviewTime = nowHms();
            alert.reviewNote = firstNonBlank(note, "人员位置风险复核解除");
            alert.slaDeadline = null;
            alert.slaRemainingSec = null;
            String detail = note != null && !note.isBlank()
                    ? resolvedReviewer + " 复核解除人员位置风险（" + note + "），关联告警同步关闭"
                    : resolvedReviewer + " 复核解除人员位置风险，关联告警同步关闭";
            addEvent(alert, AlertTimelineEventTypes.CLOSED, "done", detail);
            return alert;
        });
        reportTaskEvent(closed, com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_BIZ_STEP,
                "ALERT_REVIEW_CLOSE", resolvedReviewer,
                resolvedReviewer + " 复核解除人员位置风险并归档告警",
                elapsedMs(startNs), Map.of("operatorConfirm", true));
        fireClosed(closed);
        return closed;
    }

    /** 复查-D6：闭环监听器逐个通知（惰性解析）；单监听器异常不影响主链。 */
    private void fireClosed(DemoAlert alert) {
        if (closureListeners == null) {
            return;
        }
        closureListeners.orderedStream().forEach(listener -> {
            try {
                listener.onAlertClosed(alert);
            } catch (RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger(AlertService.class)
                        .warn("告警闭环监听器执行失败 alert={} listener={} err={}",
                                alert.id, listener.getClass().getSimpleName(), ex.getMessage());
            }
        });
    }

    /** 复核驳回：待复核 → 处理中。 */
    @Transactional
    public DemoAlert reviewReject(String id, ReviewRejectRequest req, String idemKey) {
        long startNs = System.nanoTime();
        String reason = req != null && req.reason() != null ? req.reason() : "处置不充分";
        java.util.concurrent.atomic.AtomicBoolean executed = new java.util.concurrent.atomic.AtomicBoolean(false);
        DemoAlert result = mutate(id, idemKey, "review-reject", List.of(AlertStatuses.PENDING_REVIEW), alert -> {
            alert.statusCode = AlertStatuses.PROCESSING;
            int limitMin = alert.slaLimitMin != null && alert.slaLimitMin > 0 ? alert.slaLimitMin : 15;
            alert.slaLimitMin = limitMin;
            OffsetDateTime now = OffsetDateTime.now(clock);
            alert.slaDeadline = now.plusMinutes(limitMin);
            alert.slaRemainingSec = (long) limitMin * 60;
            addEvent(alert, AlertTimelineEventTypes.REVIEW_REJECTED, "active",
                    "复核驳回：" + reason + "，继续现场处置");
            executed.set(true);
            return alert;
        });
        if (executed.get()) {
            reportTaskEvent(result, com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_EXCEPTION,
                    "ALERT_REVIEW_REJECT", null, "复核驳回：" + reason,
                    elapsedMs(startNs), Map.of("reason", reason));
        }
        return result;
    }

    /** 转派：状态不变，更换责任人 code / 姓名快照并记录时间线。 */
    @Transactional
    public DemoAlert transfer(String id, TransferRequest req, String idemKey) {
        return mutate(id, idemKey, "transfer",
                List.of(AlertStatuses.PENDING_ASSIGNMENT, AlertStatuses.PENDING_PROCESS,
                        AlertStatuses.PROCESSING, AlertStatuses.PENDING_REVIEW), alert -> {
                    DemoUser user = resolveAssignee(
                            req == null ? null : req.assigneeId(),
                            req == null ? null : req.assignee());
                    if (user == null) {
                        throw ApiException.unprocessable("转派必须指定有效责任人（userId 或唯一姓名）");
                    }
                    String oldName = alert.assignee;
                    alert.assigneeUserCode = user.id();
                    alert.assignee = user.name();
                    String note = req != null && req.note() != null && !req.note().isBlank()
                            ? "：" + req.note() : "";
                    addEvent(alert, AlertTimelineEventTypes.TRANSFERRED, "done",
                            "事件由" + oldName + "转派给" + user.name() + note);
                    return alert;
                });
    }

    /** 事件升级：记录原等级 code、更新风险等级（状态不变）。 */
    @Transactional
    public DemoAlert escalate(String id, EscalateRequest req, String idemKey) {
        return mutate(id, idemKey, "escalate", List.of(
                        AlertStatuses.PENDING_CONFIRM, AlertStatuses.CONFIRMED, AlertStatuses.PENDING_ASSIGNMENT,
                        AlertStatuses.PENDING_PROCESS, AlertStatuses.PROCESSING, AlertStatuses.PENDING_REVIEW,
                        AlertStatuses.ESCALATED), alert -> {
                    String oldCode = alert.riskCode;
                    String rawLevel = req != null ? req.level() : null;
                    String target;
                    if (rawLevel != null && !rawLevel.isBlank()) {
                        target = RiskLevels.normalize(rawLevel);
                        if (target == null || !RiskLevels.isValid(target)) {
                            throw ApiException.unprocessable("非法风险等级: " + rawLevel);
                        }
                    } else {
                        target = RiskLevels.URGENT;
                    }
                    // 复查-1.1：严格升级校验（rank 比较），杜绝 SEVERE→WARNING 以"升级"名义降级
                    if (RiskLevels.rank(target) <= RiskLevels.rank(oldCode)) {
                        throw ApiException.conflict("升级目标等级必须高于当前等级（当前: "
                                + RiskLevels.label(oldCode) + "，目标: " + RiskLevels.label(target) + "）");
                    }
                    alert.upgradedFromCode = oldCode;
                    alert.previousRiskLevelCode = oldCode;
                    alert.riskCode = target;
                    // 复查-1.5：与 upgradeRisk 同口径——升级为高风险后联动可用
                    alert.linkageAvailable = RiskLevels.isHigh(target);
                    // B5-01: 升级是风险等级变化，主生命周期 statusCode 保持原值，不进入 ESCALATED 状态
                    if (AlertStatuses.ESCALATED.equals(alert.statusCode)) {
                        alert.statusCode = AlertStatuses.PROCESSING;
                    }
                    String reason = req != null && req.reason() != null ? req.reason() : "现场风险升高";
                    addEvent(alert, AlertTimelineEventTypes.ESCALATED, "active",
                            "事件由" + RiskLevels.label(oldCode) + "升级为" + RiskLevels.label(target) + "：" + reason);
                    return alert;
                });
    }

    /** 人工接管（PLC 联动失败兜底，仅记录业务人工复核确认，不连接真实 PLC，严守 ★1.3.1）。 */
    @Transactional
    public DemoAlert takeover(String id, TakeoverRequest req, String idemKey) {
        long startNs = System.nanoTime();
        String operator = pickOperator(req == null ? null : req.operator());
        java.util.concurrent.atomic.AtomicBoolean executed = new java.util.concurrent.atomic.AtomicBoolean(false);
        DemoAlert result = mutate(id, idemKey, "takeover", List.of(
                        AlertStatuses.PENDING_CONFIRM, AlertStatuses.CONFIRMED, AlertStatuses.PENDING_ASSIGNMENT,
                        AlertStatuses.PENDING_PROCESS, AlertStatuses.PROCESSING, AlertStatuses.PENDING_REVIEW,
                        AlertStatuses.ESCALATED), alert -> {
                    alert.takeover = true;
                    String reason = req != null && req.reason() != null && !req.reason().isBlank()
                            ? "，原因：" + req.reason() : "";
                    addEvent(alert, AlertTimelineEventTypes.TAKEOVER, "active",
                            operator + " 执行人工接管，现场确认设备状态" + reason);
                    executed.set(true);
                    return alert;
                });
        if (executed.get()) {
            String reason = req != null && req.reason() != null && !req.reason().isBlank() ? req.reason().trim() : "";
            String summary = operator + " 现场安全人工复核接管确认（★1.3.1/★2.5.2）"
                    + (reason.isEmpty() ? "" : "：" + reason);
            reportTaskEvent(result, com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_EXCEPTION,
                    "INTERLOCK_MANUAL_CONFIRM", operator, summary, elapsedMs(startNs),
                    Map.of("manualConfirm", true, "takeover", true, "reason", reason));
        }
        return result;
    }

    /**
     * 发起联动。防碰撞声光告警取设备真实回读；其余告警没有接入联动设备，七步脚本（手环 / 安全员 / PLC 回执）
     * 只是演示，仅在模拟开启时可用——否则会把没有发生过的联动写进告警时间线。
     */
    @Transactional
    public DemoAlert linkage(String id, LinkageRequest req, String idemKey) {
        boolean failMode = req != null && "fail".equalsIgnoreCase(req.mode());
        return mutate(id, idemKey, "linkage", List.of(
                        AlertStatuses.PENDING_CONFIRM, AlertStatuses.CONFIRMED, AlertStatuses.PENDING_ASSIGNMENT,
                        AlertStatuses.PENDING_PROCESS, AlertStatuses.PROCESSING, AlertStatuses.PENDING_REVIEW,
                        AlertStatuses.ESCALATED), alert -> {
                    if (alert.isSoundLightOnly()) {
                        if (failMode) throw ApiException.unprocessable("声光示警状态由设备回读确认");
                        return recordSoundLight(alert);
                    }
                    if (demoGuard == null || !demoGuard.isSimulatorEnabled()) {
                        throw ApiException.unprocessable("该告警未接入联动设备，无法发起联动，请通知现场人员处置");
                    }
                    List<LinkageStep> tpl = AlertDemoSeeder.linkageTemplate();
                    List<LinkageStep> steps = new ArrayList<>();
                    String hms = nowHms();
                    for (int i = 0; i < tpl.size(); i++) {
                        LinkageStep s = tpl.get(i);
                        boolean isPlc = "plc".equals(s.id());
                        if (failMode && isPlc) {
                            steps.add(s.withState("failed", "回执超时", hms));
                        } else if (!failMode || i < tpl.size() - 1) {
                            steps.add(s.withState("success", successDetail(s.id()), hms));
                        } else {
                            steps.add(s);
                        }
                    }
                    alert.linkage = steps;
                    if (failMode) {
                        alert.linkageFailed = true;
                        alert.linkageFinished = false;
                        addEvent(alert, AlertTimelineEventTypes.LINKAGE_FAILED, "active",
                                "PLC 回执超时，无法确认设备已停止，请立即人工接管");
                    } else {
                        alert.linkageFailed = false;
                        alert.linkageFinished = true;
                        addEvent(alert, AlertTimelineEventTypes.LINKAGE_STARTED, "done", "安全联动执行完成");
                    }
                    return alert;
                });
    }

    private DemoAlert recordSoundLight(DemoAlert alert) {
        var receipt = simulatedAlarmLight == null
                ? new SimulatedAlarmLight.Receipt(false, "声光模拟端未配置")
                : simulatedAlarmLight.trigger(alert.riskCode);
        var step = new LinkageStep("sound-light", "现场声光示警", receipt.confirmed() ? "success" : "failed",
                receipt.detail(), nowHms());
        alert.linkage = List.of(step);
        alert.linkageFailed = !receipt.confirmed();
        alert.linkageFinished = receipt.confirmed();
        addEvent(alert, receipt.confirmed() ? AlertTimelineEventTypes.LINKAGE_STARTED : AlertTimelineEventTypes.LINKAGE_FAILED,
                receipt.confirmed() ? "done" : "active", receipt.detail());
        return alert;
    }

    // ---------- 感知风险（人员越界 / 设备碰撞 / AI 复核）→ 生成告警，统一进入 Alert 主链 ----------

    /**
     * 通用风险建单：人员越界、设备碰撞等感知模块统一入口。
     * 入参 risk 为风险机器 code（{@link RiskLevels}），provenance 三字段记录判定来源。
     */
    public DemoAlert createRiskAlert(NewRiskAlert draft) {
        return createRiskAlert(draft, null);
    }

    /**
     * 带范围戳的建单：用于 L1_SUPER scoped 会话创建的派生告警（如 AI 确认）。
     * 通用 L1 写仍不盖全局元组；只有调用方明确给出事件所属 tuple 时才补戳。
     */
    public DemoAlert createRiskAlert(NewRiskAlert draft, ScopeTriple scope) {
        String dedupKey = draft.dedupKey();
        return keyedLock.execute(dedupKey, () -> executeInTransaction(() -> doCreateRiskAlert(draft, scope)));
    }

    private DemoAlert doCreateRiskAlert(NewRiskAlert draft, ScopeTriple scope) {
        if (draft.dedupKey() != null && !draft.dedupKey().isBlank()) {
            repository.acquireDedupLock(draft.dedupKey());
            DemoAlert open = draft.dedupKey().startsWith("MOBILE_HAZARD:")
                    ? repository.findByDedupKey(draft.dedupKey()).orElse(null) : findOpenByDedupKey(draft.dedupKey());
            if (open != null) {
                log.info("命中未关闭风险去重键 {}，复用告警 {}", draft.dedupKey(), open.id);
                bindAuditTaskId(open);
                return open;
            }
        }
        String riskCode = RiskLevels.normalize(draft.riskCode());
        if (riskCode == null) {
            throw ApiException.unprocessable("非法风险等级: " + draft.riskCode());
        }
        String id = nextAlertId();
        OffsetDateTime now = OffsetDateTime.now(clock);
        String hms = now.format(HMS);
        DemoAlert a = new DemoAlert();
        a.id = id;
        a.title = draft.title();
        a.riskCode = riskCode;
        a.eventType = draft.eventType();
        a.time = hms;
        a.area = draft.area();
        a.target = draft.target();
        a.source = draft.source();
        a.statusCode = AlertStatuses.PENDING_CONFIRM;
        a.assignee = UNASSIGNED;
        a.dedupKey = draft.dedupKey();
        applyProvenance(a, draft.ruleId(), draft.ruleVersion(),
                draft.decisionSourceType(), draft.decisionSourceCode(), draft.decisionSourceVersion());
        a.durationSec = draft.durationSec() == null ? 0 : draft.durationSec();
        a.evidence = draft.evidence();
        a.linkageAvailable = RiskLevels.isHigh(riskCode);
        a.linkage = AlertDemoSeeder.linkageTemplate();
        a.occurredAt = now;
        a.updatedAt = now;
        List<TimelineEvent> nodes = new ArrayList<>();
        nodes.add(TimelineEvent.event(now, hms, draft.firstTimeline(), "done",
                AlertTimelineEventTypes.CREATED, 1));
        nodes.add(TimelineEvent.event(now, hms, draft.secondTimeline(), "active",
                AlertTimelineEventTypes.NOTE, 2));
        a.timeline = nodes;
        repository.save(a);
        if (scope != null) {
            // 必须在 get(id) 之前补戳：门户 SCOPED 会话的 scoped 查询只认 tuple 匹配行。
            repository.stampScope(a.id, scope);
        }
        perfLog.info("op=alert.create traceId={} alertId={} source={} risk={} occurredMs={} savedMs={}",
                org.slf4j.MDC.get("traceId"), a.id, a.source, riskCode,
                a.occurredAt.toInstant().toEpochMilli(), System.currentTimeMillis());
        notifier.changed("new", a);
        log.info("感知风险生成告警 id={} source={} risk={} dedup={}", id, a.source, riskCode, a.dedupKey);
        DemoAlert created = get(id);
        bindAuditTaskId(created);
        return created;
    }

    /** 按去重键查找未关闭告警（不存在返回 null）。 */
    public DemoAlert findOpenByDedupKey(String dedupKey) {
        return repository.findOpenByDedupKey(dedupKey).orElse(null);
    }

    /** 按一组去重键一次性统计未关闭告警数量（替代循环查库 N+1）。 */
    public int countOpenByDedupKeys(java.util.Collection<String> dedupKeys) {
        return repository.countOpenByDedupKeys(dedupKeys);
    }

    /**
     * 命名机器来源首次接管时的去重：先按当前元组查；若没有，再查旧共享 key/
     * 公共底座留下的无范围戳未关闭防碰撞告警，把它认领到当前元组后复用，
     * 避免同一 dedup_key 出现两条 open 告警。认领是受控的 UPDATE，只作用于
     * project/region/subsystem 三列全 NULL 且未关闭的 COLLISION 告警。
     */
    public DemoAlert findOpenByDedupKeyForMachine(String dedupKey, ScopeTriple scope) {
        DemoAlert open = findOpenByDedupKey(dedupKey);
        if (open != null) return open;
        var legacy = repository.findOpenLegacyCollisionAlertNo(dedupKey);
        if (legacy.isEmpty()) return null;
        int claimed = repository.claimLegacyCollisionAlert(legacy.get(), scope);
        if (claimed != 1) return null;
        return get(legacy.get());
    }

    /**
     * 风险升级（如碰撞距离从严重继续下降到紧急）：更新同一告警等级 code 并广播 alert.escalated，
     * 不新建第二条告警；不改变处置主状态。入参 target 可为 code 或中文标签。
     */
    @Transactional
    public DemoAlert upgradeRisk(String id, String targetCodeOrLabel, String reason) {
        return exclusively(id, () -> {
            DemoAlert alert = requireAlertForUpdate(id);
            String target = RiskLevels.normalize(targetCodeOrLabel);
            if (!RiskLevels.isValid(target)) {
                throw ApiException.unprocessable("非法风险等级: " + targetCodeOrLabel);
            }
            // 复查-D8：已关闭告警生命周期已终结，风险升级应走重开流程而非直接改等级
            if (AlertStatuses.CLOSED.equals(alert.statusCode)) {
                throw ApiException.conflict("已关闭告警不可升级风险等级");
            }
            String old = alert.riskCode;
            alert.upgradedFromCode = old;
            alert.riskCode = target;
            alert.linkageAvailable = true;
            addEvent(alert, AlertTimelineEventTypes.ESCALATED, "active",
                    "风险由" + RiskLevels.label(old) + "升级为" + RiskLevels.label(target) + "：" + reason);
            alert.updatedAt = OffsetDateTime.now(clock);
            repository.save(alert);
            notifier.changed("escalate", alert);
            DemoAlert upgraded = get(id);
            bindAuditTaskId(upgraded);
            return upgraded;
        });
    }

    /** 由已确认违规的 AI 事件创建一条新的安全告警（状态：待确认，来源：AI违规）。 */
    public DemoAlert createFromAi(NewAlertFromAi draft) {
        return createFromAi(draft, null);
    }

    /** AI 确认建单；scope 来自 AI 事件的权威 tuple，用于让门户 scoped 会话可见。 */
    public DemoAlert createFromAi(NewAlertFromAi draft, ScopeTriple scope) {
        String riskCode = RiskLevels.normalize(draft.risk());
        return createRiskAlert(new NewRiskAlert(
                "AI违规", null, draft.title(), draft.eventType(), riskCode, draft.area(),
                draft.target(), draft.ruleId(), draft.ruleVersion(),
                DecisionSources.AI_MODEL, draft.modelCode(), draft.modelVersion(),
                draft.durationSec(), draft.evidence(),
                "AI 识别到" + draft.eventType(),
                "AI 复核确认为真实违规（来源事件 " + draft.aiEventId() + "），生成安全告警"), scope);
    }

    /** 边缘断网事件补传建单（不新建 EdgeAlert，仍是同一条 Alert 主链）。 */
    public DemoAlert createEdgeReplayAlert(EdgeReplayDraft draft) {
        String dedupKey = "EDGE-REPLAY:" + draft.edgeNodeId() + ":" + draft.offlineEventId();
        return keyedLock.execute(dedupKey, () -> executeInTransaction(() -> doCreateEdgeReplayAlert(draft, dedupKey)));
    }

    private DemoAlert doCreateEdgeReplayAlert(EdgeReplayDraft draft, String dedupKey) {
        repository.acquireDedupLock(dedupKey);
        DemoAlert open = findOpenByDedupKey(dedupKey);
        if (open != null) {
            log.info("命中未关闭边缘重放去重键 {}，复用告警 {}", dedupKey, open.id);
            return open;
        }
        String riskCode = RiskLevels.normalize(draft.risk());
        String id = nextAlertId();
        OffsetDateTime occurredAt = draft.edgeOccurredAt();
        OffsetDateTime syncedAt = OffsetDateTime.now(clock);
        String occurredHms = occurredAt.format(HMS);
        String syncedHms = syncedAt.format(HMS);
        DemoAlert a = new DemoAlert();
        a.id = id;
        a.title = draft.title();
        a.riskCode = riskCode;
        a.eventType = draft.eventType();
        a.time = occurredHms;
        a.area = draft.area();
        a.target = draft.target();
        a.source = draft.source();
        a.origin = "EDGE_REPLAY";
        a.statusCode = AlertStatuses.PENDING_CONFIRM;
        a.assignee = UNASSIGNED;
        a.dedupKey = dedupKey;
        applyProvenance(a, draft.ruleId(), draft.ruleVersionUsed(),
                draft.decisionSourceType(), draft.decisionSourceCode(), draft.decisionSourceVersion());
        a.durationSec = draft.durationSec() == null ? 0 : draft.durationSec();
        a.evidence = draft.evidence();
        a.linkageAvailable = RiskLevels.isHigh(riskCode);
        a.linkage = AlertDemoSeeder.linkageTemplate();
        a.occurredAt = occurredAt;
        a.updatedAt = syncedAt;
        long delaySec = Duration.between(occurredAt, syncedAt).getSeconds();
        DemoAlert.EdgeReplayMeta meta = new DemoAlert.EdgeReplayMeta();
        meta.edgeNodeId = draft.edgeNodeId();
        meta.offlineEventId = draft.offlineEventId();
        meta.offlineOccurred = true;
        meta.syncDelaySec = Math.max(0, delaySec);
        meta.ruleVersionUsed = draft.ruleVersionUsed();
        meta.syncedAt = syncedAt;
        a.edgeReplay = meta;
        int seq = 1;
        List<TimelineEvent> nodes = new ArrayList<>();
        seq = add(nodes, occurredAt, occurredHms, "边缘本地产生风险判定：" + draft.localJudgement(), "done",
                AlertTimelineEventTypes.EDGE_REPLAY, seq);
        seq = add(nodes, occurredAt, occurredHms, "边缘本地联动执行完成（" + draft.localLinkageText() + "）", "done",
                AlertTimelineEventTypes.EDGE_REPLAY, seq);
        seq = add(nodes, occurredAt, occurredHms, "云连接中断，事件未上报中心", "done",
                AlertTimelineEventTypes.EDGE_REPLAY, seq);
        seq = add(nodes, occurredAt, occurredHms, "事件进入边缘离线缓存（事件号 " + draft.offlineEventId() + "）", "done",
                AlertTimelineEventTypes.EDGE_REPLAY, seq);
        seq = add(nodes, syncedAt, syncedHms, "云边链路恢复连接", "done",
                AlertTimelineEventTypes.EDGE_REPLAY, seq);
        seq = add(nodes, syncedAt, syncedHms, "离线事件幂等补传成功", "done",
                AlertTimelineEventTypes.EDGE_REPLAY, seq);
        add(nodes, syncedAt, syncedHms,
                "平台接收告警（边缘发生 " + occurredHms + "，补传延迟 " + Math.max(0, delaySec) + " 秒）", "active",
                AlertTimelineEventTypes.CREATED, seq);
        a.timeline = nodes;
        repository.save(a);
        notifier.changed("new", a);
        log.info("边缘补传生成告警 id={} edge={} offlineEvent={} delaySec={}",
                id, draft.edgeNodeId(), draft.offlineEventId(), Math.max(0, delaySec));
        DemoAlert created = get(id);
        bindAuditTaskId(created);
        return created;
    }

    /** 边缘补传建单入参（alert 模块不反向依赖 ops 模块）。 */
    public record EdgeReplayDraft(String edgeNodeId, String offlineEventId, OffsetDateTime edgeOccurredAt,
                                  String source, String title, String eventType, String risk, String area,
                                  String target, String ruleId, String ruleVersionUsed,
                                  String decisionSourceType, String decisionSourceCode, String decisionSourceVersion,
                                  Integer durationSec, AlertEvidence evidence,
                                  String localJudgement, String localLinkageText) {
    }

    /** 感知模块（人员/设备/AI）风险建单入参；riskCode 为机器 code。 */
    public record NewRiskAlert(String source, String dedupKey, String title, String eventType, String riskCode,
                               String area, String target, String ruleId, String ruleVersion,
                               String decisionSourceType, String decisionSourceCode, String decisionSourceVersion,
                               Integer durationSec, AlertEvidence evidence,
                               String firstTimeline, String secondTimeline) {
    }

    /** AI 生成告警的入参（record，避免 alert 模块反向依赖 ai 模块）。 */
    public record NewAlertFromAi(String aiEventId, String title, String eventType, String risk,
                                 String area, String target, int durationSec, String ruleId,
                                 String ruleVersion, String modelCode, String modelVersion,
                                 AlertEvidence evidence) {
    }

    /** 生成下一个告警编号（Phase B：委托 {@link AlertNumberGenerator}，格式 ALM-yyyyMMdd-NNN 不变）。 */
    private String nextAlertId() {
        return numberGenerator.nextAlertNumber();
    }

    // ---------- 内部辅助 ----------

    /** 解析责任人：优先 USR code，其次唯一姓名；无效返回 null（调用方抛 422）。 */
    private DemoUser resolveAssignee(String userCode, String name) {
        String code = firstNonBlank(userCode, null);
        // “待分配”不是有效责任人
        if (name != null && UNASSIGNED.equals(name)) {
            name = null;
        }
        DemoUser user = masterData.resolveUser(code, name);
        return user;
    }

    /** 统一写入判定来源 provenance；ruleId/ruleVersion 仅在确为规则触发时保留。 */
    private void applyProvenance(DemoAlert a, String ruleId, String ruleVersion,
                                 String sourceType, String sourceCode, String sourceVersion) {
        a.decisionSourceType = sourceType;
        a.decisionSourceCode = sourceCode;
        a.decisionSourceVersion = sourceVersion;
        a.ruleId = DecisionSources.RULE.equals(sourceType) ? firstNonBlank(ruleId, sourceCode) : ruleId;
        a.ruleVersion = DecisionSources.RULE.equals(sourceType)
                ? firstNonBlank(ruleVersion, sourceVersion) : ruleVersion;
    }

    private DemoAlert mutate(String id, String idemKey, String op, List<String> allowed,
                             UnaryOperator<DemoAlert> changer) {
        return exclusively(id, () -> {
            idempotency.process(idemKey, () -> {
                DemoAlert alert = requireAlertForUpdate(id);
                bindAuditTaskId(alert);
                requireStatus(alert, allowed);
                DemoAlert changed = changer.apply(alert);
                changed.updatedAt = OffsetDateTime.now(clock);
                stampSequences(changed);
                refreshSla(changed);
                repository.save(changed);
                notifier.changed(op, changed);
                log.info("告警状态变更 id={} op={} status={}", id, op, changed.statusCode);
                return op + ":" + id;
            });
            DemoAlert updated = get(id);
            bindAuditTaskId(updated);
            return updated;
        });
    }

    private static void bindAuditTaskId(DemoAlert alert) {
        com.bproject.safety.module.alert.model.TaskIdResolver.resolve(alert)
                .ifPresent(com.bproject.safety.module.ops.service.AuditWriteInterceptor::bindTaskId);
    }

    private DemoAlert requireAlert(String id) {
        return repository.findById(id).orElseThrow(() -> ApiException.notFound("告警不存在: " + id));
    }

    private DemoAlert requireAlertForUpdate(String id) {
        return repository.findByIdForUpdate(id).orElseThrow(() -> ApiException.notFound("告警不存在: " + id));
    }

    private void requireStatus(DemoAlert alert, List<String> allowed) {
        if (!allowed.contains(alert.statusCode)) {
            throw ApiException.conflict(STATE_MSG + "（当前状态：" + AlertStatuses.label(alert.statusCode) + "）");
        }
    }

    /** 追加机器事件时间线：既有 active 节点先收敛为 done，再按序追加并维护 sequenceNo。 */
    private void addEvent(DemoAlert alert, String eventType, String state, String text) {
        List<TimelineEvent> nodes = new ArrayList<>(alert.timeline);
        nodes.replaceAll(n -> "active".equals(n.state())
                ? TimelineEvent.event(n.at(), n.time(), n.text(), "done", n.eventType(), n.sequenceNo()) : n);
        OffsetDateTime now = OffsetDateTime.now(clock);
        int nextSeq = nodes.stream().mapToInt(n -> n.sequenceNo() == null ? 0 : n.sequenceNo()).max().orElse(0) + 1;
        nodes.add(TimelineEvent.event(now, nowHms(), text, state, eventType, nextSeq));
        alert.timeline = List.copyOf(nodes);
    }

    /** 保证时间线序号连续（Seed / 建单阶段未显式编号的节点按顺序补齐）。 */
    private void stampSequences(DemoAlert alert) {
        List<TimelineEvent> nodes = new ArrayList<>();
        int seq = 1;
        for (TimelineEvent n : alert.timeline) {
            String type = n.eventType() == null ? AlertTimelineEventTypes.NOTE : n.eventType();
            nodes.add(TimelineEvent.event(n.at(), n.time(), n.text(), n.state(), type, seq++));
        }
        alert.timeline = List.copyOf(nodes);
    }

    private static int add(List<TimelineEvent> nodes, OffsetDateTime at, String hms, String text, String state,
                           String eventType, int seq) {
        nodes.add(TimelineEvent.event(at, hms, text, state, eventType, seq));
        return seq + 1;
    }

    /** 依据 slaDeadline 重算剩余秒数；已关闭清空 SLA。 */
    private void refreshSla(DemoAlert alert) {
        if (AlertStatuses.CLOSED.equals(alert.statusCode) || alert.slaDeadline == null) {
            if (AlertStatuses.CLOSED.equals(alert.statusCode)) {
                alert.slaRemainingSec = null;
            }
            return;
        }
        alert.slaRemainingSec = Duration.between(OffsetDateTime.now(clock), alert.slaDeadline).getSeconds();
    }

    /**
     * 审计操作人：请求体显式指定优先；否则取当前会话主体（真实登录人）；
     * 无请求上下文（定时任务 / 测试 / Demo）才回落到演示用户。
     */
    private String pickOperator(String explicit) {
        return firstNonBlank(
                explicit,
                com.bproject.safety.config.ScsRequestActor.displayName().orElse(null),
                demoUser.name());
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static String successDetail(String stepId) {
        return switch (stepId) {
            case "sound-light", "shutdown" -> "已执行";
            case "band", "slowdown" -> "已发送";
            case "safety-officer", "dispatcher" -> "已送达";
            case "plc" -> "已确认";
            default -> "已完成";
        };
    }

    private void reportTaskEvent(DemoAlert alert, String actionType, String actionCode,
                                 String explicitOperator, String summary, long durationMs,
                                 Map<String, Object> extraParams) {
        if (taskEventReporter == null || alert == null) {
            return;
        }
        String taskId = com.bproject.safety.module.alert.model.TaskIdResolver.resolve(alert).orElse(null);
        String sysSeverity = com.bproject.safety.module.platform.AlertLevelCompat.toSysLevel(alert.riskCode);
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("alertId", alert.id);
        if (alert.riskCode != null) params.put("riskCode", alert.riskCode);
        if (sysSeverity != null) params.put("severity", sysSeverity);
        if (alert.statusCode != null) params.put("statusCode", alert.statusCode);
        if (alert.eventType != null) params.put("eventType", alert.eventType);
        if (extraParams != null) params.putAll(extraParams);
        String deviceCode = com.bproject.safety.module.alert.model.DeviceCodeNormalizer.normalize(alert.target);
        taskEventReporter.reportAfterCommit(new com.bproject.safety.module.platform.SysTaskEventReporter.EventInput(
                null,
                taskId,
                null,
                null,
                actionType,
                actionCode,
                "SAFETY_ALERT",
                alert.id,
                deviceCode,
                alert.area,
                "SUCCESS",
                summary,
                durationMs,
                explicitOperator,
                params));
    }

    private static boolean isInterlockAlert(DemoAlert alert) {
        if (alert == null) return false;
        return "联锁监视".equals(alert.source)
                || "安全联锁".equals(alert.source)
                || (alert.dedupKey != null && alert.dedupKey.contains(":INTERLOCK:"));
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    private String nowHms() {
        return OffsetDateTime.now(clock).format(HMS);
    }
}
