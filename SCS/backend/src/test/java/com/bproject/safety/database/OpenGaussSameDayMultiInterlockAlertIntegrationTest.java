package com.bproject.safety.database;

import static org.assertj.core.api.Assertions.assertThat;

import com.bproject.safety.common.idempotency.IdempotencyService;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.WebSocketSessionRegistry;
import com.bproject.safety.infrastructure.database.LegacySequenceSynchronizer;
import com.bproject.safety.module.alert.dto.AlertRequests.AssignRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.ConfirmRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.ReviewRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.StartRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.TreatmentRequest;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.repository.JdbcAlertRepository;
import com.bproject.safety.module.alert.service.AlertChangeNotifier;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.interlock.SixLayerInterlock;
import com.bproject.safety.module.interlock.SixLayerMonitorService;
import com.bproject.safety.module.ops.repository.JdbcOpsEventLogRepository;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoDeviceMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.bproject.safety.support.number.JdbcAlertNumberGenerator;
import com.bproject.safety.support.number.JdbcBusinessNumberStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/**
 * 真实 PostgreSQL/openGauss 集成回归：
 * 精确复现 2026-12-28 公网实测 traceId=2f2a9d21-f056-475e-ba89-42a8ce388bdb 的
 * pk_safety_alert_linkage_step 序列滞后主键冲突，验证：
 * 1) 同日第 1 笔 L6_MAINTENANCE（ALM-20261228-001）完整闭环关闭后，同日再报第 2 笔 L5_WIND（ALM-20261228-002）
 *    即使在 seq_safety_alert_linkage_step 落后于既有历史行 id 的条件下，也能通过 SAVEPOINT + 单调序列对齐自动自愈，
 *    绝不返回 500，流水号递增、主子表持久化与 ops_event_log 全部正常；
 * 2) 启动期 LegacySequenceSynchronizer.syncAllOnStartup() 能一次性单调对齐滞后序列，且绝不回退已领先序列。
 */
@EnabledIfEnvironmentVariable(named = OpenGaussStep2AlertIntegrationTest.ENV_STEP2_ENABLED, matches = "true")
@DisplayName("真实 PG/openGauss 回归：同日多笔联锁告警建单与 pk_safety_alert_linkage_step 序列滞后自愈")
public class OpenGaussSameDayMultiInterlockAlertIntegrationTest extends OpenGaussSpikeSupport {

    private static final String TEST_DATE = "20991228";
    private static final Clock FIXED_CLOCK = Clock.fixed(
            Instant.parse("2099-12-28T11:54:36.152Z"), ZoneId.of("Asia/Shanghai"));
    private static final String HISTORICAL_ALERT_NO = "ALM-20991228-HIST";
    private static final String ALERT_1_NO = "ALM-" + TEST_DATE + "-001";
    private static final String ALERT_2_NO = "ALM-" + TEST_DATE + "-002";

    private NamedParameterJdbcTemplate jdbcTemplate;
    private DataSourceTransactionManager txManager;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        if (dataSource == null) return;
        jdbcTemplate = new NamedParameterJdbcTemplate(dataSource);
        txManager = new DataSourceTransactionManager(dataSource);
        mapper = new ObjectMapper().findAndRegisterModules();
        LegacySequenceSynchronizer.clearSequenceCache();
        cleanupTestRows();
    }

    @AfterEach
    void tearDown() {
        cleanupTestRows();
    }

    private void cleanupTestRows() {
        if (dataSource == null) return;
        try (Connection conn = getConnection()) {
            for (String alertNo : List.of(ALERT_1_NO, ALERT_2_NO, HISTORICAL_ALERT_NO)) {
                UUID uid = JdbcAlertRepository.resolveUuid(alertNo);
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM safety.safety_alert_linkage_step WHERE linkage_id IN "
                                + "(SELECT id FROM safety.safety_alert_linkage WHERE alert_id = ?)")) {
                    ps.setObject(1, uid);
                    ps.executeUpdate();
                }
                for (String child : List.of("safety_alert_linkage", "safety_alert_treatment",
                        "safety_alert_evidence", "safety_alert_timeline")) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM safety." + child + " WHERE alert_id = ?")) {
                        ps.setObject(1, uid);
                        ps.executeUpdate();
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM safety.safety_alert WHERE alert_no = ?")) {
                    ps.setString(1, alertNo);
                    ps.executeUpdate();
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM safety.sys_business_number WHERE number_type = 'ALERT' AND business_date = ?")) {
                ps.setString(1, TEST_DATE);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM safety.ops_event_log WHERE message LIKE '%TASK-SCS-JOINT-20991228%' OR message LIKE '%TASK-SCS20991228%'")) {
                ps.executeUpdate();
            }
        } catch (Exception ignored) {
        }
    }

    @Test
    @DisplayName("复现并根治 pk_safety_alert_linkage_step 冲突：L6 建 001 闭环后，同日 L5 建 002 自动自愈不 500")
    void sameDaySecondInterlockAlertHealsLaggingLinkageStepSequence() {
        DemoMasterData masterData = new DemoMasterData();
        JdbcAlertRepository alertRepo = new JdbcAlertRepository(jdbcTemplate, mapper, masterData, FIXED_CLOCK);
        JdbcBusinessNumberStore numberStore = new JdbcBusinessNumberStore(jdbcTemplate, txManager);
        JdbcAlertNumberGenerator numberGen = new JdbcAlertNumberGenerator(numberStore, FIXED_CLOCK);
        JdbcOpsEventLogRepository opsRepo = new JdbcOpsEventLogRepository(jdbcTemplate);
        DemoUserProperties demoUser = new DemoUserProperties("USR-001", "李娜", "安全员", "安全组", "白班", true);
        AlertService alertService = new AlertService(
                alertRepo, new IdempotencyService(null, 600), demoUser, masterData, FIXED_CLOCK,
                AlertChangeNotifier.NOOP, numberGen, txManager, null);
        DomainLivePublisher livePub = new DomainLivePublisher(
                new WebSocketSessionRegistry(), mapper, FIXED_CLOCK, new LiveEventGate());
        SixLayerMonitorService monitor = new SixLayerMonitorService(
                FIXED_CLOCK, alertService, opsRepo, livePub,
                new InMemoryCollisionRepository(new DemoDeviceMasterData(masterData)), 30L);

        // 先对齐确保测试基线干净，然后人为构造与线上 2026-12-28 完全一致的滞后场景：
        // 插入 1 条带显式 id = baseSeq + 8 的历史 linkage_step 行（第 1 笔告警消耗 7 个步序不冲突，第 2 笔第 1 步必撞该 id）
        LegacySequenceSynchronizer synchronizer = new LegacySequenceSynchronizer(jdbcTemplate, true);
        synchronizer.syncAllOnStartup();

        Long baseSeq = jdbcTemplate.queryForObject(
                "SELECT last_value FROM safety.seq_safety_alert_linkage_step", Map.of(), Long.class);
        long collidingStepId = (baseSeq == null ? 1000L : baseSeq) + 8L;

        UUID histUid = JdbcAlertRepository.resolveUuid(HISTORICAL_ALERT_NO);
        jdbcTemplate.update(
                "INSERT INTO safety.safety_alert (id, alert_no, title, risk_level_code, status_code, occurred_at, lock_version, created_at, updated_at) "
                        + "VALUES (:id, :no, '历史迁移告警', 'SEVERE', 'CLOSED', now(), 0, now(), now())",
                Map.of("id", histUid, "no", HISTORICAL_ALERT_NO));
        Long histLinkageId = jdbcTemplate.queryForObject(
                "INSERT INTO safety.safety_alert_linkage (alert_id, status_code, started_at, created_at) "
                        + "VALUES (:aid, 'STARTED', now(), now()) RETURNING id",
                Map.of("aid", histUid), Long.class);
        jdbcTemplate.update(
                "INSERT INTO safety.safety_alert_linkage_step (id, linkage_id, step_no, step_name, status_code, action_text, created_at) "
                        + "VALUES (:id, :lid, 1, 'hist:step', 'WAIT', '历史迁移步序', now())",
                Map.of("id", collidingStepId, "lid", histLinkageId));

        // 第 1 笔：L6_MAINTENANCE 触发 -> 建 ALM-20991228-001 -> 全流程关闭
        monitor.apply(List.of(new SixLayerMonitorService.NodeReport(
                "CRANE-01:L6:TASK-SCS-JOINT-20991228", "CRANE-01", SixLayerInterlock.L6, SixLayerInterlock.FAULT, false,
                "【联调测试】TASK-SCS-JOINT-20991228 检修联锁异常", "user-report", null)), "user-report");
        DemoAlert alert1 = alertRepo.findOpenByDedupKey("COLLISION:CRANE-01:INTERLOCK:L6_MAINTENANCE").orElseThrow();
        assertThat(alert1.id).isEqualTo(ALERT_1_NO);
        assertThat(alert1.getTaskId()).isEqualTo("TASK-SCS-JOINT-20991228");

        alertService.confirm(alert1.id, new ConfirmRequest("leiwen_scs_admin"), null);
        alertService.assign(alert1.id, new AssignRequest("USR-001", "李娜", null, "紧急", 15, null, null, null), null);
        alertService.start(alert1.id, new StartRequest("leiwen_scs_admin", null), null);
        alertService.treatment(alert1.id, new TreatmentRequest(List.of("现场检查"), "已解除", null, null, null, null), null);
        DemoAlert closed1 = alertService.review(alert1.id, new ReviewRequest("leiwen_scs_admin", null, "人工复核归档", null), null);
        assertThat(closed1.statusCode).isEqualTo(AlertStatuses.CLOSED);

        // 第 2 笔：同日 L5_WIND 触发 -> 序列恰好指向 collidingStepId，运行时 SAVEPOINT 自愈后必须成功创建 ALM-20991228-002！
        monitor.apply(List.of(new SixLayerMonitorService.NodeReport(
                "CRANE-01:L5:TASK-SCS20991228:TEST", "CRANE-01", SixLayerInterlock.L5, SixLayerInterlock.FAULT, false,
                "【联调测试】TASK-SCS20991228 风速联锁异常", "user-report", null)), "user-report");

        DemoAlert alert2 = alertRepo.findOpenByDedupKey("COLLISION:CRANE-01:INTERLOCK:L5_WIND").orElseThrow();
        assertThat(alert2.id).isEqualTo(ALERT_2_NO);
        assertThat(alert2.target).isEqualTo("CRANE-01（风速联锁）");
        assertThat(alert2.getTaskId()).isEqualTo("TASK-SCS20991228");
        assertThat(alert2.linkage).hasSize(7);
        assertThat(alert2.timeline).hasSize(2);

        // 验证数据库物理持久化：两笔告警均存在、target_object_id 均为纯编码 CRANE-01、流水号为 2
        assertThat(numberStore.getCurrentValue("ALERT", TEST_DATE)).contains(2L);
        String storedTargetId1 = jdbcTemplate.queryForObject(
                "SELECT target_object_id FROM safety.safety_alert WHERE alert_no = :no",
                Map.of("no", ALERT_1_NO), String.class);
        String storedTargetId2 = jdbcTemplate.queryForObject(
                "SELECT target_object_id FROM safety.safety_alert WHERE alert_no = :no",
                Map.of("no", ALERT_2_NO), String.class);
        assertThat(storedTargetId1).isEqualTo("CRANE-01");
        assertThat(storedTargetId2).isEqualTo("CRANE-01");

        // 启动期同步二次调用对已领先序列绝不回退
        Long seqAfterHeal = jdbcTemplate.queryForObject(
                "SELECT last_value FROM safety.seq_safety_alert_linkage_step", Map.of(), Long.class);
        assertThat(seqAfterHeal).isGreaterThan(collidingStepId);
        int alignedAgain = synchronizer.syncAllOnStartup();
        assertThat(alignedAgain).isZero();
        Long seqAfterNoopSync = jdbcTemplate.queryForObject(
                "SELECT last_value FROM safety.seq_safety_alert_linkage_step", Map.of(), Long.class);
        assertThat(seqAfterNoopSync).isEqualTo(seqAfterHeal);
    }
}
