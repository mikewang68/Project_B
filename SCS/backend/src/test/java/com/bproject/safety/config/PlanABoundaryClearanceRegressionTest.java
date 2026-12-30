package com.bproject.safety.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.error.ErrorCodes;
import com.bproject.safety.common.idempotency.IdempotencyService;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.web.MediaUrlValidator;
import com.bproject.safety.controller.MetaController;
import com.bproject.safety.infrastructure.health.ReadinessAggregator;
import com.bproject.safety.module.ai.repository.JdbcAiEventRepository;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertPhoto;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.LinkageStep;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.model.TreatmentRecord;
import com.bproject.safety.module.alert.repository.AlertQuery;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.alert.repository.JdbcAlertRepository;
import com.bproject.safety.module.alert.service.AlertChangeNotifier;
import com.bproject.safety.module.alert.service.AlertNumberGenerator;
import com.bproject.safety.module.alert.service.AlertPhotoStore;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.alert.service.JdbcAlertPhotoStore;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.collision.repository.JdbcCollisionRepository;
import com.bproject.safety.module.collision.service.CollisionService;
import com.bproject.safety.module.collision.service.CollisionService.ExternalDeviceState;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.InMemoryFenceRepository;
import com.bproject.safety.module.fence.service.EquipmentZoneStatusService;
import com.bproject.safety.module.ops.service.OpsInventory;
import com.bproject.safety.module.personnel.model.BraceletStatuses;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.personnel.model.PersonRiskLevels;
import com.bproject.safety.module.personnel.model.PersonStatuses;
import com.bproject.safety.module.personnel.repository.InMemoryPersonnelRepository;
import com.bproject.safety.module.personnel.repository.JdbcPersonnelRepository;
import com.bproject.safety.module.personnel.service.PersonnelPositionService;
import com.bproject.safety.module.personnel.service.PersonnelService;
import com.bproject.safety.module.personnel.service.PersonnelZoneRiskService;
import com.bproject.safety.module.platform.IamDirectoryClient;
import com.bproject.safety.module.platform.SysEffectiveConfigClient;
import com.bproject.safety.module.psms.PsmsIntegrationController;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevocationRecord;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevokePermitInput;
import com.bproject.safety.module.psms.PsmsIntegrationProperties;
import com.bproject.safety.module.psms.PsmsRevocationOutboxService;
import com.bproject.safety.module.psms.PsmsScopeValidator;
import com.bproject.safety.module.rule.dto.RuleRequests.ConflictIgnoreRequest;
import com.bproject.safety.module.rule.model.DemoRule;
import com.bproject.safety.module.rule.model.RuleStatuses;
import com.bproject.safety.module.rule.repository.InMemoryRuleConflictIgnoreStore;
import com.bproject.safety.module.rule.repository.InMemoryRuleRepository;
import com.bproject.safety.module.rule.repository.JdbcRuleConflictIgnoreStore;
import com.bproject.safety.module.rule.service.RuleService;
import com.bproject.safety.support.concurrency.KeyedLock;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoDeviceMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.util.PGobject;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * SCS 方案 A 深度边界清零修复（9 条必修 P1 + 5 条低成本 P2）专项回归测试集：
 * 包含 H2 PostgreSQL 兼容库 + {@link ScsScopedJdbcTemplate} / {@link ScsScopedSql} / {@link JdbcAlertRepository}
 * 交叉契约断言与开启安全（{@code app.security.enabled=true} + {@code simulator-enabled=false}）的 MockMvc 端到端断言。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.security.enabled=true",
        "app.security.browser-sso-only=false",
        "app.security.api-key=plan-a-shared-machine-key-0123456789abcdef",
        "app.security.jwt-secret=plan-a-hs256-jwt-secret-0123456789abcdefghij",
        "app.security.jwt-issuer=iam",
        "app.demo.seed-enabled=true",
        "app.demo.simulator-enabled=false",
        "app.psms-integration.enabled=true",
        "app.psms-integration.project-id=PROJECT_B",
        "app.psms-integration.region-id=SHEN_TIE",
        "app.psms-integration.site-id=SITE-ZSB-01",
        "app.psms-integration.inbound-service-token=psms-inbound-test-token-0123456789abcdef",
        "app.psms-integration.revocation-max-attempts=1"
})
@DisplayName("SCS 方案 A：9 条 P1 + 5 条 P2 深度边界清零全链路回归测试")
class PlanABoundaryClearanceRegressionTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String JWT_SECRET = "plan-a-hs256-jwt-secret-0123456789abcdefghij";
    private static final ScopeTriple SCOPE_SHENTIE = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
    private static final ScopeTriple SCOPE_OTHER_PROJECT = new ScopeTriple("PROJECT_C", "SITE_C1", "SCS");
    private static final ScopeTriple SCOPE_OTHER_REGION = new ScopeTriple("PROJECT_B", "XIZANG_TIE", "SCS");

    /** 最小合法 1x1 PNG 二进制字节（67 bytes） */
    private static final byte[] MINIMAL_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private SecurityInterceptor securityInterceptor;
    @Autowired private PsmsIntegrationController psmsController;
    @Autowired private PsmsScopeValidator psmsScopeValidator;
    @Autowired private OpsInventory opsInventory;

    @MockBean private ReadinessAggregator readinessAggregator;

    @BeforeEach
    void setUp() {
        ScsDatabaseSchemas.resetDefaults();
        ScsDatabaseSchemas.configure("safety", "safety");
        securityInterceptor.setBrowserSsoOnly(false);
        securityInterceptor.configureDtsIntegration(false, "");
        securityInterceptor.configureDtsAllowedScopes("PROJECT_B", "SHEN_TIE", "");
    }

    @AfterEach
    void tearDown() {
        securityInterceptor.setBrowserSsoOnly(false);
        securityInterceptor.configureDtsIntegration(false, "");
        securityInterceptor.configureDtsAllowedScopes("PROJECT_B", "SHEN_TIE", "");
        ScsRequestActor.clear();
        RequestContextHolder.resetRequestAttributes();
        ScsDatabaseSchemas.resetDefaults();
    }

    // ==================== P1-01：具名机器源跨模块 SQL AND 1=0 互盲清零 ====================

    @Test
    @DisplayName("P1-01：具名机器源（UWB 仅绑 PERSONNEL / PLC 仅绑 COLLISION）经 ScsScopedJdbcTemplate 双向联动激活设备动态禁区告警，且严守多租户边界")
    void p101NamedMachineCrossModuleJdbcLinkageWithoutMutualBlindness() {
        DataSource rawDs = newH2DataSource("p101");
        DataSource pgDs = wrapH2PgCompatDataSource(rawDs);
        JdbcTemplate h2 = new JdbcTemplate(pgDs);
        h2.execute("CREATE SCHEMA safety");
        createH2AlertAndAiTables(h2);
        h2.execute("""
                CREATE TABLE safety.collision_device (
                    device_code VARCHAR(64) PRIMARY KEY,
                    device_name VARCHAR(128),
                    device_type VARCHAR(64),
                    area_code VARCHAR(64),
                    status_code VARCHAR(64),
                    speed DOUBLE PRECISION DEFAULT 0,
                    direction VARCHAR(64),
                    control_status VARCHAR(64),
                    communication_status VARCHAR(64),
                    radar_status VARCHAR(64),
                    risk_level_code VARCHAR(32),
                    sensor_health_code VARCHAR(32),
                    related_device_code VARCHAR(64),
                    pos_x DOUBLE PRECISION,
                    pos_y DOUBLE PRECISION,
                    last_updated_at TIMESTAMP WITH TIME ZONE,
                    is_deleted BOOLEAN DEFAULT FALSE,
                    created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
                    project_id VARCHAR(64),
                    region_id VARCHAR(64),
                    subsystem_code VARCHAR(32)
                )
                """);
        h2.execute("""
                CREATE TABLE safety.safety_personnel (
                    personnel_code VARCHAR(64) PRIMARY KEY,
                    job_no VARCHAR(64),
                    person_name VARCHAR(128),
                    team_code VARCHAR(64),
                    area_code VARCHAR(64),
                    bracelet_code VARCHAR(64),
                    battery_pct INT DEFAULT 90,
                    online_status_code VARCHAR(32),
                    bracelet_status_code VARCHAR(32),
                    person_risk_code VARCHAR(32),
                    positioning_quality VARCHAR(32),
                    pos_x DOUBLE PRECISION,
                    pos_y DOUBLE PRECISION,
                    coordinate_text VARCHAR(128),
                    last_seen_at TIMESTAMP WITH TIME ZONE,
                    enabled BOOLEAN DEFAULT TRUE,
                    is_deleted BOOLEAN DEFAULT FALSE,
                    created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
                    project_id VARCHAR(64),
                    region_id VARCHAR(64),
                    subsystem_code VARCHAR(32)
                )
                """);

        // 租户 A（PROJECT_B/SHEN_TIE）：运行中门吊 CRANE-01（位于 [20,20]）+ 在线人员 P-01
        h2.update("""
                INSERT INTO safety.collision_device (
                    device_code, device_name, device_type, area_code, status_code, speed,
                    pos_x, pos_y, is_deleted, project_id, region_id, subsystem_code
                ) VALUES ('CRANE-01', '1号门吊', '龙门吊', 'AREA-CRANE', '作业中', 1.2, 20.0, 20.0, false, 'PROJECT_B', 'SHEN_TIE', 'SCS')
                """);
        // 租户 B（PROJECT_C/SITE_C1）：另一租户运行中门吊 CRANE-C99（位于 [70,70]）+ 在线人员 P-C99
        h2.update("""
                INSERT INTO safety.collision_device (
                    device_code, device_name, device_type, area_code, status_code, speed,
                    pos_x, pos_y, is_deleted, project_id, region_id, subsystem_code
                ) VALUES ('CRANE-C99', 'C站门吊', '龙门吊', 'AREA-CRANE', '作业中', 1.5, 70.0, 70.0, false, 'PROJECT_C', 'SITE_C1', 'SCS')
                """);
        h2.update("""
                INSERT INTO safety.safety_personnel (
                    personnel_code, job_no, person_name, team_code, area_code, bracelet_code,
                    battery_pct, online_status_code, bracelet_status_code, person_risk_code,
                    pos_x, pos_y, is_deleted, project_id, region_id, subsystem_code
                ) VALUES ('P-01', 'ST-001', '张伟', 'TEAM-01', 'AREA-CRANE', 'WB-01', 95, 'ONLINE', 'ONLINE', 'NORMAL', 5.0, 5.0, false, 'PROJECT_B', 'SHEN_TIE', 'SCS')
                """);
        h2.update("""
                INSERT INTO safety.safety_personnel (
                    personnel_code, job_no, person_name, team_code, area_code, bracelet_code,
                    battery_pct, online_status_code, bracelet_status_code, person_risk_code,
                    pos_x, pos_y, is_deleted, project_id, region_id, subsystem_code
                ) VALUES ('P-C99', 'C-099', '外站人员', 'TEAM-01', 'AREA-CRANE', 'WB-99', 95, 'ONLINE', 'ONLINE', 'NORMAL', 20.0, 20.0, false, 'PROJECT_C', 'SITE_C1', 'SCS')
                """);

        Clock clock = Clock.fixed(Instant.parse("2026-12-27T02:00:00Z"), ZONE);
        DemoMasterData masterData = new DemoMasterData();
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(pgDs);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(pgDs));

        JdbcCollisionRepository jdbcCollisionRepo = new JdbcCollisionRepository(named, masterData, clock);
        JdbcPersonnelRepository jdbcPersonnelRepo = new JdbcPersonnelRepository(named, masterData, clock);
        JdbcAlertRepository jdbcAlertRepo = new JdbcAlertRepository(named, mapper, masterData, clock);
        InMemoryFenceRepository fenceRepo = new InMemoryFenceRepository();

        // 两个「设备区域」动态电子围栏：FENCE-EQ-ST（覆盖 [15..25, 15..25]）与 FENCE-EQ-FOREIGN（覆盖 [65..75, 65..75]，仅外租户 CRANE-C99 在其中）
        DemoFence eqFenceSt = new DemoFence();
        eqFenceSt.id = "FENCE-EQ-ST";
        eqFenceSt.name = "深铁1号门吊动态禁区";
        eqFenceSt.kind = EquipmentZoneStatusService.EQUIPMENT_KIND;
        eqFenceSt.area = "龙门吊作业区";
        eqFenceSt.version = "v1.0";
        eqFenceSt.riskCode = RiskLevels.URGENT;
        eqFenceSt.statusCode = FenceStatuses.EFFECTIVE;
        eqFenceSt.polygon = List.of(new FencePoint(15, 15), new FencePoint(25, 15), new FencePoint(25, 25), new FencePoint(15, 25));
        fenceRepo.save(eqFenceSt);

        DemoFence eqFenceForeign = new DemoFence();
        eqFenceForeign.id = "FENCE-EQ-FOREIGN";
        eqFenceForeign.name = "外站设备区域围栏";
        eqFenceForeign.kind = EquipmentZoneStatusService.EQUIPMENT_KIND;
        eqFenceForeign.area = "龙门吊作业区";
        eqFenceForeign.version = "v1.0";
        eqFenceForeign.riskCode = RiskLevels.URGENT;
        eqFenceForeign.statusCode = FenceStatuses.EFFECTIVE;
        eqFenceForeign.polygon = List.of(new FencePoint(65, 65), new FencePoint(75, 65), new FencePoint(75, 75), new FencePoint(65, 75));
        fenceRepo.save(eqFenceForeign);

        EquipmentZoneStatusService eqZoneStatus = new EquipmentZoneStatusService(jdbcCollisionRepo);
        PersonnelZoneRiskService zoneRisk = new PersonnelZoneRiskService(fenceRepo, clock, 15L);
        zoneRisk.setEquipmentZoneStatus(eqZoneStatus);
        DomainLivePublisher publisher = mock(DomainLivePublisher.class);
        LiveEventGate gate = new LiveEventGate();
        AtomicInteger seq = new AtomicInteger(100);
        DataSourceTransactionManager txMgr = new DataSourceTransactionManager(pgDs);
        AlertService jdbcAlertService = newAlertService(
                jdbcAlertRepo, clock, () -> "ALM-20261227-" + seq.incrementAndGet(), txMgr);

        PersonnelPositionService posService = new PersonnelPositionService(jdbcPersonnelRepo, publisher, clock);
        ReflectionTestUtils.setField(posService, "zoneRisk", zoneRisk);
        ReflectionTestUtils.setField(posService, "alertService", jdbcAlertService);
        ReflectionTestUtils.setField(posService, "centralReferences", new ScsScopedReferenceData(named));

        // 1. 正向验证：UWB 具名机器源（仅绑定 PERSONNEL:[P-01]，无 COLLISION 对象）上报 P-01 进入 [20,20]
        ScsMachineRegistry.Binding uwbMachine = mockBinding(
                "uwb-shentie-01", SCOPE_SHENTIE,
                Set.of("/api/v1/ingest/person-position"),
                Map.of(ScsCentralScope.Root.PERSONNEL, Set.of("P-01")));
        MockHttpServletRequest uwbReq = new MockHttpServletRequest("POST", "/api/v1/ingest/person-position");
        ScsMachineRegistry.bind(uwbReq, uwbMachine);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(uwbReq));

        // 非背景作用域直查 COLLISION 仍严格保持单源对象白名单 AND 1=0
        assertThat(jdbcCollisionRepo.findAll()).isEmpty();
        // EquipmentZoneStatusService.currentDevices() 切入同租户背景作用域后仅查出深铁 CRANE-01，绝不跨租户查出 PROJECT_C 的 CRANE-C99
        assertThat(eqZoneStatus.currentDevices()).extracting(d -> d.id).containsExactly("CRANE-01");
        assertThat(eqZoneStatus.isActive(eqFenceForeign)).isFalse();

        Boolean accepted = tx.execute(s -> posService.apply("P-01", 20.0, 20.0, 90, 0.3));
        assertThat(accepted).isTrue();

        // 切换到深铁安全员视角验证：动态禁区越界告警真实写入 safety_alert 且带完整深铁租户三元组
        bindUser(userContext("u-st", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(SCOPE_SHENTIE), Map.of()));
        assertThat(jdbcAlertRepo.findOpenByDedupKey("PERSON_INTRUSION:P-01:FENCE-EQ-ST"))
                .isPresent()
                .get()
                .satisfies(a -> assertThat(a.riskCode).isEqualTo(RiskLevels.URGENT));

        // 2. 反向验证：先将 CRANE-01 设为「待机」，让 P-01 离开再回到未激活的 [20,20]（此时不报警），
        //    再由仅绑定 COLLISION:[CRANE-01]（无 PERSONNEL 对象）的 PLC 机器源上报 CRANE-01 切换为「作业中」
        h2.update("UPDATE safety.collision_device SET status_code = '待机', speed = 0 WHERE device_code = 'CRANE-01'");
        h2.update("UPDATE safety.safety_alert SET status_code = 'CLOSED'");
        PersonnelZoneRiskService freshZoneRisk = new PersonnelZoneRiskService(fenceRepo, clock, 15L);
        freshZoneRisk.setEquipmentZoneStatus(eqZoneStatus);
        ReflectionTestUtils.setField(posService, "zoneRisk", freshZoneRisk);

        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(uwbReq));
        tx.execute(s -> posService.apply("P-01", 20.0, 20.0, 90, 0.3));
        bindUser(userContext("u-st", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(SCOPE_SHENTIE), Map.of()));
        assertThat(jdbcAlertRepo.findOpenByDedupKey("PERSON_INTRUSION:P-01:FENCE-EQ-ST")).isEmpty();

        ObjectProvider<PersonnelPositionService> posProvider = objectProviderOf(posService);
        CollisionService collisionService = new CollisionService(
                jdbcCollisionRepo, jdbcAlertService, publisher, clock, gate);
        ReflectionTestUtils.setField(collisionService, "personnelPositions", posProvider);

        ScsMachineRegistry.Binding plcMachine = mockBinding(
                "plc-shentie-01", SCOPE_SHENTIE,
                Set.of("/api/v1/ingest/device-state"),
                Map.of(ScsCentralScope.Root.COLLISION, Set.of("CRANE-01")));
        MockHttpServletRequest plcReq = new MockHttpServletRequest("POST", "/api/v1/ingest/device-state");
        ScsMachineRegistry.bind(plcReq, plcMachine);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(plcReq));

        // 非背景作用域直查 PERSONNEL 仍严格返回空（AND 1=0）
        assertThat(jdbcPersonnelRepo.findAll()).isEmpty();

        // PLC 机器源上报设备开机 -> 触发同租户背景作用域 reEvaluateAllOnline() -> 自动为禁区内在线 P-01 生成告警（不触碰外租户 P-C99）
        tx.executeWithoutResult(s -> collisionService.applyExternalState(List.of(
                new ExternalDeviceState("CRANE-01", "作业中", 1.1, "北→南", "正常", "正常", "正常", 20.0, 20.0))));

        bindUser(userContext("u-st", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(SCOPE_SHENTIE), Map.of()));
        assertThat(jdbcAlertRepo.findOpenByDedupKey("PERSON_INTRUSION:P-01:FENCE-EQ-ST")).isPresent();
        bindUser(userContext("u-c", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(SCOPE_OTHER_PROJECT), Map.of()));
        assertThat(jdbcAlertRepo.findAll()).isEmpty();
    }

    // ==================== P1-02：JdbcAlertPhotoStore 双副本共享落库与 24h 孤儿清理 ====================

    @Test
    @DisplayName("P1-02：JdbcAlertPhotoStore 落入 safety.safety_alert_photo 自有表、跨 Pod 共享读写、严格租户隔离并定时回收 >24h 未绑定孤儿照片")
    void p102JdbcAlertPhotoStoreCrossPodPersistenceTenantIsolationAndOrphanCleanup() throws Exception {
        DataSource ds = newH2DataSource("p102");
        new JdbcTemplate(ds).execute("CREATE SCHEMA safety");
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(ds);
        Instant baseNow = Instant.parse("2026-12-27T02:00:00Z");

        // 模拟 Pod A 与 Pod B 两个独立实例连接同一数据库，且完全不触碰 ./data/alert-photos
        JdbcAlertPhotoStore podA = new JdbcAlertPhotoStore(named, Clock.fixed(baseNow, ZONE), true, 24L);
        JdbcAlertPhotoStore podB = new JdbcAlertPhotoStore(named, Clock.fixed(baseNow, ZONE), true, 24L);

        bindUser(userContext("u-st-01", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(SCOPE_SHENTIE), Map.of()));
        ScsRequestActor.set("u-st-01", "深铁巡检员");

        // 1. Pod A 上传两张合法 PNG（1 张后续绑定告警，1 张留作孤儿），拒绝 >1MB 或非法格式
        MockMultipartFile validPng = new MockMultipartFile("file", "hazard.png", "image/png", MINIMAL_PNG);
        AlertPhoto boundPhoto = podA.upload(validPng, null);
        AlertPhoto orphanOldPhoto = podA.upload(validPng, null);

        MockMultipartFile fakeJpg = new MockMultipartFile("file", "evil.jpg", "image/jpeg", "not-an-image".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> podA.upload(fakeJpg, null))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).status().value()).isEqualTo(422));

        // 2. Pod B 跨副本成功解析并绑定到正式告警单 ALM-20261227-888，且读出完整二进制流
        List<AlertPhoto> resolvedOnPodB = podB.resolve(List.of(boundPhoto.id()), null);
        assertThat(resolvedOnPodB).hasSize(1);
        podB.bindToAlert(List.of(boundPhoto.id()), "ALM-20261227-888");
        assertThat(podB.resource(boundPhoto).getContentAsByteArray()).isEqualTo(MINIMAL_PNG);

        // 3. 跨租户（PROJECT_C）访问同一 photoId 一律拒绝（resolve -> 403, resource -> 404）
        bindUser(userContext("u-c-01", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(SCOPE_OTHER_PROJECT), Map.of()));
        ScsRequestActor.set("u-c-01", "外项目人员");
        assertThatThrownBy(() -> podB.resource(boundPhoto))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).status().value()).isEqualTo(404));

        // 4. +23h 上传一张新未绑定照片；推进时钟至 +25h 执行孤儿清理：仅删除 >24h 未绑定的 orphanOldPhoto，保留已绑定照片与 2h 新照片
        bindUser(userContext("u-st-01", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(SCOPE_SHENTIE), Map.of()));
        ScsRequestActor.set("u-st-01", "深铁巡检员");
        JdbcAlertPhotoStore podAt23h = new JdbcAlertPhotoStore(named, Clock.fixed(baseNow.plus(Duration.ofHours(23)), ZONE), false, 24L);
        AlertPhoto orphanFreshPhoto = podAt23h.upload(validPng, null);

        JdbcAlertPhotoStore cleanerAt25h = new JdbcAlertPhotoStore(named, Clock.fixed(baseNow.plus(Duration.ofHours(25)), ZONE), false, 24L);
        int cleaned = cleanerAt25h.cleanupExpiredOrphans();
        assertThat(cleaned).isEqualTo(1);

        assertThat(cleanerAt25h.resource(boundPhoto).getContentAsByteArray()).isEqualTo(MINIMAL_PNG);
        assertThat(cleanerAt25h.resource(orphanFreshPhoto).getContentAsByteArray()).isEqualTo(MINIMAL_PNG);
        assertThatThrownBy(() -> cleanerAt25h.resource(orphanOldPhoto))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).status().value()).isEqualTo(404));
    }

    // ==================== P1-03：DTS 静态入站 Token 服务端固定白名单作用域 ====================

    @Test
    @DisplayName("P1-03：DTS 入站 Token 仅允许访问服务端白名单作用域，客户端篡改 project_id / region_id 或大小写参数冲突一律 403 FORBIDDEN_SCOPE_MISMATCH")
    void p103DtsStaticTokenRejectsClientForgedScopes() throws Exception {
        String dtsToken = "dts-prod-inbound-token-0123456789abcdef";
        securityInterceptor.configureDtsIntegration(true, dtsToken);
        securityInterceptor.configureDtsAllowedScopes("PROJECT_B", "SHEN_TIE", "PROJECT_B:SHEN_TIE");

        // 1. 默认或缺省命中白名单 PROJECT_B/SHEN_TIE -> 200
        mvc.perform(get("/api/v1/safety/dts/alerts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + dtsToken)
                        .param("project_id", "PROJECT_B")
                        .param("region_id", "SHEN_TIE"))
                .andExpect(status().isOk());

        // 2. 客户端尝试篡改 project_id=PROJECT_C 或 region_id=XIZANG_TIE 自铸跨租户上下文 -> 403 FORBIDDEN_SCOPE_MISMATCH
        mvc.perform(get("/api/v1/safety/dts/alerts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + dtsToken)
                        .param("project_id", "PROJECT_C")
                        .param("region_id", "SHEN_TIE"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH));

        mvc.perform(get("/api/v1/alerts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + dtsToken)
                        .param("projectId", "PROJECT_B")
                        .param("regionId", "XIZANG_TIE"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH));

        // 3. snake_case 与 camelCase 参数冲突（防参数污染绕过）-> 403 FORBIDDEN_SCOPE_MISMATCH
        mvc.perform(get("/api/v1/fences")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + dtsToken)
                        .param("project_id", "PROJECT_B")
                        .param("projectId", "PROJECT_C"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH));
    }

    // ==================== P1-04：PSMS 操作端租户门控 + 撤销超时升级告警盖租户戳 ====================

    @Test
    @DisplayName("P1-04：PsmsIntegrationController 全部操作端接口拦截跨租户访问（403），且 PsmsRevocationOutboxService 超时升级 URGENT 告警严格盖上 PSMS 租户三元组")
    void p104PsmsTenantScopeGateAndRevocationEscalationAlertTenantStamp() {
        // 1. 本场站租户（PROJECT_B/SHEN_TIE）允许访问 PSMS 看板、映射、时间轴、发件箱与信号列表
        bindUser(userContext("u-shentie", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(SCOPE_SHENTIE),
                Map.of("SCS:operations", Set.of("VIEW", "CONFIRM"), "SCS:overview", Set.of("VIEW"))));
        assertThat(psmsScopeValidator.isAllowedInCurrentTenantScope()).isTrue();
        assertThat(psmsController.siteMappings()).isNotEmpty();
        assertThat(psmsController.activeOrders(false)).isNotNull();
        assertThat(psmsController.revocationOutbox(false)).isNotNull();
        assertThat(psmsController.listZoneSignals()).isNotNull();

        // 2. 其他项目（PROJECT_C）或同项目其他站场（PROJECT_B/XIZANG_TIE）访问操作端读/写接口全部抛 403 FORBIDDEN_SCOPE_MISMATCH
        for (ScopeTriple foreignScope : List.of(SCOPE_OTHER_PROJECT, SCOPE_OTHER_REGION)) {
            bindUser(userContext("u-foreign", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                    List.of(foreignScope),
                    Map.of("SCS:operations", Set.of("VIEW", "CONFIRM"), "SCS:overview", Set.of("VIEW"))));
            assertThat(psmsScopeValidator.isAllowedInCurrentTenantScope()).isFalse();

            List<Runnable> calls = List.of(
                    () -> psmsController.activeOrders(false),
                    () -> psmsController.timelineByQuery("WO-001"),
                    () -> psmsController.timelineByPath("WO-001"),
                    () -> psmsController.siteMappings(),
                    () -> psmsController.revokePermit("PERMIT-01", new RevokePermitInput(
                            "EV-1", "跨站越权撤单", "NONE", "u-foreign", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")),
                    () -> psmsController.revocationOutbox(false),
                    () -> psmsController.dispatchRevocationOutbox(),
                    () -> psmsController.listZoneSignals()
            );
            for (Runnable call : calls) {
                assertThatThrownBy(call::run)
                        .isInstanceOf(ApiException.class)
                        .satisfies(ex -> {
                            ApiException apiEx = (ApiException) ex;
                            assertThat(apiEx.status().value()).isEqualTo(403);
                            assertThat(apiEx.code()).isEqualTo(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH);
                        });
            }
        }

        // 3. 后台无请求线程上下文时，撤销回执超限触发 escalateLocked() 生成的 URGENT 告警在真库中必须带 (PROJECT_B, SHEN_TIE, SCS) 归属戳
        RequestContextHolder.resetRequestAttributes();
        DataSource pgDs = wrapH2PgCompatDataSource(newH2DataSource("p104_outbox"));
        JdbcTemplate h2 = new JdbcTemplate(pgDs);
        h2.execute("CREATE SCHEMA safety");
        createH2AlertAndAiTables(h2);
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(pgDs);
        DataSourceTransactionManager txMgr = new DataSourceTransactionManager(pgDs);
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T03:00:00Z"), ZONE);
        JdbcAlertRepository jdbcAlertRepo = new JdbcAlertRepository(named, mapper, new DemoMasterData(), clock);
        AlertService jdbcAlertService = newAlertService(
                jdbcAlertRepo, clock, () -> "ALM-20261227-901", txMgr);

        PsmsIntegrationProperties props = new PsmsIntegrationProperties();
        props.setEnabled(true);
        props.setProjectId("PROJECT_B");
        props.setRegionId("SHEN_TIE");
        props.setSiteId("SITE-ZSB-01");
        props.setRevocationMaxAttempts(1);
        // 未配置 revocationCallbackUrl 且 maxAttempts=1：首次投递立即进入 ESCALATED 并生成超时升级告警
        props.setRevocationCallbackUrl("");

        PsmsRevocationOutboxService outbox = new PsmsRevocationOutboxService(props, mapper, clock);
        ReflectionTestUtils.setField(outbox, "alertService", jdbcAlertService);

        var view = outbox.enqueueAndAttempt(new RevocationRecord(
                "REV-EV-20261227-01", "TASK-STEEL-01", "PERMIT-20261227-01", 2,
                "A1", "POS-01", "UNLOAD", "REVOKED", "SAFETY_INTRUSION",
                "2026-12-27T11:00:00+08:00", "人员闯入红区自动撤回许可", "ALM-001", "scs-auto"));
        assertThat(view.deliveryState()).isEqualTo("ESCALATED");
        assertThat(view.alertId()).isEqualTo("ALM-20261227-901");

        // 核验数据库原表三元组列均已精确盖戳，深铁 SCOPED 安全员可见、PROJECT_C 不可见
        Map<String, Object> rawRow = h2.queryForMap(
                "SELECT project_id, region_id, subsystem_code, risk_level_code FROM safety.safety_alert WHERE alert_no = 'ALM-20261227-901'");
        assertThat(rawRow.get("project_id")).isEqualTo("PROJECT_B");
        assertThat(rawRow.get("region_id")).isEqualTo("SHEN_TIE");
        assertThat(rawRow.get("subsystem_code")).isEqualTo("SCS");
        assertThat(rawRow.get("risk_level_code")).isEqualTo("URGENT");

        bindUser(userContext("u-shentie", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(SCOPE_SHENTIE), Map.of()));
        assertThat(jdbcAlertRepo.findById("ALM-20261227-901")).isPresent();
        bindUser(userContext("u-c", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(SCOPE_OTHER_PROJECT), Map.of()));
        assertThat(jdbcAlertRepo.findById("ALM-20261227-901")).isEmpty();
    }

    @Test
    @DisplayName("JDBC：处置备注与附件落库后可完整读回，状态分组筛选在 SQL 层生效")
    void jdbcTreatmentNoteRoundTripAndStatusGroups() {
        DataSource pgDs = wrapH2PgCompatDataSource(newH2DataSource("treatment-note"));
        JdbcTemplate h2 = new JdbcTemplate(pgDs);
        h2.execute("CREATE SCHEMA safety");
        createH2AlertAndAiTables(h2);
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T04:00:00Z"), ZONE);
        JdbcAlertRepository repo = new JdbcAlertRepository(
                new NamedParameterJdbcTemplate(pgDs), mapper, new DemoMasterData(), clock);

        List<String> statuses = List.of(AlertStatuses.PENDING_CONFIRM, AlertStatuses.PROCESSING,
                AlertStatuses.PENDING_REVIEW, AlertStatuses.CLOSED);
        for (int i = 0; i < statuses.size(); i++) {
            DemoAlert alert = new DemoAlert();
            alert.id = "ALM-20261227-20" + i;
            alert.title = "状态分组";
            alert.source = "人员安全";
            alert.eventType = "人员越界";
            alert.riskCode = RiskLevels.WARNING;
            alert.statusCode = statuses.get(i);
            alert.area = "装卸区 A";
            alert.occurredAt = OffsetDateTime.now(clock).minusMinutes(i);
            if (AlertStatuses.PENDING_REVIEW.equals(alert.statusCode)) {
                alert.treatment = new TreatmentRecord(List.of("现场核查"), "仍需观察", null,
                        "护栏松动，\"已\"临时加固", "12:00:00", "李娜", List.of(), alert.occurredAt);
            }
            if (AlertStatuses.CLOSED.equals(alert.statusCode)) {
                alert.treatment = new TreatmentRecord(List.of("现场核查"), "风险已解除", "巡检记录.pdf",
                        null, "12:00:00", "李娜", List.of(), alert.occurredAt);
            }
            repo.save(alert);
        }

        TreatmentRecord withNote = repo.findById("ALM-20261227-202").orElseThrow().treatment;
        assertThat(withNote.note()).isEqualTo("护栏松动，\"已\"临时加固");
        assertThat(withNote.result()).isEqualTo("仍需观察");
        assertThat(withNote.attachment()).isNull();
        assertThat(withNote.photos()).isEmpty();

        TreatmentRecord withAttachment = repo.findById("ALM-20261227-203").orElseThrow().treatment;
        assertThat(withAttachment.attachment()).isEqualTo("巡检记录.pdf");
        assertThat(withAttachment.note()).isNull();

        assertThat(idsByStatus(repo, "未关闭")).containsExactlyInAnyOrder(
                "ALM-20261227-200", "ALM-20261227-201", "ALM-20261227-202");
        assertThat(idsByStatus(repo, "已确认未关闭")).containsExactlyInAnyOrder(
                "ALM-20261227-201", "ALM-20261227-202");
        assertThat(idsByStatus(repo, "已关闭")).containsExactly("ALM-20261227-203");
        assertThat(idsByStatus(repo, "不存在的状态")).isEmpty();
    }

    private static List<String> idsByStatus(JdbcAlertRepository repo, String status) {
        return repo.filter(com.bproject.safety.module.alert.repository.AlertQuery.fromParameters(
                Map.of("status", status), 1, 20)).stream().map(a -> a.id).toList();
    }

    // ==================== P1-06：CANCELLED 去重防吞单 + <=1000 子表分块加载 + 展示面 SQL 下推 ====================

    @Test
    @DisplayName("P1-06：JdbcAlertRepository.findOpenByDedupKey 严格排除 CANCELLED 防永久吞单，且 >1000 条子表 IN(:ids) 自动分块加载与活跃态 SQL 下推正常")
    void p106JdbcAlertCancelledDedupAndBatchChunkingAndSqlPushdown() {
        DataSource pgDs = wrapH2PgCompatDataSource(newH2DataSource("p106"));
        JdbcTemplate h2 = new JdbcTemplate(pgDs);
        h2.execute("CREATE SCHEMA safety");
        createH2AlertAndAiTables(h2);
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(pgDs);
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T04:00:00Z"), ZONE);
        DemoMasterData masterData = new DemoMasterData();

        JdbcAlertRepository jdbcAlertRepo = new JdbcAlertRepository(named, mapper, masterData, clock);
        InMemoryAlertRepository memAlertRepo = new InMemoryAlertRepository();
        JdbcAiEventRepository jdbcAiRepo = new JdbcAiEventRepository(named, mapper, masterData, clock);

        // 1. 同一 dedup_key 先存在一条 CANCELLED 历史记录：InMemory 与 Jdbc 的 findOpenByDedupKey 均必须返回 empty，绝不吞掉后续新告警
        String dedupKey = "AI_VIOLATION:CAM-01:NO_HELMET";
        DemoAlert cancelled = new DemoAlert();
        cancelled.id = "ALM-20261227-101";
        cancelled.title = "已取消的并发重复告警";
        cancelled.source = "AI违规";
        cancelled.eventType = "未佩戴安全帽";
        cancelled.riskCode = RiskLevels.SEVERE;
        cancelled.statusCode = AlertStatuses.CANCELLED;
        cancelled.area = "装卸区 A";
        cancelled.dedupKey = dedupKey;
        cancelled.occurredAt = OffsetDateTime.now(clock).minusMinutes(10);
        jdbcAlertRepo.save(cancelled);
        memAlertRepo.save(cancelled);

        assertThat(memAlertRepo.findOpenByDedupKey(dedupKey)).isEmpty();
        assertThat(jdbcAlertRepo.findOpenByDedupKey(dedupKey)).isEmpty();
        assertThat(jdbcAlertRepo.findByDedupKey(dedupKey)).isPresent();

        // 新上报同 dedup_key 真实告警：成功落库并被 findOpenByDedupKey 正常命中
        DemoAlert freshOpen = cancelled.copy();
        freshOpen.id = "ALM-20261227-102";
        freshOpen.title = "新发生的真实未戴安全帽告警";
        freshOpen.statusCode = AlertStatuses.PENDING_CONFIRM;
        freshOpen.occurredAt = OffsetDateTime.now(clock);
        freshOpen.linkageAvailable = true;
        freshOpen.linkage = List.of(new LinkageStep("sound-light", "现场声光提醒", "success", "已触发", "12:00:00"));
        freshOpen.evidence = new AlertEvidence.MetricEvidence("device-metric", List.of(), "真实证据", List.of());
        freshOpen.treatment = new TreatmentRecord(List.of("现场核查"), "处理中", null, null, "12:00:00", "李娜", List.of(), freshOpen.occurredAt);
        jdbcAlertRepo.save(freshOpen);

        assertThat(jdbcAlertRepo.findOpenByDedupKey(dedupKey))
                .isPresent()
                .get()
                .extracting(a -> a.id)
                .isEqualTo("ALM-20261227-102");

        // 2. 注入 1,050 条历史 CLOSED 告警（跨越 1,000 分块边界）+ 子表时间线，验证：
        //    (a) findAll() 与 countOpenByDedupKeys(2200 keys) 分块执行零溢出且子表聚合完整；
        //    (b) findOpenAlerts(limit) 与 findRecent(limit) 在 SQL 层完成状态过滤与 LIMIT 下推，不拉全表历史
        Timestamp closedTs = Timestamp.from(Instant.parse("2026-12-26T01:00:00Z"));
        List<String> manyDedupKeys = new ArrayList<>(2200);
        manyDedupKeys.add(dedupKey);
        for (int i = 1; i <= 1050; i++) {
            UUID uid = UUID.randomUUID();
            String no = String.format("ALM-HIST-%04d", i);
            String dk = "HIST_KEY:" + i;
            manyDedupKeys.add(dk);
            manyDedupKeys.add("UNUSED_KEY:" + i);
            h2.update("""
                    INSERT INTO safety.safety_alert (
                        id, alert_no, title, source, event_type, risk_level_code, status_code,
                        area_code, area_name_snapshot, dedup_key, occurred_at, created_at, updated_at
                    ) VALUES (?, ?, '历史已关闭告警', '人员安全', '人员越界', 'WARNING', 'CLOSED',
                              'AREA-A', '装卸区 A', ?, ?, ?, ?)
                    """, uid, no, dk, closedTs, closedTs, closedTs);
            if (i % 200 == 0 || i == 1050) {
                h2.update("""
                        INSERT INTO safety.safety_alert_timeline (
                            alert_id, sequence_no, event_type, state_code, message, occurred_at, created_at
                        ) VALUES (?, 1, 'CLOSED', 'done', '历史办结', ?, ?)
                        """, uid, closedTs, closedTs);
            }

            UUID aiUid = UUID.randomUUID();
            h2.update("""
                    INSERT INTO safety.ai_event (
                        id, event_no, event_type, camera_code, area_code, confidence, threshold,
                        status_code, risk_code, occurred_at, updated_at, created_at
                    ) VALUES (?, ?, '未佩戴安全帽', 'CAM-01', 'AREA-A', 0.91, 0.80, 'CLOSED', 'HIGH', ?, ?, ?)
                    """, aiUid, String.format("AI-HIST-%04d", i), closedTs, closedTs, closedTs);
            if (i == 1 || i == 1050) {
                h2.update("""
                        INSERT INTO safety.ai_event_timeline (
                            ai_event_id, sequence_no, event_type, state_code, operator_name_snapshot, message, occurred_at, created_at
                        ) VALUES (?, 1, 'DETECTED', 'done', 'AI', '检测', ?, ?)
                        """, aiUid, closedTs, closedTs);
            }
        }

        assertThat(jdbcAlertRepo.countOpenByDedupKeys(manyDedupKeys)).isEqualTo(1);
        List<DemoAlert> openOnly = jdbcAlertRepo.findOpenAlerts(50);
        assertThat(openOnly).extracting(a -> a.id).containsExactly("ALM-20261227-102");
        assertThat(openOnly.get(0).linkage).hasSize(1);
        assertThat(openOnly.get(0).evidence).isNotNull();

        List<DemoAlert> recent5 = jdbcAlertRepo.findRecent(5);
        assertThat(recent5).hasSize(5);
        assertThat(recent5.get(0).id).isEqualTo("ALM-20261227-102");

        List<DemoAlert> allLoadedChunked = jdbcAlertRepo.findAll();
        assertThat(allLoadedChunked).hasSize(1052);
        DemoAlert tailHist = allLoadedChunked.stream()
                .filter(a -> "ALM-HIST-1050".equals(a.id)).findFirst().orElseThrow();
        assertThat(tailHist.timeline).hasSize(1);

        // JdbcAiEventRepository 超过 1000 条同样分块加载时间线子表不溢出
        var allAiEvents = jdbcAiRepo.findAll();
        assertThat(allAiEvents).hasSize(1050);
        assertThat(allAiEvents.stream().filter(e -> "AI-HIST-1050".equals(e.id)).findFirst().orElseThrow().timeline)
                .hasSize(1);
    }

    // ==================== P1-07：生产模式 4 个模拟写接口 DemoFeatureGuard 门控 ====================

    @Test
    @DisplayName("P1-07：simulator-enabled=false 时 4 个模拟写接口（ai/models/escalate、edge-stream、alerts linkage fail、collision linkage fail）全部 403，且 /auth/me 下发 simulatorEnabled=false")
    void p107SimulatorEndpointsBlockedInProductionMode() throws Exception {
        String adminJwt = signHs256("u-admin", List.of("ADMIN"), "scs");

        // 1. /api/v1/auth/me 暴露 simulatorEnabled=false
        mvc.perform(get("/api/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.simulatorEnabled").value(false));

        // 2. POST /api/v1/ai/models/escalate -> 403
        mvc.perform(post("/api/v1/ai/models/escalate")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"caseId\":\"case-1\",\"violationType\":\"未佩戴安全帽\",\"area\":\"装卸区 A\"}"))
                .andExpect(status().isForbidden());

        // 3. POST /api/v1/ai-events/edge-stream/start -> 403
        mvc.perform(post("/api/v1/ai-events/edge-stream/start")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isForbidden());

        // 4. POST /api/v1/alerts/{id}/linkage mode=fail -> 403
        mvc.perform(post("/api/v1/alerts/ALM-20261113-001/linkage")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"fail\"}"))
                .andExpect(status().isForbidden());

        // 5. POST /api/v1/collision/linkage mode=fail -> 403；mode=success 对未配对设备 -> 422（没有声光设备回执，不能写成“已推送”）
        mvc.perform(post("/api/v1/collision/linkage")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceId\":\"VEH-07\",\"mode\":\"fail\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/collision/linkage")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceId\":\"VEH-07\",\"mode\":\"success\"}"))
                .andExpect(status().isUnprocessableEntity());
    }

    // ==================== P1-08：Cookie SSO 禁透传 Authorization 头 + 负缓存保住 lastKnownGood + 有界 LRU ====================

    @Test
    @DisplayName("P1-08：Cookie SSO 会话禁止透传未验签 Authorization 头；SysEffectiveConfigClient 负缓存退避期内优先返回 lastKnownGood 并维持 <=64 有界 LRU")
    void p108CookieSsoNeverForwardsClientBearerAndNegativeCachePreservesLastKnownGood() throws Exception {
        AtomicReference<String> receivedAuthHeader = new AtomicReference<>();
        AtomicReference<String> receivedServiceToken = new AtomicReference<>();
        AtomicInteger upstreamHits = new AtomicInteger();
        AtomicInteger upstreamStatus = new AtomicInteger(200);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/sys/configs/business-params", exchange -> {
            upstreamHits.incrementAndGet();
            receivedAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            receivedServiceToken.set(exchange.getRequestHeaders().getFirst("X-SSO-Service-Token"));
            int code = upstreamStatus.get();
            byte[] body = code == 200
                    ? "{\"code\":0,\"data\":{\"configVersion\":7,\"values\":{\"scs.collision.urgentDistanceM\":\"4.8\"}}}".getBytes(StandardCharsets.UTF_8)
                    : "{\"code\":500,\"message\":\"sys down\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/v1/iam/directory/projects", exchange -> {
            receivedAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            receivedServiceToken.set(exchange.getRequestHeaders().getFirst("X-SSO-Service-Token"));
            byte[] body = "{\"code\":0,\"data\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            // cacheTtl=1s, negativeCacheTtl=15s；故意不配 serviceToken 以验证即使无 serviceToken 也绝不把 Cookie SSO 的伪造 Authorization 头透传出去
            SysEffectiveConfigClient sysClientNoSvcToken = new SysEffectiveConfigClient(
                    baseUrl, "", "SCS", 1500L, 1L, 15L, mapper);
            IamDirectoryClient iamClientWithSvcToken = new IamDirectoryClient(
                    baseUrl, "trusted-iam-service-token", 1500L, mapper);
            MetaController metaController = new MetaController(new DemoMasterData(), sysClientNoSvcToken, iamClientWithSvcToken);

            // 1. 构造已建立 Cookie SSO 的请求，并恶意夹带未验签的 Authorization: Bearer forged-bogus-token
            MockHttpServletRequest ssoReq = new MockHttpServletRequest("GET", "/api/v1/meta/effective-config");
            MockHttpSession ssoSession = new MockHttpSession();
            ssoSession.setAttribute("SCS_SSO_ESTABLISHED", Boolean.TRUE);
            ssoReq.setSession(ssoSession);
            ssoReq.addHeader("Authorization", "Bearer forged-bogus-token");
            UserContext ctx = userContext("u-st", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(SCOPE_SHENTIE), Map.of());
            ScsCentralScope.bind(ssoReq, ctx);
            ssoReq.setAttribute("SCS_ACTOR", new ScsLocalPolicy.Actor("u-st", "深铁员", Set.of("OPERATOR"), Set.of(), false, false, ctx));
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(ssoReq));

            var firstSnap = metaController.effectiveConfig(null, null, ssoReq);
            assertThat(firstSnap.source()).isEqualTo("SYS");
            assertThat(firstSnap.values().get("scs.collision.urgentDistanceM")).isEqualTo("4.8");
            assertThat(receivedAuthHeader.get()).isNull();

            metaController.projects(ssoReq);
            assertThat(receivedAuthHeader.get()).isNull();
            assertThat(receivedServiceToken.get()).isEqualTo("trusted-iam-service-token");

            // 2. 等待 1.1s 使正向缓存过期，随后模拟上游 SYS 故障返回 500：进入 15s 负缓存退避窗口
            Thread.sleep(1150L);
            upstreamStatus.set(500);
            int hitsBeforeFailure = upstreamHits.get();

            var degradedFromResolve = sysClientNoSvcToken.resolve("PROJECT_B", "SHEN_TIE", null);
            assertThat(degradedFromResolve.source()).isEqualTo(SysEffectiveConfigClient.SOURCE_DEGRADED_LAST_KNOWN_GOOD);
            assertThat(degradedFromResolve.values().get("scs.collision.urgentDistanceM")).isEqualTo("4.8");
            assertThat(upstreamHits.get()).isEqualTo(hitsBeforeFailure + 1);

            // 负缓存退避窗口内热路径 resolveForScope() 与 resolve() 均零外呼且严格返回 lastKnownGood（4.8m），绝不退回硬编码默认 2.0m
            var hotPathSnap = sysClientNoSvcToken.resolveForScope("PROJECT_B", "SHEN_TIE");
            assertThat(hotPathSnap.source()).isEqualTo(SysEffectiveConfigClient.SOURCE_DEGRADED_LAST_KNOWN_GOOD);
            assertThat(hotPathSnap.values().get("scs.collision.urgentDistanceM")).isEqualTo("4.8");
            assertThat(upstreamHits.get()).isEqualTo(hitsBeforeFailure + 1);

            // 3. 有界 LRU 验证：连续写入 80 个不同作用域，缓存条目严格收敛在 <= 64（不触发全表 clear 归零）
            upstreamStatus.set(200);
            for (int i = 0; i < 80; i++) {
                sysClientNoSvcToken.resolve("PROJ_" + i, "REG_" + i, null);
            }
            assertThat(sysClientNoSvcToken.cachedScopeCount()).isEqualTo(64);
            sysClientNoSvcToken.shutdown();
        } finally {
            server.stop(0);
        }
    }

    // ==================== P1-09：URL 分号矩阵参数防火墙 + 审计日志导出仅限 EXPORT ====================

    @Test
    @DisplayName("P1-09：SecurityInterceptor 入口拦截分号矩阵参数/双斜杠/反斜杠/编码分隔符返回 400；审计日志导出移除 VIEW 放宽严格要求 EXPORT")
    void p109MalformedMatrixUriFirewallAndAuditExportStrictPermission(@TempDir Path tempDir) throws Exception {
        String adminJwt = signHs256("u-admin", List.of("ADMIN"), "scs");

        // 1. 各种矩阵参数与编码分隔符绕过变体一律在 SecurityInterceptor 顶部拦截返回 400
        for (String malformedUri : List.of(
                "/api/v1/alerts/export;x=1",
                "/api/v1/ops/audit-logs/export;jsessionid=abc",
                "//api/v1/alerts/export",
                "/api/v1/alerts\\export",
                "/api/v1/alerts/export%3bx=1",
                "/api/v1/alerts%2fexport",
                "/api/v1/alerts%5cexport",
                "/api/v1/alerts/%2e%2e/ops/audit-logs/export")) {
            mvc.perform(get("/api/v1/alerts/export")
                            .with(req -> {
                                req.setRequestURI(malformedUri);
                                return req;
                            })
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(ErrorCodes.BAD_REQUEST));
        }

        // 2. 审计日志导出权限校验：仅拥有 SCS:operations VIEW（无 EXPORT）一律拒绝，具备 EXPORT 方可放行
        UserContext viewOnlyCtx = userContext("u-ops-view", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(SCOPE_SHENTIE), Map.of("SCS:operations", Set.of("VIEW")));
        UserContext exportCtx = userContext("u-ops-export", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(SCOPE_SHENTIE), Map.of("SCS:operations", Set.of("VIEW", "EXPORT")));

        assertThat(ScsCentralScope.permits(viewOnlyCtx, "GET", "/api/v1/ops/audit-logs")).isTrue();
        assertThat(ScsCentralScope.permits(viewOnlyCtx, "GET", "/api/v1/ops/audit-logs/export")).isFalse();
        assertThat(ScsCentralScope.permits(exportCtx, "GET", "/api/v1/ops/audit-logs/export")).isTrue();
        assertThat(ScsRoutePermissions.required("GET", "/api/v1/ops/audit-logs/export"))
                .isEqualTo("safety:module:ops:export");
    }

    // ==================== P1-10：SSO 规则冲突检查权限打通 + 忽略记录按租户过滤与字典序归一化 ====================

    @Test
    @DisplayName("P1-10：SSO 下 conflict-check 允许 VIEW（含只读审计员）、conflict-ignore 允许 CONFIRM/EDIT；ignoredConflicts 严格按当前租户可见规则集过滤且字典序归一化")
    void p110SsoRuleConflictPermissionsTenantFilteringAndPairNormalization() {
        // 1. 中央权限矩阵与路由权限码验证
        UserContext ssoViewerReadOnly = userContext("u-rule-viewer", "L4_OPERATOR", true, ScopeSql.Mode.SCOPED,
                List.of(SCOPE_SHENTIE), Map.of("SCS:rules", Set.of("VIEW")));
        UserContext ssoConfirmer = userContext("u-rule-confirmer", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(SCOPE_SHENTIE), Map.of("SCS:rules", Set.of("VIEW", "CONFIRM")));

        assertThat(ScsRoutePermissions.required("POST", "/api/v1/rules/conflict-check"))
                .isEqualTo("safety:module:rule:view");
        assertThat(ScsCentralScope.readOnlyQuery("POST", "/api/v1/rules/conflict-check")).isTrue();
        assertThat(ScsCentralScope.permits(ssoViewerReadOnly, "POST", "/api/v1/rules/conflict-check")).isTrue();
        assertThat(ScsCentralScope.permits(ssoViewerReadOnly, "POST", "/api/v1/rules/conflict-ignore")).isFalse();
        assertThat(ScsCentralScope.permits(ssoConfirmer, "POST", "/api/v1/rules/conflict-ignore")).isTrue();

        // 2. JdbcRuleConflictIgnoreStore + InMemoryRuleConflictIgnoreStore 字典序归一化与跨租户过滤验证
        DataSource ds = newH2DataSource("p110_rules");
        JdbcTemplate h2 = new JdbcTemplate(ds);
        h2.execute("CREATE SCHEMA safety");
        h2.execute("""
                CREATE TABLE safety.rule_conflict_ignore (
                    id BIGSERIAL PRIMARY KEY,
                    rule_a VARCHAR(64) NOT NULL,
                    rule_b VARCHAR(64) NOT NULL,
                    param VARCHAR(128) NOT NULL,
                    ignored_by VARCHAR(128),
                    ignored_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP
                )
                """);
        JdbcRuleConflictIgnoreStore jdbcIgnoreStore = new JdbcRuleConflictIgnoreStore(new NamedParameterJdbcTemplate(ds));
        InMemoryRuleConflictIgnoreStore memIgnoreStore = new InMemoryRuleConflictIgnoreStore();

        // 逆序传入 (R-ST-09, R-ST-01)，归一化存储为 (R-ST-01, R-ST-09)，正反查询均命中且重复忽略幂等返回 false
        assertThat(jdbcIgnoreStore.ignore("R-ST-09", "R-ST-01", "安全距离(m)", "深铁主管")).isTrue();
        assertThat(jdbcIgnoreStore.ignore("R-ST-01", "R-ST-09", "安全距离(m)", "深铁主管")).isFalse();
        assertThat(jdbcIgnoreStore.isIgnored("R-ST-01", "R-ST-09", "安全距离(m)")).isTrue();
        assertThat(jdbcIgnoreStore.isIgnored("R-ST-09", "R-ST-01", "安全距离(m)")).isTrue();

        assertThat(memIgnoreStore.ignore("R-ST-09", "R-ST-01", "安全距离(m)", "深铁主管")).isTrue();
        assertThat(memIgnoreStore.isIgnored("R-ST-01", "R-ST-09", "安全距离(m)")).isTrue();

        // 写入另一租户（PROJECT_C）的忽略记录 (R-C-01, R-C-02)
        jdbcIgnoreStore.ignore("R-C-02", "R-C-01", "告警距离(m)", "外项目机密操作人");

        // 当前租户可见规则集仅含 R-ST-01 与 R-ST-09 时，RuleService.ignoredConflicts() 严格过滤掉外租户记录
        InMemoryRuleRepository tenantScopedRuleRepo = new InMemoryRuleRepository();
        DemoRule r1 = new DemoRule();
        r1.id = "R-ST-01";
        r1.name = "深铁规则1";
        r1.statusCode = RuleStatuses.ACTIVE;
        r1.areas = List.of("装卸区 A");
        r1.params = List.of(DemoRule.Param.of("安全距离(m)", "5"));
        DemoRule r2 = new DemoRule();
        r2.id = "R-ST-09";
        r2.name = "深铁规则9";
        r2.statusCode = RuleStatuses.ACTIVE;
        r2.areas = List.of("装卸区 A");
        r2.params = List.of(DemoRule.Param.of("安全距离(m)", "8"));
        tenantScopedRuleRepo.save(r1);
        tenantScopedRuleRepo.save(r2);

        Clock clock = Clock.fixed(Instant.parse("2026-12-27T05:00:00Z"), ZONE);
        RuleService ruleService = new RuleService(
                tenantScopedRuleRepo, mock(DomainLivePublisher.class), clock,
                category -> "R-NEW-1", null, jdbcIgnoreStore, null);

        List<Map<String, Object>> visibleIgnored = ruleService.ignoredConflicts();
        assertThat(visibleIgnored).hasSize(1);
        assertThat(visibleIgnored.get(0).get("ruleA")).isEqualTo("R-ST-01");
        assertThat(visibleIgnored.get(0).get("ruleB")).isEqualTo("R-ST-09");
        assertThat(visibleIgnored.get(0).get("ignoredBy")).isEqualTo("深铁主管");
        assertThat(ruleService.conflictCheck()).isEmpty();

        // 逆序调用 ignoreConflict 接口同样归一化返回
        Map<String, Object> resp = ruleService.ignoreConflict(
                new ConflictIgnoreRequest("R-ST-09", "R-ST-01", "安全距离(m)", "深铁主管"));
        assertThat(resp.get("ruleA")).isEqualTo("R-ST-01");
        assertThat(resp.get("ruleB")).isEqualTo("R-ST-09");
    }

    // ==================== P2-01 / P2-03 / P2-06 / P2-07 后端低成本加固回归 ====================

    @Test
    @DisplayName("P2-01：ScsLocalPolicy 基于 (mtime, size) 缓存绑定快照，文件未变更时零重复 JSON 解析，文件更新后自动热刷新")
    void p201ScsLocalPolicyCachesParsedBindingsByMtimeAndSize(@TempDir Path tempDir) throws Exception {
        Path bindingsFile = tempDir.resolve("sso-bindings.json");
        Files.writeString(bindingsFile, """
                {
                  "u-cache-1": {
                    "enabled": true,
                    "localSubject": "lina",
                    "role": "OPERATOR",
                    "permissions": ["safety:module:alert:view"]
                  }
                }
                """, StandardCharsets.UTF_8);

        ObjectMapper spyMapper = spy(new ObjectMapper());
        ScsLocalPolicy policy = new ScsLocalPolicy(spyMapper, bindingsFile.toString());
        Map<String, Object> claims = Map.of(
                "sub", "u-cache-1",
                "localSubject", "lina",
                "username", "李娜",
                "readOnly", false,
                "permissions", List.of("safety:module:alert:view", "safety:module:ops:export"));

        // 连续 20 次 resolve + permits：因 mtime 与 size 未变，readTree(String) 仅解析 1 次
        for (int i = 0; i < 20; i++) {
            ScsLocalPolicy.Actor actor = policy.resolve(claims);
            assertThat(actor.permissions()).containsExactly("safety:module:alert:view");
            assertThat(policy.permits(actor, "GET", "/api/v1/alerts")).isTrue();
        }
        verify(spyMapper, times(1)).readTree(any(String.class));

        // 修改文件内容（size 变化）后立即感知新权限
        Files.writeString(bindingsFile, """
                {
                  "u-cache-1": {
                    "enabled": true,
                    "localSubject": "lina",
                    "role": "OPERATOR",
                    "permissions": ["safety:module:alert:view", "safety:module:ops:export"]
                  }
                }
                """, StandardCharsets.UTF_8);
        ScsLocalPolicy.Actor refreshed = policy.resolve(claims);
        assertThat(refreshed.permissions()).containsExactlyInAnyOrder(
                "safety:module:alert:view", "safety:module:ops:export");
        verify(spyMapper, times(2)).readTree(any(String.class));
    }

    @Test
    @DisplayName("P2-03：PersonnelService.list() 与 live() 在循环外预装饰动态设备围栏，12 名人员仅触发 1 次 collisionRepository.findAll()")
    void p203PersonnelListAndLivePreDecorateFencesEliminatingNPlusOne() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T06:00:00Z"), ZONE);
        InMemoryPersonnelRepository personnelRepo = new InMemoryPersonnelRepository();
        for (int i = 1; i <= 12; i++) {
            DemoPersonnel p = new DemoPersonnel();
            p.id = String.format("P-%02d", i);
            p.jobNo = String.format("JOB-%02d", i);
            p.name = "作业员" + i;
            p.team = "装卸一班";
            p.area = "龙门吊作业区";
            p.braceletId = "WB-" + i;
            p.battery = 88;
            p.statusCode = PersonStatuses.ONLINE;
            p.braceletStatusCode = BraceletStatuses.ONLINE;
            p.riskCode = PersonRiskLevels.NORMAL;
            p.x = 20.0 + i;
            p.y = 30.0;
            personnelRepo.save(p);
        }

        InMemoryFenceRepository fenceRepo = new InMemoryFenceRepository();
        DemoFence eqFence = new DemoFence();
        eqFence.id = "FENCE-EQ-N1";
        eqFence.name = "门吊动态作业区";
        eqFence.kind = EquipmentZoneStatusService.EQUIPMENT_KIND;
        eqFence.area = "龙门吊作业区";
        eqFence.statusCode = FenceStatuses.EFFECTIVE;
        eqFence.polygon = List.of(new FencePoint(10, 10), new FencePoint(40, 10), new FencePoint(40, 40), new FencePoint(10, 40));
        fenceRepo.save(eqFence);

        CollisionRepository spyCollisionRepo = spy(new InMemoryCollisionRepository(new DemoDeviceMasterData(new DemoMasterData())));
        DemoCollisionDevice crane = new DemoCollisionDevice();
        crane.id = "CRANE-01";
        crane.name = "1号门吊";
        crane.status = "作业中";
        crane.speed = 0.8;
        crane.x = 25.0;
        crane.y = 25.0;
        spyCollisionRepo.save(crane);

        EquipmentZoneStatusService eqZoneStatus = new EquipmentZoneStatusService(spyCollisionRepo);
        PersonnelZoneRiskService zoneRisk = new PersonnelZoneRiskService(fenceRepo, clock, 15L);
        zoneRisk.setEquipmentZoneStatus(eqZoneStatus);
        DomainLivePublisher publisher = mock(DomainLivePublisher.class);
        PersonnelPositionService posService = new PersonnelPositionService(personnelRepo, publisher, clock);
        AlertService alertService = newAlertService(
                new InMemoryAlertRepository(), clock, () -> "ALM-1", null);
        PersonnelService personnelService = new PersonnelService(
                personnelRepo, fenceRepo, new InMemoryAlertRepository(), alertService,
                publisher, clock, new LiveEventGate(), posService, null, zoneRisk);

        assertThat(personnelService.list(null, null, null, null, null, null).list()).hasSize(12);
        verify(spyCollisionRepo, times(1)).findAll();

        assertThat(personnelService.live(null)).hasSize(12);
        verify(spyCollisionRepo, times(2)).findAll();
    }

    @Test
    @DisplayName("P2-06 & P2-07：OpsInventory IF-PLC 接口文案符合 ★1.3.1 只读回读边界；MediaUrlValidator 严格拦截外链与异常协议")
    void p206AndP207OpsPlcReadOnlyWordingAndMediaUrlWhitelist() {
        // P2-06：IF-PLC 文案零控制/急停歧义
        var plcIf = opsInventory.interfaces().stream()
                .filter(i -> "IF-PLC".equals(i.id()))
                .findFirst()
                .orElseThrow();
        assertThat(plcIf.name()).contains("只读回读");
        assertThat(plcIf.name()).doesNotContain("PLC 控制链路");
        assertThat(plcIf.type()).doesNotContain("设备控制");
        assertThat(plcIf.message()).doesNotContain("指令通道");

        // P2-07：MediaUrlValidator 抓拍图与视频流白名单
        assertThat(MediaUrlValidator.validateSnapshotUrlOrThrow(null)).isNull();
        assertThat(MediaUrlValidator.validateSnapshotUrlOrThrow("/api/v1/ai-events/snapshots/cam01_20261227.jpg"))
                .isEqualTo("/api/v1/ai-events/snapshots/cam01_20261227.jpg");
        assertThat(MediaUrlValidator.validateSnapshotUrlOrThrow("/demo-evidence/helmet-case.png"))
                .isEqualTo("/demo-evidence/helmet-case.png");

        for (String badSnap : List.of(
                "https://evil.example.com/a.jpg",
                "http://127.0.0.1:9000/a.jpg",
                "//evil.example.com/a.jpg",
                "javascript:alert(1)",
                "data:image/jpeg;base64,AAAA",
                "/api/v1/ai-events/snapshots/../passwd",
                "/api/v1/ai-events/snapshots/a\\b.jpg")) {
            assertThatThrownBy(() -> MediaUrlValidator.validateSnapshotUrlOrThrow(badSnap))
                    .isInstanceOf(ApiException.class);
        }

        assertThat(MediaUrlValidator.sanitizeStreamUrlOrNull("https://video.shentie.internal/live/01.m3u8"))
                .isEqualTo("https://video.shentie.internal/live/01.m3u8");
        assertThat(MediaUrlValidator.sanitizeStreamUrlOrNull("wss://video.shentie.internal/ws/01"))
                .isEqualTo("wss://video.shentie.internal/ws/01");
        assertThat(MediaUrlValidator.sanitizeStreamUrlOrNull("/api/v1/video/stream/01.m3u8"))
                .isEqualTo("/api/v1/video/stream/01.m3u8");
        assertThat(MediaUrlValidator.sanitizeStreamUrlOrNull("http://127.0.0.1:18080/dev.m3u8"))
                .isEqualTo("http://127.0.0.1:18080/dev.m3u8");

        assertThat(MediaUrlValidator.sanitizeStreamUrlOrNull("http://evil.example.com/live.m3u8")).isNull();
        assertThat(MediaUrlValidator.sanitizeStreamUrlOrNull("https://user:secret@video.internal/live.m3u8")).isNull();
        assertThat(MediaUrlValidator.sanitizeStreamUrlOrNull("javascript:alert(1)")).isNull();
        assertThat(MediaUrlValidator.sanitizeStreamUrlOrNull("//evil.example.com/live.m3u8")).isNull();
    }

    // ==================== 辅助构造器 ====================

    private static AlertService newAlertService(AlertRepository repo, Clock clock,
                                                AlertNumberGenerator gen,
                                                PlatformTransactionManager txMgr) {
        return new AlertService(
                repo,
                mock(IdempotencyService.class),
                new DemoUserProperties("USR-001", "李娜", "安全员", "安全管理组", "白班", true),
                new DemoMasterData(),
                clock,
                mock(AlertChangeNotifier.class),
                gen,
                txMgr,
                new KeyedLock());
    }

    static DriverManagerDataSource newH2DataSource(String prefix) {
        return new DriverManagerDataSource(
                "jdbc:h2:mem:plan_a_" + prefix + "_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa", "");
    }

    private static <T> ObjectProvider<T> objectProviderOf(T instance) {
        return new ObjectProvider<>() {
            @Override public T getObject(Object... args) { return instance; }
            @Override public T getIfAvailable() { return instance; }
            @Override public T getIfUnique() { return instance; }
            @Override public T getObject() { return instance; }
        };
    }

    private static ScsMachineRegistry.Binding mockBinding(String id, ScopeTriple scope,
                                                          Set<String> routes,
                                                          Map<ScsCentralScope.Root, Set<String>> objects) {
        ScsMachineRegistry.Binding b = mock(ScsMachineRegistry.Binding.class);
        doNothing().when(b).revalidate();
        when(b.id()).thenReturn(id);
        when(b.scope()).thenReturn(scope);
        when(b.routes()).thenReturn(routes);
        when(b.objects()).thenReturn(objects);
        when(b.owns(any(ScsCentralScope.Root.class), any(String.class))).thenAnswer(inv -> {
            ScsCentralScope.Root r = inv.getArgument(0);
            String k = inv.getArgument(1);
            return objects.getOrDefault(r, Set.of()).contains(k);
        });
        var f = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(scope));
        UserContext machineCtx = new UserContext(
                2, "machine-" + id, "machine-" + id, "machine-" + id, "machine-" + id,
                "L4_OPERATOR", false, "SCS", scope.projectId(), scope.regionId(), scope.subsystemCode(),
                ScopeSql.Mode.SCOPED, List.of(scope), List.of(scope),
                Set.of("MACHINE_INGEST"), Set.of(), Map.of(), Set.of(), "rev-plan-a",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(), f.my_project_zone_info_template(), f.scope_params());
        when(b.context()).thenReturn(machineCtx);
        return b;
    }

    private static UserContext userContext(String sub, String adminLevel, boolean readOnly,
                                           ScopeSql.Mode mode, List<ScopeTriple> scopes,
                                           Map<String, Set<String>> menuOps) {
        var f = ScopeSql.build(mode, scopes);
        String projectId = scopes.size() == 1 ? scopes.get(0).projectId() : null;
        String regionId = scopes.size() == 1 ? scopes.get(0).regionId() : null;
        return new UserContext(
                2, sub, sub, sub, sub, adminLevel, readOnly, "SCS",
                projectId, regionId, "SCS", mode, scopes, scopes,
                Set.of("OPERATOR"), Set.of(), menuOps, Set.of(), "v1",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(), f.my_project_zone_info_template(), f.scope_params());
    }

    private static void bindUser(UserContext ctx) {
        var req = new MockHttpServletRequest("GET", "/api/v1/alerts");
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    private String signHs256(String sub, List<String> roles, String aud) throws Exception {
        long now = Instant.now().getEpochSecond();
        String headerJson = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
        String payloadJson = mapper.writeValueAsString(Map.of(
                "sub", sub,
                "iss", "iam",
                "aud", aud,
                "roles", roles,
                "iat", now - 5,
                "exp", now + 3600));
        String h = Base64.getUrlEncoder().withoutPadding().encodeToString(headerJson.getBytes(StandardCharsets.UTF_8));
        String p = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = h + "." + p;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
        return signingInput + "." + sig;
    }

    static void createH2AlertAndAiTables(JdbcTemplate h2) {
        h2.execute("""
                CREATE TABLE safety.safety_alert (
                    id UUID PRIMARY KEY,
                    alert_no VARCHAR(64) UNIQUE NOT NULL,
                    title VARCHAR(255),
                    source VARCHAR(64),
                    event_type VARCHAR(128),
                    risk_level_code VARCHAR(32),
                    status_code VARCHAR(32),
                    previous_risk_level_code VARCHAR(32),
                    upgraded_from_code VARCHAR(32),
                    mobile_stage_code VARCHAR(32),
                    priority VARCHAR(32),
                    area_code VARCHAR(64),
                    area_name_snapshot VARCHAR(128),
                    target_object_type VARCHAR(64),
                    target_object_id VARCHAR(128),
                    target_object_name_snapshot VARCHAR(128),
                    assignee_user_code VARCHAR(64),
                    assignee_name_snapshot VARCHAR(128),
                    confirm_user_code VARCHAR(64),
                    confirm_user_name_snapshot VARCHAR(128),
                    review_user_code VARCHAR(64),
                    review_user_name_snapshot VARCHAR(128),
                    review_note VARCHAR(512),
                    decision_source_type VARCHAR(64),
                    decision_source_code VARCHAR(64),
                    decision_source_version VARCHAR(64),
                    rule_code VARCHAR(64),
                    rule_version VARCHAR(64),
                    linked_ai_event_id UUID,
                    origin VARCHAR(32),
                    edge_node_code VARCHAR(64),
                    offline_event_id VARCHAR(128),
                    rule_version_used VARCHAR(64),
                    offline_occurred BOOLEAN DEFAULT FALSE,
                    sync_delay_sec BIGINT,
                    synced_at TIMESTAMP WITH TIME ZONE,
                    dedup_key VARCHAR(255),
                    duration_sec INT,
                    sla_limit_min INT,
                    sla_deadline TIMESTAMP WITH TIME ZONE,
                    occurred_at TIMESTAMP WITH TIME ZONE,
                    detected_at TIMESTAMP WITH TIME ZONE,
                    server_received_at TIMESTAMP WITH TIME ZONE,
                    confirmed_at TIMESTAMP WITH TIME ZONE,
                    accepted_at TIMESTAMP WITH TIME ZONE,
                    arrived_at TIMESTAMP WITH TIME ZONE,
                    closed_at TIMESTAMP WITH TIME ZONE,
                    linkage_available BOOLEAN DEFAULT FALSE,
                    linkage_finished BOOLEAN DEFAULT FALSE,
                    linkage_failed BOOLEAN DEFAULT FALSE,
                    takeover BOOLEAN DEFAULT FALSE,
                    lock_version INT DEFAULT 0,
                    created_at TIMESTAMP WITH TIME ZONE,
                    updated_at TIMESTAMP WITH TIME ZONE,
                    project_id VARCHAR(64),
                    region_id VARCHAR(64),
                    subsystem_code VARCHAR(32)
                )
                """);
        h2.execute("CREATE TABLE safety.safety_alert_timeline (id BIGSERIAL PRIMARY KEY, alert_id UUID NOT NULL, sequence_no INT NOT NULL, event_type VARCHAR(64), state_code VARCHAR(32), message VARCHAR(1000), occurred_at TIMESTAMP WITH TIME ZONE, created_at TIMESTAMP WITH TIME ZONE)");
        h2.execute("CREATE TABLE safety.safety_alert_evidence (id BIGSERIAL PRIMARY KEY, alert_id UUID NOT NULL, evidence_type VARCHAR(64), source_code VARCHAR(64), occurred_at TIMESTAMP WITH TIME ZONE, payload CLOB, created_at TIMESTAMP WITH TIME ZONE)");
        h2.execute("CREATE TABLE safety.safety_alert_treatment (id BIGSERIAL PRIMARY KEY, alert_id UUID NOT NULL, measures CLOB, summary VARCHAR(1000), operator_name_snapshot VARCHAR(128), attachments CLOB, submitted_at TIMESTAMP WITH TIME ZONE, created_at TIMESTAMP WITH TIME ZONE)");
        h2.execute("CREATE TABLE safety.safety_alert_linkage (id BIGSERIAL PRIMARY KEY, alert_id UUID NOT NULL, status_code VARCHAR(32), started_at TIMESTAMP WITH TIME ZONE, finished_at TIMESTAMP WITH TIME ZONE, created_at TIMESTAMP WITH TIME ZONE)");
        h2.execute("CREATE TABLE safety.safety_alert_linkage_step (id BIGSERIAL PRIMARY KEY, linkage_id BIGINT NOT NULL, step_no INT NOT NULL, step_name VARCHAR(128), status_code VARCHAR(32), action_text VARCHAR(512), created_at TIMESTAMP WITH TIME ZONE)");
        h2.execute("""
                CREATE TABLE safety.ai_event (
                    id UUID PRIMARY KEY,
                    event_no VARCHAR(64) UNIQUE NOT NULL,
                    event_type VARCHAR(128),
                    camera_code VARCHAR(64),
                    camera_name_snapshot VARCHAR(128),
                    area_code VARCHAR(64),
                    confidence NUMERIC(5,4),
                    duration_sec NUMERIC(10,2),
                    model_code VARCHAR(64),
                    threshold NUMERIC(5,4),
                    status_code VARCHAR(32),
                    risk_code VARCHAR(32),
                    camera_health_code VARCHAR(32),
                    scene_type VARCHAR(64),
                    detection_boxes CLOB,
                    rule_code VARCHAR(64),
                    related_person_code VARCHAR(64),
                    related_device_code VARCHAR(64),
                    judge_text VARCHAR(1024),
                    reviewer_user_code VARCHAR(64),
                    reviewer_name_snapshot VARCHAR(128),
                    review_time TIMESTAMP WITH TIME ZONE,
                    false_reason VARCHAR(512),
                    assignee_user_code VARCHAR(64),
                    assignee_name_snapshot VARCHAR(128),
                    assignment_priority VARCHAR(32),
                    process_status_code VARCHAR(32),
                    assignment_note VARCHAR(512),
                    linked_alert_id UUID,
                    occurred_at TIMESTAMP WITH TIME ZONE,
                    updated_at TIMESTAMP WITH TIME ZONE,
                    created_at TIMESTAMP WITH TIME ZONE,
                    project_id VARCHAR(64),
                    region_id VARCHAR(64),
                    subsystem_code VARCHAR(32)
                )
                """);
        h2.execute("CREATE TABLE safety.ai_event_timeline (id BIGSERIAL PRIMARY KEY, ai_event_id UUID NOT NULL, sequence_no INT NOT NULL, event_type VARCHAR(64), state_code VARCHAR(32), operator_user_code VARCHAR(64), operator_name_snapshot VARCHAR(128), message VARCHAR(1000), occurred_at TIMESTAMP WITH TIME ZONE, created_at TIMESTAMP WITH TIME ZONE)");
    }

    private static String rewritePgReturningSqlForH2(String sql) {
        if (sql == null) return null;
        String normalized = sql.replaceAll("(?i)\\btimestamptz\\b", "TIMESTAMP WITH TIME ZONE");
        String trimmed = normalized.trim();
        String upper = trimmed.toUpperCase(Locale.ROOT);
        int idx = upper.lastIndexOf("RETURNING ID");
        if (idx > 0 && upper.startsWith("INSERT")) {
            return "SELECT id FROM FINAL TABLE (" + trimmed.substring(0, idx).trim() + ")";
        }
        return normalized;
    }

    static DataSource wrapH2PgCompatDataSource(DataSource delegate) {
        return (DataSource) java.lang.reflect.Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object res = method.invoke(delegate, args);
                    if ("getConnection".equals(method.getName()) && res instanceof Connection conn) {
                        return java.lang.reflect.Proxy.newProxyInstance(
                                Connection.class.getClassLoader(),
                                new Class<?>[]{Connection.class},
                                (cp, cm, ca) -> {
                                    if (ca != null && ca.length >= 1 && ca[0] instanceof String rawSql
                                            && cm.getName().startsWith("prepare")) {
                                        ca = ca.clone();
                                        ca[0] = rewritePgReturningSqlForH2(rawSql);
                                    }
                                    Object cr = cm.invoke(conn, ca);
                                    if (cr instanceof PreparedStatement ps) {
                                        return java.lang.reflect.Proxy.newProxyInstance(
                                                PreparedStatement.class.getClassLoader(),
                                                new Class<?>[]{PreparedStatement.class},
                                                (pp, pm, pa) -> {
                                                    if ("setObject".equals(pm.getName()) && pa != null && pa.length >= 2
                                                            && pa[1] instanceof PGobject pg) {
                                                        ps.setString((Integer) pa[0], pg.getValue());
                                                        return null;
                                                    }
                                                    return pm.invoke(ps, pa);
                                                });
                                    }
                                    return cr;
                                });
                    }
                    return res;
                });
    }
}
