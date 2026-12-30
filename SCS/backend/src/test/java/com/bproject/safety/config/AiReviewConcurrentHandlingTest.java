package com.bproject.safety.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.idempotency.IdempotencyService;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.module.ai.dto.AiRequests.AiAssignRequest;
import com.bproject.safety.module.ai.dto.AiRequests.FalsePositiveRequest;
import com.bproject.safety.module.ai.dto.AiRequests.ProcessRequest;
import com.bproject.safety.module.ai.dto.AiRequests.ReviewRequest;
import com.bproject.safety.module.ai.model.AiReviewStatuses;
import com.bproject.safety.module.ai.model.AiRiskLevels;
import com.bproject.safety.module.ai.model.AiTimelineEventTypes;
import com.bproject.safety.module.ai.model.AiTimelineNode;
import com.bproject.safety.module.ai.model.DemoAiEvent;
import com.bproject.safety.module.ai.repository.JdbcAiEventRepository;
import com.bproject.safety.module.ai.service.AiEventService;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.AlertTimelineEventTypes;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.model.TimelineEvent;
import com.bproject.safety.module.alert.repository.JdbcAlertRepository;
import com.bproject.safety.module.alert.service.AlertChangeNotifier;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.support.concurrency.KeyedLock;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoDeviceMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 同一条 AI 事件被两个人同时复核时的互斥（H2 PostgreSQL 模式，真实事务）。
 *
 * <p>读取后刻意停顿，让“两边都读到旧状态再各自整行回写”的窗口必然出现。</p>
 */
class AiReviewConcurrentHandlingTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T02:00:00Z"), ZONE);
    private static final String EVENT_ID = "AI-E-20261230-001";
    private static final String ALERT_ID = "ALM-20261230-900";
    /** 小于 H2 的 LOCK_TIMEOUT：若 AI 事件与告警交叉等锁，会先在这里超时失败。 */
    private static final long HANG_LIMIT_SEC = 12;

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final DemoMasterData masterData = new DemoMasterData();
    private final LiveEventGate gate = new LiveEventGate();
    private final List<String> broadcasts = new CopyOnWriteArrayList<>();
    private final AtomicInteger alertSeq = new AtomicInteger();
    private final ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "reviewer");
        t.setDaemon(true);
        return t;
    });
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager txManager;
    private TransactionTemplate tx;
    private JdbcAlertRepository alerts;
    private JdbcAiEventRepository events;

    @BeforeEach
    void setUp() {
        ScsDatabaseSchemas.resetDefaults();
        ScsDatabaseSchemas.configure("safety", "safety");
        var h2 = PlanABoundaryClearanceRegressionTest.newH2DataSource("ai_review");
        h2.setUrl(h2.getUrl() + ";LOCK_TIMEOUT=15000");
        var dataSource = PlanABoundaryClearanceRegressionTest.wrapH2PgCompatDataSource(h2);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE SCHEMA safety");
        PlanABoundaryClearanceRegressionTest.createH2AlertAndAiTables(jdbc);
        txManager = new DataSourceTransactionManager(dataSource);
        tx = new TransactionTemplate(txManager);
        var named = new NamedParameterJdbcTemplate(dataSource);
        alerts = new JdbcAlertRepository(named, mapper, masterData, CLOCK);
        events = new JdbcAiEventRepository(named, mapper, masterData, CLOCK) {
            @Override
            public Optional<DemoAiEvent> findById(String id) {
                Optional<DemoAiEvent> found = super.findById(id);
                pause(250);
                return found;
            }
        };
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        ScsDatabaseSchemas.resetDefaults();
    }

    @Test
    @DisplayName("一人确认违规、一人标记误报：只有一人成功，不会出现“事件是误报、告警却已建出”")
    void confirmAndFalsePositiveCannotBothWin() throws Exception {
        seedEvent(AiReviewStatuses.PENDING, null);
        AiEventService podA = service();
        AiEventService podB = service();

        List<Object> outcomes = race(
                () -> podA.confirm(EVENT_ID, new ReviewRequest("李娜"), null),
                () -> podB.falsePositive(EVENT_ID, new FalsePositiveRequest("遮挡误判", "赵明", null), null));

        DemoAiEvent stored = assertExactlyOneWinner(outcomes);
        if (AiReviewStatuses.CONFIRMED.equals(stored.statusCode)) {
            assertThat(stored.reviewer).isEqualTo("李娜");
            assertThat(stored.falseReason).isNull();
            assertThat(alertNos()).containsExactly(stored.linkedAlertId);
        } else {
            assertThat(stored.statusCode).isEqualTo(AiReviewStatuses.FALSE_POSITIVE);
            assertThat(stored.reviewer).isEqualTo("赵明");
            assertThat(stored.linkedAlertId).isNull();
            assertThat(alertNos()).isEmpty();
        }
    }

    @Test
    @DisplayName("误报先提交、确认后提交：确认被拒绝，连同刚建的告警一起撤销")
    void lateConfirmLeavesNoAlertBehind() throws Exception {
        seedEvent(AiReviewStatuses.PENDING, null);
        AiEventService podA = service();
        AiEventService podB = service();
        CountDownLatch marked = new CountDownLatch(1);

        Future<Object> falsePositive = pool.submit(capture(() -> tx.execute(s -> {
            DemoAiEvent done = podA.falsePositive(EVENT_ID, new FalsePositiveRequest("遮挡误判", "赵明", null), null);
            marked.countDown();
            pause(600);
            return done;
        })));
        Future<Object> confirm = pool.submit(capture(() -> {
            marked.await(HANG_LIMIT_SEC, TimeUnit.SECONDS);
            return tx.execute(s -> podB.confirm(EVENT_ID, new ReviewRequest("李娜"), null));
        }));

        assertThat(falsePositive.get(HANG_LIMIT_SEC, TimeUnit.SECONDS)).isInstanceOf(DemoAiEvent.class);
        assertConflict(confirm.get(HANG_LIMIT_SEC, TimeUnit.SECONDS), "误报");
        assertThat(alertNos()).isEmpty();
        DemoAiEvent stored = events.findById(EVENT_ID).orElseThrow();
        assertThat(stored.statusCode).isEqualTo(AiReviewStatuses.FALSE_POSITIVE);
        assertThat(stored.linkedAlertId).isNull();
        assertThat(broadcasts).containsExactly("reviewed");
    }

    @Test
    @DisplayName("两人同时确认：只建一条告警，不留“重复已取消”的告警")
    void twoConfirmsCreateOneAlert() throws Exception {
        seedEvent(AiReviewStatuses.PENDING, null);
        AiEventService podA = service();
        AiEventService podB = service();

        DemoAiEvent stored = assertExactlyOneWinner(race(
                () -> podA.confirm(EVENT_ID, new ReviewRequest("李娜"), null),
                () -> podB.confirm(EVENT_ID, new ReviewRequest("赵明"), null)));

        assertThat(stored.statusCode).isEqualTo(AiReviewStatuses.CONFIRMED);
        assertThat(alertNos()).containsExactly(stored.linkedAlertId);
    }

    @Test
    @DisplayName("同一副本内两人同时派单：只建一条告警，责任人与时间线一致")
    void sameReplicaAssignsOnlyOnce() throws Exception {
        seedEvent(AiReviewStatuses.PENDING, null);
        AiEventService service = service();

        // 派单返回后事务仍未提交：进程内锁已释放，后来者仍会读到旧状态
        DemoAiEvent stored = assertExactlyOneWinner(race(
                () -> assignThenHold(service, "USR-002"),
                () -> assignThenHold(service, "USR-003")));

        assertThat(stored.statusCode).isEqualTo(AiReviewStatuses.ASSIGNED);
        assertThat(alertNos()).containsExactly(stored.linkedAlertId);
        assertThat(alerts.findById(stored.linkedAlertId).orElseThrow().assigneeUserCode)
                .isEqualTo(stored.assigneeUserCode);
        assertThat(texts(stored, AiTimelineEventTypes.ASSIGNED)).singleElement().asString().contains(stored.assignee);
    }

    @Test
    @DisplayName("派单等待期间别人刚确认并建了告警：先提示刷新，再派一次即可成功，仍只有一条告警")
    void assignDuringConfirmAsksToRefreshThenSucceeds() throws Exception {
        seedEvent(AiReviewStatuses.PENDING, null);
        AiEventService podA = service();
        AiEventService podB = service();
        CountDownLatch confirmed = new CountDownLatch(1);

        Future<Object> confirm = pool.submit(capture(() -> tx.execute(s -> {
            DemoAiEvent done = podA.confirm(EVENT_ID, new ReviewRequest("李娜"), null);
            confirmed.countDown();
            pause(600);
            return done;
        })));
        Future<Object> assign = pool.submit(capture(() -> {
            confirmed.await(HANG_LIMIT_SEC, TimeUnit.SECONDS);
            return tx.execute(s -> assignThenHold(podB, "USR-002"));
        }));

        assertThat(confirm.get(HANG_LIMIT_SEC, TimeUnit.SECONDS)).isInstanceOf(DemoAiEvent.class);
        Object rejected = assign.get(HANG_LIMIT_SEC, TimeUnit.SECONDS);
        assertConflict(rejected, "已确认违规");
        assertThat(((ApiException) rejected).getMessage()).contains("刚被其他人处理，请刷新后重试");

        DemoAiEvent retried = tx.execute(s -> assignThenHold(podB, "USR-002"));
        assertThat(retried.statusCode).isEqualTo(AiReviewStatuses.ASSIGNED);
        assertThat(alertNos()).containsExactly(retried.linkedAlertId);
    }

    @Test
    @DisplayName("告警关闭时 AI 事件正被改为处理中：两步都保留，最终随告警关闭")
    void closureMirrorKeepsConcurrentProgress() throws Exception {
        seedAlert(AlertStatuses.PROCESSING);
        seedEvent(AiReviewStatuses.ASSIGNED, ALERT_ID);
        AiEventService podA = service();
        AiEventService podB = service();
        CountDownLatch processed = new CountDownLatch(1);

        Future<Object> process = pool.submit(capture(() -> tx.execute(s -> {
            DemoAiEvent done = podA.process(EVENT_ID, new ProcessRequest("王建国", null), null);
            processed.countDown();
            pause(600);
            return done;
        })));
        Future<Object> closure = pool.submit(capture(() -> {
            processed.await(HANG_LIMIT_SEC, TimeUnit.SECONDS);
            return closeAlertAndMirror(podB, 0);
        }));

        assertThat(process.get(HANG_LIMIT_SEC, TimeUnit.SECONDS)).isInstanceOf(DemoAiEvent.class);
        assertThat(closure.get(HANG_LIMIT_SEC, TimeUnit.SECONDS)).isEqualTo("closed");
        DemoAiEvent stored = events.findById(EVENT_ID).orElseThrow();
        assertThat(stored.statusCode).isEqualTo(AiReviewStatuses.CLOSED);
        assertThat(texts(stored, AiTimelineEventTypes.PROCESSING)).hasSize(1);
        assertThat(texts(stored, AiTimelineEventTypes.CLOSED)).hasSize(1);
    }

    @Test
    @DisplayName("告警关闭与 AI 侧“处理中”交叉改同一对记录：不会互相等死，后到者收到冲突")
    void closureAndProcessDoNotDeadlock() throws Exception {
        seedAlert(AlertStatuses.PENDING_PROCESS);
        seedEvent(AiReviewStatuses.ASSIGNED, ALERT_ID);
        AiEventService podA = service();
        AiEventService podB = service();
        CountDownLatch alertLocked = new CountDownLatch(1);

        Future<Object> closure = pool.submit(capture(() -> tx.execute(s -> {
            alerts.findByIdForUpdate(ALERT_ID);
            alertLocked.countDown();
            return closeAlertAndMirror(podA, 700);
        })));
        Future<Object> process = pool.submit(capture(() -> {
            alertLocked.await(HANG_LIMIT_SEC, TimeUnit.SECONDS);
            return tx.execute(s -> podB.process(EVENT_ID, new ProcessRequest("王建国", null), null));
        }));

        assertThat(closure.get(HANG_LIMIT_SEC, TimeUnit.SECONDS)).isEqualTo("closed");
        Object outcome = process.get(HANG_LIMIT_SEC, TimeUnit.SECONDS);
        assertThat(outcome).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.status().value()).isEqualTo(409));
        DemoAiEvent stored = events.findById(EVENT_ID).orElseThrow();
        assertThat(stored.statusCode).isEqualTo(AiReviewStatuses.CLOSED);
        assertThat(texts(stored, AiTimelineEventTypes.PROCESSING)).isEmpty();
    }

    // ---------- 辅助 ----------

    /** 恰好一人成功，另一人收到 409；库里的状态、时间线和广播都只属于成功的那一次。 */
    private DemoAiEvent assertExactlyOneWinner(List<Object> outcomes) {
        List<DemoAiEvent> succeeded = outcomes.stream().filter(DemoAiEvent.class::isInstance)
                .map(DemoAiEvent.class::cast).toList();
        assertThat(succeeded).as("只能有一次复核成功：%s", outcomes).hasSize(1);
        DemoAiEvent stored = events.findById(EVENT_ID).orElseThrow();
        assertThat(stored.statusCode).isEqualTo(succeeded.get(0).statusCode);
        assertConflict(outcomes.stream().filter(o -> !(o instanceof DemoAiEvent)).findFirst().orElseThrow(),
                AiReviewStatuses.label(stored.statusCode));
        assertThat(stored.timeline).extracting(AiTimelineNode::sequenceNo)
                .containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(1, stored.timeline.size())
                        .boxed().toList());
        assertThat(broadcasts).containsExactly("reviewed");
        return stored;
    }

    private static void assertConflict(Object outcome, String currentStatus) {
        assertThat(outcome).isInstanceOfSatisfying(ApiException.class, ex -> {
            assertThat(ex.status().value()).isEqualTo(409);
            assertThat(ex.getMessage()).contains("当前状态：" + currentStatus);
        });
    }

    private List<Object> race(Callable<DemoAiEvent> first, Callable<DemoAiEvent> second) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        List<Future<Object>> futures = new ArrayList<>();
        for (Callable<DemoAiEvent> action : List.of(first, second)) {
            futures.add(pool.submit(capture(() -> {
                start.await(5, TimeUnit.SECONDS);
                // 生产上由 @Transactional 开启；这里直接 new 的服务没有代理，显式包一层
                return tx.execute(s -> {
                    try {
                        return action.call();
                    } catch (RuntimeException ex) {
                        throw ex;
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                });
            })));
        }
        List<Object> outcomes = new ArrayList<>();
        for (Future<Object> future : futures) {
            outcomes.add(future.get(HANG_LIMIT_SEC, TimeUnit.SECONDS));
        }
        return outcomes;
    }

    private static Callable<Object> capture(Callable<?> action) {
        return () -> {
            try {
                return action.call();
            } catch (Exception ex) {
                return ex;
            }
        };
    }

    /** 告警主链关闭时的真实顺序：先占告警行，再同步 AI 事件，最后一起提交。 */
    private Object closeAlertAndMirror(AiEventService service, long holdMillis) {
        return tx.execute(s -> {
            DemoAlert alert = alerts.findByIdForUpdate(ALERT_ID).orElseThrow();
            pause(holdMillis);
            alert.statusCode = AlertStatuses.CLOSED;
            alerts.save(alert);
            service.onAlertClosed(alert);
            return "closed";
        });
    }

    private static DemoAiEvent assignThenHold(AiEventService service, String userCode) {
        DemoAiEvent assigned = service.assign(EVENT_ID,
                new AiAssignRequest(null, userCode, "普通", null, "李娜"), null);
        pause(400);
        return assigned;
    }

    private AiEventService service() {
        var user = new DemoUserProperties("USR-001", "李娜", "安全员", "安全管理组", "白班", true);
        var idempotency = new IdempotencyService(null, 60L);
        AlertService alertService = new AlertService(alerts, idempotency, user, masterData, CLOCK,
                mock(AlertChangeNotifier.class), () -> "ALM-20261230-%03d".formatted(alertSeq.incrementAndGet()),
                txManager, new KeyedLock());
        return new AiEventService(events, alertService, idempotency,
                (op, event) -> gate.emit(() -> broadcasts.add(op)), user, masterData,
                new DemoDeviceMasterData(masterData), CLOCK, () -> "AI-E-X", gate);
    }

    private void seedEvent(String statusCode, String linkedAlertId) {
        OffsetDateTime at = OffsetDateTime.now(CLOCK);
        DemoAiEvent event = new DemoAiEvent();
        event.id = EVENT_ID;
        event.type = "未佩戴安全帽";
        event.camera = "CAM-07";
        event.cameraName = "装卸区 B 球机";
        event.area = "装卸区 B";
        event.confidence = 96.2;
        event.threshold = 85;
        event.durationSec = 1.4;
        event.model = "PPE-Detection";
        event.riskCode = AiRiskLevels.HIGH;
        event.statusCode = statusCode;
        event.health = "正常";
        event.scene = "helmet";
        event.boxes = new ArrayList<>();
        event.relatedPerson = "现场待确认人员";
        event.linkedAlertId = linkedAlertId;
        event.occurredAt = at;
        event.updatedAt = at;
        event.time = "10:00:00";
        event.timeline = List.of(AiTimelineNode.of(at, "10:00:00", "事件进入复核队列", "active",
                AiTimelineEventTypes.QUEUED, 1));
        tx.executeWithoutResult(s -> events.save(event));
    }

    private void seedAlert(String statusCode) {
        OffsetDateTime at = OffsetDateTime.now(CLOCK);
        DemoAlert alert = new DemoAlert();
        alert.id = ALERT_ID;
        alert.title = "作业人员未佩戴安全帽";
        alert.source = "AI违规";
        alert.eventType = "未佩戴安全帽";
        alert.riskCode = RiskLevels.SEVERE;
        alert.statusCode = statusCode;
        alert.area = "装卸区 B";
        alert.target = "现场待确认人员";
        alert.assignee = "王建国";
        alert.occurredAt = at;
        alert.updatedAt = at;
        alert.linkage = List.of();
        alert.timeline = List.of(TimelineEvent.event(at, "10:00:00", "生成告警", "active",
                AlertTimelineEventTypes.CREATED, 1));
        tx.executeWithoutResult(s -> alerts.save(alert));
    }

    private List<String> alertNos() {
        return jdbc.queryForList("SELECT alert_no FROM safety.safety_alert ORDER BY alert_no", String.class);
    }

    private static List<String> texts(DemoAiEvent event, String eventType) {
        return event.timeline.stream().filter(n -> eventType.equals(n.eventType())).map(AiTimelineNode::text).toList();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
