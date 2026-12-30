package com.bproject.safety.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.idempotency.IdempotencyService;
import com.bproject.safety.module.alert.dto.AlertRequests.AssignRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.ConfirmRequest;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.AlertTimelineEventTypes;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.model.TimelineEvent;
import com.bproject.safety.module.alert.repository.AlertQuery;
import com.bproject.safety.module.alert.repository.JdbcAlertRepository;
import com.bproject.safety.module.alert.service.AlertChangeNotifier;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.support.concurrency.KeyedLock;
import com.bproject.safety.support.demo.DemoUserProperties;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 同一条告警被两个人同时处置时的互斥（H2 PostgreSQL 模式，真实事务与行锁）。
 *
 * <p>读取后刻意停顿，让“两边都读到旧状态再各自整行回写”的窗口必然出现：没有行锁时两边都会成功、
 * 后写者覆盖前写者，且后写者的时间线事件因序号重复被丢弃。</p>
 */
class AlertConcurrentHandlingTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T02:00:00Z"), ZONE);
    private static final String ALERT_ID = "ALM-20261230-001";
    /** 小于 H2 的 LOCK_TIMEOUT：若两种锁交叉等待，会先在这里超时失败。 */
    private static final long HANG_LIMIT_SEC = 12;

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "operator");
        t.setDaemon(true);
        return t;
    });
    private PlatformTransactionManager txManager;
    private JdbcAlertRepository repository;

    @BeforeEach
    void setUp() {
        ScsDatabaseSchemas.resetDefaults();
        ScsDatabaseSchemas.configure("safety", "safety");
        var h2 = PlanABoundaryClearanceRegressionTest.newH2DataSource("concurrent");
        h2.setUrl(h2.getUrl() + ";LOCK_TIMEOUT=15000");
        var dataSource = PlanABoundaryClearanceRegressionTest.wrapH2PgCompatDataSource(h2);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE SCHEMA safety");
        PlanABoundaryClearanceRegressionTest.createH2AlertAndAiTables(jdbc);
        txManager = new DataSourceTransactionManager(dataSource);
        repository = new JdbcAlertRepository(new NamedParameterJdbcTemplate(dataSource), mapper,
                new DemoMasterData(), CLOCK) {
            @Override
            public Optional<DemoAlert> findById(String id) {
                Optional<DemoAlert> found = super.findById(id);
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
    @DisplayName("两个副本同时派单：只有一人成功，另一人收到 409，责任人与时间线一致")
    void twoReplicasAssignOnlyOnce() throws Exception {
        seed(AlertStatuses.PENDING_ASSIGNMENT);
        AlertService podA = service(new KeyedLock());
        AlertService podB = service(new KeyedLock());

        List<Object> outcomes = race(
                () -> podA.assign(ALERT_ID, assignTo("USR-002"), null),
                () -> podB.assign(ALERT_ID, assignTo("USR-003"), null));

        assertAssignedExactlyOnce(outcomes);
    }

    @Test
    @DisplayName("同一副本内、外层已开事务时同时派单：同样只有一人成功")
    void sameReplicaWithOuterTransactionAssignOnlyOnce() throws Exception {
        seed(AlertStatuses.PENDING_ASSIGNMENT);
        AlertService service = service(new KeyedLock());
        TransactionTemplate outer = new TransactionTemplate(txManager);

        // 派单返回后事务仍未提交：进程内锁已释放，只有行锁能挡住后来者
        List<Object> outcomes = race(
                () -> outer.execute(s -> assignThenHold(service, "USR-002")),
                () -> outer.execute(s -> assignThenHold(service, "USR-003")));

        assertAssignedExactlyOnce(outcomes);
    }

    @Test
    @DisplayName("一个事务里先确认再派单（AI 派单路径），另一人同时确认：不会互相等死，后到者收到 409")
    void confirmThenAssignInOneTransactionDoesNotDeadlock() throws Exception {
        seed(AlertStatuses.PENDING_CONFIRM);
        AlertService service = service(new KeyedLock());
        TransactionTemplate outer = new TransactionTemplate(txManager);
        CountDownLatch confirmed = new CountDownLatch(1);

        Future<Object> aiAssign = pool.submit(capture(() -> outer.execute(s -> {
            service.confirm(ALERT_ID, new ConfirmRequest("李娜"), null);
            confirmed.countDown();
            pause(400);
            return service.assign(ALERT_ID, assignTo("USR-002"), null);
        })));
        Future<Object> manualConfirm = pool.submit(capture(() -> {
            confirmed.await(HANG_LIMIT_SEC, TimeUnit.SECONDS);
            return outer.execute(s -> service.confirm(ALERT_ID, new ConfirmRequest("赵明"), null));
        }));

        assertThat(aiAssign.get(HANG_LIMIT_SEC, TimeUnit.SECONDS)).isInstanceOf(DemoAlert.class);
        assertConflict(manualConfirm.get(HANG_LIMIT_SEC, TimeUnit.SECONDS));
        DemoAlert stored = repository.findById(ALERT_ID).orElseThrow();
        assertThat(stored.statusCode).isEqualTo(AlertStatuses.PENDING_PROCESS);
        assertThat(stored.confirmUser).isEqualTo("李娜");
    }

    @Test
    @DisplayName("确认与风险升级同时发生：两项变更都保留，时间线各有一条")
    void confirmAndUpgradeBothSurvive() throws Exception {
        seed(AlertStatuses.PENDING_CONFIRM);
        AlertService podA = service(new KeyedLock());
        AlertService podB = service(new KeyedLock());

        List<Object> outcomes = race(
                () -> podA.confirm(ALERT_ID, new ConfirmRequest("李娜"), null),
                () -> podB.upgradeRisk(ALERT_ID, RiskLevels.URGENT, "距离继续下降"));

        assertThat(outcomes).allMatch(DemoAlert.class::isInstance);
        DemoAlert stored = repository.findById(ALERT_ID).orElseThrow();
        assertThat(stored.statusCode).isEqualTo(AlertStatuses.PENDING_ASSIGNMENT);
        assertThat(stored.riskCode).isEqualTo(RiskLevels.URGENT);
        assertThat(stored.timeline).extracting(TimelineEvent::eventType).containsExactlyInAnyOrder(
                AlertTimelineEventTypes.CREATED, AlertTimelineEventTypes.CONFIRMED, AlertTimelineEventTypes.ESCALATED);
        assertThat(stored.timeline).extracting(TimelineEvent::sequenceNo).containsExactly(1, 2, 3);
    }

    // ---------- 查询下推 ----------

    @Test
    @DisplayName("按对象关键词查询：命中对象名 / 去重键，忽略大小写，通配符按字面处理，排除已取消并受 limit 约束")
    void objectTermsArePushedDownLiterally() {
        seedTarget("ALM-1", "龙门吊 01", "COLLISION:crane-01:VEH-07", AlertStatuses.PENDING_CONFIRM, 1);
        seedTarget("ALM-2", "G-CRANE-01", null, AlertStatuses.CLOSED, 2);
        seedTarget("ALM-3", "赵磊（P-1003）", null, AlertStatuses.PENDING_CONFIRM, 3);
        seedTarget("ALM-4", "CRANE-01", null, AlertStatuses.CANCELLED, 4);
        seedTarget("ALM-5", "满载率 100% 皮带", null, AlertStatuses.PENDING_CONFIRM, 5);

        assertThat(ids(repository.findRecentByObjectTerms(List.of("CRANE-01"), 10))).containsExactly("ALM-1", "ALM-2");
        assertThat(ids(repository.findRecentByObjectTerms(List.of("CRANE-01"), 1))).containsExactly("ALM-1");
        assertThat(ids(repository.findRecentByObjectTerms(List.of("P-1003", "赵磊"), 10))).containsExactly("ALM-3");
        assertThat(ids(repository.findRecentByObjectTerms(List.of("%"), 10))).containsExactly("ALM-5");
        assertThat(repository.findRecentByObjectTerms(List.of("CRANE_01"), 10)).isEmpty();
        assertThat(repository.findRecentByObjectTerms(java.util.Arrays.asList(null, " "), 10)).isEmpty();
    }

    @Test
    @DisplayName("安全巡检候选：只取巡检来源，按来源事件号精确或后缀命中，下划线不当通配符")
    void inspectionCandidatesArePushedDown() {
        seedInspection("ALM-1", "现场上报", null, "MOBILE_HAZARD:EV_01", AlertStatuses.PENDING_CONFIRM, 1);
        seedInspection("ALM-2", "现场上报", null, "MOBILE_HAZARD:EVX01", AlertStatuses.CLOSED, 2);
        seedInspection("ALM-3", "其他", "MOBILE_HAZARD", null, AlertStatuses.PENDING_CONFIRM, 3);
        seedInspection("ALM-4", "设备防碰撞", "RULE-COL-01", "COLLISION:EV_01", AlertStatuses.PENDING_CONFIRM, 4);
        seedInspection("ALM-5", "安全巡检", null, "X:EV_01", AlertStatuses.CANCELLED, 5);

        assertThat(ids(repository.findInspectionCandidates(null))).containsExactly("ALM-1", "ALM-2", "ALM-3");
        assertThat(ids(repository.findInspectionCandidates("EV_01"))).containsExactly("ALM-1");
        assertThat(ids(repository.findInspectionCandidates("MOBILE_HAZARD:EVX01"))).containsExactly("ALM-2");
        assertThat(repository.findInspectionCandidates("NONE")).isEmpty();
        // 与改造前“全表读出再过滤”的口径一致
        assertThat(repository.filter(AlertQuery.fromParameters(java.util.Map.of(), 1, 20))).hasSize(4);
    }

    // ---------- 辅助 ----------

    private void assertAssignedExactlyOnce(List<Object> outcomes) {
        List<DemoAlert> succeeded = outcomes.stream().filter(DemoAlert.class::isInstance)
                .map(DemoAlert.class::cast).toList();
        List<Object> rejected = outcomes.stream().filter(o -> !(o instanceof DemoAlert)).toList();
        assertThat(succeeded).as("只能有一次派单成功：%s", outcomes).hasSize(1);
        assertThat(rejected).hasSize(1);
        assertConflict(rejected.get(0));

        DemoAlert stored = repository.findById(ALERT_ID).orElseThrow();
        assertThat(stored.assigneeUserCode).isEqualTo(succeeded.get(0).assigneeUserCode);
        List<TimelineEvent> assigned = stored.timeline.stream()
                .filter(e -> AlertTimelineEventTypes.ASSIGNED.equals(e.eventType())).toList();
        assertThat(assigned).hasSize(1);
        String name = new DemoMasterData().user(stored.assigneeUserCode).name();
        assertThat(assigned.get(0).text()).contains(name);
    }

    private static void assertConflict(Object outcome) {
        assertThat(outcome).isInstanceOfSatisfying(ApiException.class, ex -> {
            assertThat(ex.status().value()).isEqualTo(409);
            assertThat(ex.getMessage()).contains("当前状态：待处理");
        });
    }

    /** 两个操作人从同一起跑线出发，返回各自的结果或异常。 */
    private List<Object> race(Callable<DemoAlert> first, Callable<DemoAlert> second) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        List<Future<Object>> futures = new ArrayList<>();
        for (Callable<DemoAlert> action : List.of(first, second)) {
            futures.add(pool.submit(capture(() -> {
                start.await(5, TimeUnit.SECONDS);
                return action.call();
            })));
        }
        List<Object> outcomes = new ArrayList<>();
        for (Future<Object> future : futures) {
            outcomes.add(future.get(HANG_LIMIT_SEC, TimeUnit.SECONDS));
        }
        return outcomes;
    }

    private static Callable<Object> capture(Callable<DemoAlert> action) {
        return () -> {
            try {
                return action.call();
            } catch (Exception ex) {
                return ex;
            }
        };
    }

    private AlertService service(KeyedLock keyedLock) {
        return new AlertService(repository, new IdempotencyService(null, 60L),
                new DemoUserProperties("USR-001", "李娜", "安全员", "安全管理组", "白班", true),
                new DemoMasterData(), CLOCK, mock(AlertChangeNotifier.class), () -> "ALM-X", txManager, keyedLock);
    }

    private static DemoAlert assignThenHold(AlertService service, String userCode) {
        DemoAlert assigned = service.assign(ALERT_ID, assignTo(userCode), null);
        pause(400);
        return assigned;
    }

    private static AssignRequest assignTo(String userCode) {
        return new AssignRequest(null, userCode, null, "普通", 15, null, null, null);
    }

    private void seed(String statusCode) {
        save(baseAlert(ALERT_ID, statusCode, 0));
    }

    private void seedTarget(String id, String target, String dedupKey, String statusCode, int minutesAgo) {
        DemoAlert alert = baseAlert(id, statusCode, minutesAgo);
        alert.target = target;
        alert.dedupKey = dedupKey;
        save(alert);
    }

    private void seedInspection(String id, String source, String ruleId, String dedupKey, String statusCode, int minutesAgo) {
        DemoAlert alert = baseAlert(id, statusCode, minutesAgo);
        alert.source = source;
        alert.ruleId = ruleId;
        alert.dedupKey = dedupKey;
        save(alert);
    }

    private void save(DemoAlert alert) {
        new TransactionTemplate(txManager).executeWithoutResult(s -> repository.save(alert));
    }

    private static DemoAlert baseAlert(String id, String statusCode, int minutesAgo) {
        OffsetDateTime at = OffsetDateTime.now(CLOCK).minusMinutes(minutesAgo);
        DemoAlert alert = new DemoAlert();
        alert.id = id;
        alert.title = "人员进入危险区域";
        alert.source = "人员安全";
        alert.eventType = "危险区域闯入";
        alert.riskCode = RiskLevels.SEVERE;
        alert.statusCode = statusCode;
        alert.area = "装卸区 A";
        alert.target = "赵磊";
        alert.assignee = "待分配";
        alert.occurredAt = at;
        alert.updatedAt = at;
        alert.linkage = List.of();
        alert.timeline = List.of(TimelineEvent.event(at, "10:00:00", "生成告警", "active",
                AlertTimelineEventTypes.CREATED, 1));
        return alert;
    }

    private static List<String> ids(List<DemoAlert> alerts) {
        return alerts.stream().map(a -> a.id).toList();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
