package com.bproject.safety.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.idempotency.IdempotencyService;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.ScopedLiveEventPolicy;
import com.bproject.safety.common.realtime.WebSocketSessionRegistry;
import com.bproject.safety.infrastructure.health.ReadinessAggregator;
import com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway;
import com.bproject.safety.infrastructure.mqtt.CorefluxProperties;
import com.bproject.safety.module.ai.model.AiTimelineNode;
import com.bproject.safety.module.ai.model.DemoAiEvent;
import com.bproject.safety.module.ai.realtime.WebSocketAiChangeNotifier;
import com.bproject.safety.module.ai.repository.JdbcAiEventRepository;
import com.bproject.safety.module.ai.service.AiEventService;
import com.bproject.safety.module.alert.dto.AlertRequests.AssignRequest;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.model.TreatmentRecord;
import com.bproject.safety.module.alert.realtime.WebSocketAlertChangeNotifier;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.alert.repository.JdbcAlertRepository;
import com.bproject.safety.module.alert.service.AlertChangeNotifier;
import com.bproject.safety.module.alert.service.AlertNumberGenerator;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.collision.service.CollisionService;
import com.bproject.safety.module.collision.service.CollisionService.ExternalDeviceState;
import com.bproject.safety.module.collision.service.CollisionService.ExternalRadarReading;
import com.bproject.safety.module.dts.ServerDtsViewController;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.FenceRepository;
import com.bproject.safety.module.fence.repository.InMemoryFenceRepository;
import com.bproject.safety.module.fence.service.EquipmentZoneStatusService;
import com.bproject.safety.module.ops.model.EdgePendingEvent;
import com.bproject.safety.module.ops.repository.InMemoryEdgeEventQueueRepository;
import com.bproject.safety.module.ops.repository.InMemoryOpsEventLogRepository;
import com.bproject.safety.module.ops.service.AuditLogService;
import com.bproject.safety.module.ops.service.EdgeIngestReconcileService;
import com.bproject.safety.module.ops.service.EdgeOpsService;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.personnel.repository.InMemoryPersonnelRepository;
import com.bproject.safety.module.personnel.service.PersonnelPositionService;
import com.bproject.safety.module.personnel.service.PersonnelZoneRiskService;
import com.bproject.safety.module.platform.SysEffectiveConfigClient;
import com.bproject.safety.module.rule.model.DemoRule;
import com.bproject.safety.module.rule.model.RuleStatuses;
import com.bproject.safety.module.rule.repository.RuleRepository;
import com.bproject.safety.module.rule.service.RuleRuntimeService;
import com.bproject.safety.module.video.VideoSegmentQuery;
import com.bproject.safety.module.video.VideoSegmentService;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.paho.client.mqttv3.IMqttClient;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.TextMessage;

/**
 * 独立边界深度审查报告（CarbonHigh-20261225）全部后端 P1 + P2 专项回归测试集。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.security.enabled=true",
        "app.security.browser-sso-only=false",
        "app.security.api-key=boundary-review-shared-machine-key-0123456789",
        "app.security.jwt-secret=boundary-review-hs256-secret-0123456789abcdefgh",
        "app.security.jwt-issuer=iam",
        "app.demo.seed-enabled=true",
        "app.demo.simulator-enabled=false"
})
@DisplayName("CarbonHigh 独立边界审查全量 P1 + P2 后端回归测试")
class CarbonHighBoundaryReviewRegressionTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String JWT_SECRET = "boundary-review-hs256-secret-0123456789abcdefgh";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private CollisionService collisionService;
    @Autowired private AlertService alertService;
    @Autowired private AuditLogService auditLogService;
    @Autowired private EdgeOpsService edgeOpsService;
    @Autowired private ServerDtsViewController serverDtsViewController;
    @Autowired private AiEventService aiEventService;

    @MockBean private ReadinessAggregator readinessAggregator;

    @BeforeEach
    void setUp() {
        ScsDatabaseSchemas.resetDefaults();
        ScsDatabaseSchemas.configure("safety", "safety");
        auditLogService.clearMemoryForTest();
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
        ScsDatabaseSchemas.resetDefaults();
    }

    @Test
    @DisplayName("P1-01 & P1-02：simulator-enabled=false 时手动状态覆写口 403 拒绝；真实运行遥测自动清除模拟待机覆写；全模块红线措辞清零")
    void p101AndP102SimulatorGateTelemetryAutoClearAndZeroShutdownWording() throws Exception {
        String adminJwt = signHs256("u-admin", List.of("ADMIN"), "scs");

        // 1. simulator-enabled=false 生产配置下，POST /api/v1/collision/devices/{id}/status 必须被 DemoFeatureGuard 拦截（403）
        mvc.perform(post("/api/v1/collision/devices/TIP-02/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"待机\"}"))
                .andExpect(status().isForbidden());

        // 2. 即使此前在演示模式留下了手动"待机"覆写，一旦收到真实非待机/速度>0 遥测，必须自动清除覆写并重新激活设备运行态
        try {
            collisionService.setDeviceStatus("TIP-02", "待机");
            DemoCollisionDevice overridden = collisionService.devices(null).stream()
                    .filter(d -> "TIP-02".equals(d.id)).findFirst().orElseThrow();
            assertThat(EquipmentZoneStatusService.isRunning(overridden)).isFalse();

            collisionService.applyExternalState(List.of(
                    new ExternalDeviceState("TIP-02", "作业中", 4.5, "西→东", "正常", "正常", "正常", null, null)));
            DemoCollisionDevice restored = collisionService.devices(null).stream()
                    .filter(d -> "TIP-02".equals(d.id)).findFirst().orElseThrow();
            assertThat(restored.status).isEqualTo("作业中");
            assertThat(EquipmentZoneStatusService.isRunning(restored)).isTrue();
        } finally {
            collisionService.setDeviceStatus("TIP-02", "auto");
        }

        // 3. EdgeOpsService 环境标识与离线动作文案：无硬编码 DEV（在 test profile 下为 TEST），无"设备停机/停车指令"红线文案
        Map<String, Object> opsOverview = edgeOpsService.overview();
        assertThat(String.valueOf(opsOverview.get("environment"))).isEqualTo("TEST");
        edgeOpsService.simulateDisconnect("EDGE-03");
        EdgePendingEvent offline = edgeOpsService.createLocalEvent(new EdgeOpsService.LocalEventRequest(
                "EDGE-03", "collision-risk", "紧急", null, null, null));
        assertThat(mapper.writeValueAsString(offline))
                .contains("非停机指令")
                .doesNotContain("设备停机")
                .doesNotContain("停车指令");
    }

    @Test
    @DisplayName("P1-03：RuleRuntimeService 按租户 ScopeTriple 分桶隔离，跨租户与 Mode.DENY 绝不串用他人规则与围栏")
    void p103RuleRuntimeMultiTenantBucketIsolation() {
        RuleRepository ruleRepo = mock(RuleRepository.class);
        FenceRepository fenceRepo = mock(FenceRepository.class);
        AlertService mockAlerts = mock(AlertService.class);
        RuleRuntimeService runtime = new RuleRuntimeService(ruleRepo, fenceRepo, mockAlerts, Clock.system(ZONE));

        DemoRule ruleTenantB = new DemoRule();
        ruleTenantB.id = "SIM-DEMO-SCS-20261113-RULE-02";
        ruleTenantB.name = "沈铁防撞距离";
        ruleTenantB.version = "v2.1";
        ruleTenantB.statusCode = RuleStatuses.ACTIVE;
        ruleTenantB.riskCode = RiskLevels.URGENT;
        ruleTenantB.params = List.of(DemoRule.Param.of("告警距离(m)", "9.0"));
        ruleTenantB.projectId = "PROJECT_B";
        ruleTenantB.regionId = "SHEN_TIE";
        ruleTenantB.subsystemCode = "SCS";

        DemoRule intrRuleB = new DemoRule();
        intrRuleB.id = "SIM-DEMO-SCS-20261113-RULE-03";
        intrRuleB.name = "沈铁闯入危险区";
        intrRuleB.version = "v1.4";
        intrRuleB.statusCode = RuleStatuses.ACTIVE;
        intrRuleB.riskCode = RiskLevels.SEVERE;
        intrRuleB.areas = List.of();
        intrRuleB.projectId = "PROJECT_B";
        intrRuleB.regionId = "SHEN_TIE";
        intrRuleB.subsystemCode = "SCS";

        DemoFence fenceTenantB = new DemoFence();
        fenceTenantB.id = "FENCE-ST-PRIVATE";
        fenceTenantB.name = "沈铁专属禁区";
        fenceTenantB.kind = "危险区域";
        fenceTenantB.area = "沈铁装卸区";
        fenceTenantB.statusCode = FenceStatuses.EFFECTIVE;
        fenceTenantB.polygon = List.of(new FencePoint(10, 10), new FencePoint(30, 10), new FencePoint(30, 30), new FencePoint(10, 30));
        fenceTenantB.projectId = "PROJECT_B";
        fenceTenantB.regionId = "SHEN_TIE";
        fenceTenantB.subsystemCode = "SCS";

        when(ruleRepo.findAll()).thenReturn(List.of(ruleTenantB, intrRuleB));
        when(fenceRepo.findAll()).thenReturn(List.of(fenceTenantB));
        runtime.refresh();

        DemoPersonnel p = new DemoPersonnel();
        p.id = "P-901";
        p.name = "藏铁作业员";
        p.jobNo = "XZ-01";
        p.braceletId = "WB-XZ01";

        // 1. 租户 PROJECT_B/SHEN_TIE 正常命中自身规则与围栏
        bindScopedUser("PROJECT_B", "SHEN_TIE");
        assertThat(runtime.matchCollision(8.2)).isPresent();
        assertThat(runtime.matchIntrusion(p, 20.0, 20.0, "未知区")).isPresent();

        // 2. 租户 PROJECT_C/SITE_C1 绝不跨租户命中沈铁规则或沈铁私有围栏（fail-closed）
        bindScopedUser("PROJECT_C", "SITE_C1");
        assertThat(runtime.matchCollision(2.0)).isEmpty();
        assertThat(runtime.matchIntrusion(p, 20.0, 20.0, "沈铁装卸区")).isEmpty();

        // 3. Mode.DENY 绝不命中任何规则
        bindDenyUser();
        assertThat(runtime.matchCollision(1.0)).isEmpty();
        assertThat(runtime.matchIntrusion(p, 20.0, 20.0, "沈铁装卸区")).isEmpty();

        // 4. 无租户上下文（遗留 X-API-Key）：只有一个租户时无歧义可匹配；出现第二个租户后不再匹配任何一家
        RequestContextHolder.resetRequestAttributes();
        assertThat(runtime.matchCollision(8.2)).isPresent();
        DemoFence fenceTenantC = fenceTenantB.copy();
        fenceTenantC.id = "FENCE-C1-PRIVATE";
        fenceTenantC.projectId = "PROJECT_C";
        fenceTenantC.regionId = "SITE_C1";
        when(fenceRepo.findAll()).thenReturn(List.of(fenceTenantB, fenceTenantC));
        runtime.refresh();
        assertThat(runtime.matchCollision(2.0)).isEmpty();
        assertThat(runtime.matchIntrusion(p, 20.0, 20.0, "沈铁装卸区")).isEmpty();
        bindScopedUser("PROJECT_B", "SHEN_TIE");
        assertThat(runtime.matchCollision(8.2)).isPresent();
    }

    @Test
    @DisplayName("P1-04 & P2-02：只读 peek() 绝不推进 tracks 状态机吞没告警；过期定位多次 overlay() 稳定返回 expired")
    void p104AndP202ReadonlyPeekDoesNotSwallowAlertAndExpiredOverlayRemainsStable() {
        AtomicLong nowMs = new AtomicLong(Instant.parse("2026-12-25T08:00:00Z").toEpochMilli());
        Clock mutableClock = new Clock() {
            @Override public ZoneId getZone() { return ZONE; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
        };

        InMemoryPersonnelRepository personRepo = new InMemoryPersonnelRepository();
        DemoPersonnel worker = new DemoPersonnel();
        worker.id = "P-PEEK-01";
        worker.name = "赵强";
        worker.jobNo = "J-088";
        worker.braceletId = "WB-088";
        worker.team = "装卸一班";
        worker.statusCode = "ONLINE";
        worker.riskCode = "NORMAL";
        worker.area = "钢筋库07跨";
        worker.x = 20;
        worker.y = 20;
        personRepo.save(worker);

        InMemoryFenceRepository fenceRepo = new InMemoryFenceRepository();
        DemoFence dangerFence = new DemoFence();
        dangerFence.id = "FENCE-DANGER-TEST";
        dangerFence.name = "高压测试禁区";
        dangerFence.kind = "危险区域";
        dangerFence.tone = "danger";
        dangerFence.area = "钢筋库07跨";
        dangerFence.riskCode = RiskLevels.URGENT;
        dangerFence.version = "v1.0";
        dangerFence.statusCode = FenceStatuses.EFFECTIVE;
        dangerFence.bufferDistance = 2.0;
        dangerFence.polygon = List.of(new FencePoint(10, 10), new FencePoint(30, 10), new FencePoint(30, 30), new FencePoint(10, 30));
        fenceRepo.save(dangerFence);

        InMemoryAlertRepository alertRepo = new InMemoryAlertRepository();
        AlertNumberGenerator numGen = () -> "ALM-PEEK-" + UUID.randomUUID().toString().substring(0, 6);
        AlertService localAlertSvc = new AlertService(
                alertRepo, new IdempotencyService(null, 60L),
                new DemoUserProperties("USR-001", "安全员", "ADMIN", "安全组", "白班", true),
                new DemoMasterData(), mutableClock, AlertChangeNotifier.NOOP, numGen, null, null);
        PersonnelZoneRiskService zoneRisk = new PersonnelZoneRiskService(fenceRepo, mutableClock, 10L);
        DomainLivePublisher dummyPub = new DomainLivePublisher(
                new WebSocketSessionRegistry(), mapper, mutableClock, new LiveEventGate());
        PersonnelPositionService posSvc = new PersonnelPositionService(personRepo, dummyPub, mutableClock, null, 30L);
        ReflectionTestUtils.setField(posSvc, "zoneRisk", zoneRisk);
        ReflectionTestUtils.setField(posSvc, "alertService", localAlertSvc);

        // 1. 连续多次只读 peek() 命中危险区：只读展示 IN_DANGER，但绝不改写内部 tracks 状态机
        List<DemoFence> fences = fenceRepo.findAll();
        var peek1 = zoneRisk.peek(worker.id, worker.x, worker.y, false, fences);
        var peek2 = zoneRisk.peek(worker.id, worker.x, worker.y, false, fences);
        assertThat(peek1.status()).isEqualTo(PersonnelZoneRiskService.IN_DANGER);
        assertThat(peek2.status()).isEqualTo(PersonnelZoneRiskService.IN_DANGER);
        assertThat(alertRepo.findAll()).isEmpty();

        // 2. 紧接着真实 UWB 定位上报到达：边沿触发正常生效，成功建出人员闯入禁区告警（未被 GET 吞没！）
        assertThat(posSvc.apply("P-PEEK-01", 20.0, 20.0, 92, 0.3, null, null, "uwb-bridge")).isTrue();
        assertThat(alertRepo.findAll()).hasSize(1);
        assertThat(alertRepo.findAll().get(0).dedupKey).contains("PERSON_INTRUSION:P-PEEK-01");

        // 3. P2-02：推进时钟超过 30s TTL 后，连续两次只读 overlay() 均稳定返回 positionSource="expired"，不跳变回 snapshot
        nowMs.addAndGet(45_000L);
        DemoPersonnel ov1 = posSvc.overlay(worker.copy());
        DemoPersonnel ov2 = posSvc.overlay(worker.copy());
        assertThat(ov1.positionSource).isEqualTo("expired");
        assertThat(ov2.positionSource).isEqualTo("expired");
    }

    @Test
    @DisplayName("P1-05 & P2-03：ServerDtsViewController 阻断跨租户参数篡改与 DENY 作用域（403），并联动 SYS 动态防碰撞阈值")
    void p105AndP203DtsViewScopeEnforcementAndDynamicThresholds() {
        // 1. 藏铁租户试图通过 query 参数篡改请求沈铁 PROJECT_B/SHEN_TIE -> 403 FORBIDDEN（零沈铁 cadPairs 泄露）
        bindScopedUser("PROJECT_C", "XIZANG_TIE");
        assertThatThrownBy(() -> serverDtsViewController.overlay("PROJECT_B", null, "SHEN_TIE", null, null, null, null, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).status())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // test profile 无中心库：临时关闭摄像头台账引用数据源，避免 overlay 走 JDBC 兜底连接
        Object oldRefs = ReflectionTestUtils.getField(aiEventService, "centralReferences");
        ReflectionTestUtils.setField(aiEventService, "centralReferences", null);
        try {
            // 2. 藏铁租户合法请求自身范围 -> 200 且作用域信封严格为 PROJECT_C/XIZANG_TIE
            var ownOverlay = serverDtsViewController.overlay("PROJECT_C", null, "XIZANG_TIE", null, null, null, null, null);
            assertThat(ownOverlay.path("project_id").asText()).isEqualTo("PROJECT_C");
            assertThat(ownOverlay.path("region_id").asText()).isEqualTo("XIZANG_TIE");

            // 3. Mode.DENY 必须 403
            bindDenyUser();
            assertThatThrownBy(() -> serverDtsViewController.alerts(null, null, null, null, null, null, null, null))
                    .isInstanceOf(ApiException.class)
                    .extracting(ex -> ((ApiException) ex).status())
                    .isEqualTo(HttpStatus.FORBIDDEN);

            // 4. P2-03：ServerDtsViewController 动态读取 SysEffectiveConfigClient 防碰撞阈值
            SysEffectiveConfigClient mockSys = mock(SysEffectiveConfigClient.class);
            when(mockSys.isConfigured()).thenReturn(true);
            when(mockSys.collisionDistanceThresholds("PROJECT_B", "SHEN_TIE")).thenReturn(new double[]{15.0, 10.0, 6.0});
            when(mockSys.dtsPushMinLevel("PROJECT_B", "SHEN_TIE")).thenReturn("WARNING");
            Object oldSys = ReflectionTestUtils.getField(serverDtsViewController, "sysEffectiveConfigClient");
            try {
                ReflectionTestUtils.setField(serverDtsViewController, "sysEffectiveConfigClient", mockSys);
                RequestContextHolder.resetRequestAttributes();
                var stOverlay = serverDtsViewController.overlay("PROJECT_B", null, "SHEN_TIE", null, null, null, null, null);
                assertThat(stOverlay.path("anti_collision_pairs")).isNotEmpty();
                assertThat(stOverlay.path("anti_collision_pairs").get(0).path("warn_threshold_m").asDouble()).isEqualTo(15.0);
                assertThat(stOverlay.path("anti_collision_pairs").get(0).path("stop_threshold_m").asDouble()).isEqualTo(10.0);
            } finally {
                ReflectionTestUtils.setField(serverDtsViewController, "sysEffectiveConfigClient", oldSys);
            }
        } finally {
            ReflectionTestUtils.setField(aiEventService, "centralReferences", oldRefs);
        }
    }

    @Test
    @DisplayName("P1-06：fence.changed 支持按 deviceIds 回退查 collision_device + 总览/大屏权限；alert/ai 跨副本经 Coreflux 广播且防回环去重")
    void p106FenceDeviceFallbackAndAlertAiCrossReplicaBroadcast() throws Exception {
        // 1. ScopedLiveEventPolicy：fence.changed 缺 fenceId 时回退查 collision_device，且授权 SCS:overview / SCS:safety-screen
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:p106_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        JdbcTemplate h2 = new JdbcTemplate(ds);
        h2.execute("CREATE SCHEMA safety");
        h2.execute("CREATE TABLE safety.collision_device (device_code VARCHAR(64) PRIMARY KEY, project_id VARCHAR(64), region_id VARCHAR(64), subsystem_code VARCHAR(32))");
        h2.update("INSERT INTO safety.collision_device VALUES ('TIP-02', 'PROJECT_B', 'SHEN_TIE', 'SCS')");

        ScopedLiveEventPolicy policy = new ScopedLiveEventPolicy(new NamedParameterJdbcTemplate(ds));
        var audience = policy.resolve("fence.changed", mapper.readTree("{\"source\":\"device-status\",\"deviceIds\":[\"TIP-02\"]}"));
        assertThat(audience.resolved()).isTrue();
        assertThat(audience.scopes()).containsExactly(new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS"));

        ScopeTriple shenTie = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
        var overviewActor = new ScsLocalPolicy.Actor("u-ov", "u-ov", Set.of("OPERATOR"),
                Set.of("safety:home:map:view"), false, false,
                buildUserContext("u-ov", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(shenTie),
                        Map.of("SCS:overview", Set.of("VIEW"))));
        var screenActor = new ScsLocalPolicy.Actor("u-sc", "u-sc", Set.of("OPERATOR"),
                Set.of("safety:screen:view"), false, false,
                buildUserContext("u-sc", "L4_OPERATOR", true, ScopeSql.Mode.SCOPED, List.of(shenTie),
                        Map.of("SCS:safety-screen", Set.of("VIEW"))));
        assertThat(ScopedLiveEventPolicy.permits(overviewActor, "fence.changed", audience)).isTrue();
        assertThat(ScopedLiveEventPolicy.permits(screenActor, "fence.changed", audience)).isTrue();
        assertThat(ScopedLiveEventPolicy.permits(screenActor, "collision.changed", audience)).isTrue();

        // 未知设备 fail-closed
        var unknownAud = policy.resolve("fence.changed", mapper.readTree("{\"source\":\"device-status\",\"deviceIds\":[\"UNKNOWN-99\"]}"));
        assertThat(unknownAud.resolved()).isFalse();

        // 2. 双副本 Pod A (Alert & AI Notifier) -> Coreflux MQTT -> Pod B (DomainLivePublisher) 跨实例转发 + 自回环抑制 + eventId 防重
        CorefluxProperties mqttProps = new CorefluxProperties(
                true, "tcp://coreflux.bpoc-cloud.svc.cluster.local:1883", "", "", "",
                20, 5, 5, 1, true, "scs/live/events", "");
        IMqttClient clientA = mock(IMqttClient.class);
        IMqttClient clientB = mock(IMqttClient.class);
        when(clientA.isConnected()).thenReturn(true);
        when(clientB.isConnected()).thenReturn(true);
        AtomicReference<byte[]> wirePacket = new AtomicReference<>();
        doAnswer(inv -> {
            MqttMessage msg = inv.getArgument(1);
            wirePacket.set(msg.getPayload());
            return null;
        }).when(clientA).publish(eq("scs/live/events"), any(MqttMessage.class));

        Constructor<CorefluxMqttGateway> gwCtor = CorefluxMqttGateway.class.getDeclaredConstructor(
                CorefluxProperties.class,
                Class.forName("com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway$ClientFactory"),
                String.class);
        gwCtor.setAccessible(true);
        Object factoryA = java.lang.reflect.Proxy.newProxyInstance(
                CorefluxMqttGateway.class.getClassLoader(),
                new Class<?>[]{Class.forName("com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway$ClientFactory")},
                (p, m, a) -> clientA);
        Object factoryB = java.lang.reflect.Proxy.newProxyInstance(
                CorefluxMqttGateway.class.getClassLoader(),
                new Class<?>[]{Class.forName("com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway$ClientFactory")},
                (p, m, a) -> clientB);

        CorefluxMqttGateway gwPodA = gwCtor.newInstance(mqttProps, factoryA, "scs-pod-a");
        CorefluxMqttGateway gwPodB = gwCtor.newInstance(mqttProps, factoryB, "scs-pod-b");
        ReflectionTestUtils.invokeMethod(gwPodA, "ensureConnected");
        ReflectionTestUtils.invokeMethod(gwPodB, "ensureConnected");

        WebSocketSessionRegistry regPodA = mock(WebSocketSessionRegistry.class);
        WebSocketSessionRegistry regPodB = mock(WebSocketSessionRegistry.class);
        List<String> podAMessages = new ArrayList<>();
        List<String> podBMessages = new ArrayList<>();
        doAnswer(inv -> { podAMessages.add(((TextMessage) inv.getArgument(0)).getPayload()); return null; })
                .when(regPodA).broadcast(any(TextMessage.class));
        doAnswer(inv -> { podBMessages.add(((TextMessage) inv.getArgument(0)).getPayload()); return null; })
                .when(regPodB).broadcast(any(TextMessage.class));

        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-25T10:00:00Z"), ZONE);
        LiveEventGate gateA = new LiveEventGate();
        DomainLivePublisher pubPodA = new DomainLivePublisher(regPodA, mapper, fixedClock, gateA, gwPodA);
        DomainLivePublisher pubPodB = new DomainLivePublisher(regPodB, mapper, fixedClock, new LiveEventGate(), gwPodB);
        ReflectionTestUtils.invokeMethod(pubPodA, "subscribeCrossReplicaBroadcast");
        ReflectionTestUtils.invokeMethod(pubPodB, "subscribeCrossReplicaBroadcast");

        WebSocketAlertChangeNotifier alertNotifierA = new WebSocketAlertChangeNotifier(regPodA, mapper, fixedClock, gateA, gwPodA);
        WebSocketAiChangeNotifier aiNotifierA = new WebSocketAiChangeNotifier(regPodA, mapper, fixedClock, gateA, gwPodA);

        DemoAlert demoAlert = new DemoAlert();
        demoAlert.id = "ALM-REPLICA-01";
        demoAlert.title = "跨副本告警推送验证";
        demoAlert.riskCode = RiskLevels.URGENT;
        demoAlert.statusCode = "PENDING_CONFIRM";
        alertNotifierA.changed("new", demoAlert);

        assertThat(podAMessages).hasSize(1);
        assertThat(wirePacket.get()).isNotNull();

        // Pod A 收到自身回环 -> 丢弃，绝不二次广播；Pod B 收到 -> 广播 1 次；Broker 重复投递同一包 -> Pod B 按 eventId 防重不二次广播
        gwPodA.messageArrived("scs/live/events", new MqttMessage(wirePacket.get()));
        gwPodB.messageArrived("scs/live/events", new MqttMessage(wirePacket.get()));
        gwPodB.messageArrived("scs/live/events", new MqttMessage(wirePacket.get()));
        assertThat(podAMessages).hasSize(1);
        assertThat(podBMessages).hasSize(1);
        assertThat(podBMessages.get(0)).contains("alert.new").contains("ALM-REPLICA-01");

        // AI 事件同样跨副本投递至 Pod B
        DemoAiEvent aiEvt = new DemoAiEvent();
        aiEvt.id = "AI-REPLICA-01";
        aiEvt.type = "未佩戴安全帽";
        aiEvt.statusCode = "PENDING";
        aiEvt.confidence = 91.5;
        aiNotifierA.changed("new", aiEvt);
        gwPodB.messageArrived("scs/live/events", new MqttMessage(wirePacket.get()));
        assertThat(podBMessages).hasSize(2);
        assertThat(podBMessages.get(1)).contains("ai.new").contains("AI-REPLICA-01");
    }

    @Test
    @DisplayName("P1-07：防碰撞雷达传入 NaN / Infinity / 负数距离绝不被洗白为 SAFE，而是转入 UNCERTAIN 传感器异常态")
    void p107CollisionRejectsNanAndInfinityNeverWhitewashedAsSafe() {
        CollisionRepository repo = mock(CollisionRepository.class);
        DemoCollisionDevice veh = new DemoCollisionDevice();
        veh.id = "VEH-07";
        veh.name = "转运车 07";
        DemoCollisionDevice tip = new DemoCollisionDevice();
        tip.id = "TIP-02";
        tip.name = "翻箱机 02";
        when(repo.findById("VEH-07")).thenReturn(Optional.of(veh));
        when(repo.findById("TIP-02")).thenReturn(Optional.of(tip));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        InMemoryAlertRepository alertRepo = new InMemoryAlertRepository();
        Clock clock = Clock.fixed(Instant.parse("2026-12-25T09:00:00Z"), ZONE);
        AlertService localAlerts = new AlertService(
                alertRepo, new IdempotencyService(null, 60L),
                new DemoUserProperties("USR-001", "安全员", "ADMIN", "安全组", "白班", true),
                new DemoMasterData(), clock, AlertChangeNotifier.NOOP, () -> "ALM-COL-" + UUID.randomUUID(),
                null, null);
        CollisionService svc = new CollisionService(
                repo, localAlerts,
                new DomainLivePublisher(new WebSocketSessionRegistry(), mapper, clock, new LiveEventGate()),
                clock, new LiveEventGate());
        svc.resetAllPairs();

        for (double invalidDist : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -3.5, 999.0}) {
            var res = svc.applyExternalRadar(List.of(
                    new ExternalRadarReading("VEH-07", invalidDist, Double.NaN, 85.0, "NORMAL",
                            Double.NaN, Double.POSITIVE_INFINITY, -5.0, Double.NaN, true)));
            assertThat(res.applied()).isZero();
            assertThat(res.ignored()).contains("VEH-07");
        }
        var pair = svc.visiblePairs(Set.of("VEH-07", "TIP-02")).stream()
                .filter(p -> ("VEH-07".equals(p.fromId()) && "TIP-02".equals(p.toId()))
                        || ("TIP-02".equals(p.fromId()) && "VEH-07".equals(p.toId())))
                .findFirst().orElseThrow();
        assertThat(pair.state()).isEqualTo("uncertain");
        assertThat(pair.riskCode()).isNotEqualTo("SAFE");
    }

    @Test
    @DisplayName("P1-08：VideoSegmentService 复盘流脱敏、非沈铁禁回退 CAD、裸 rtsp 禁标可播、>24h 拦截与中文区域兼容")
    void p108VideoReviewSanitizationScopeGateMaxSpanAndChineseArea() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-25T10:00:00Z"), ZONE);
        VideoSegmentService svc = new VideoSegmentService(null, mapper, clock, "CAD-ZSB-V1.1");

        // 1. enrichReviewVideoIndex：抹除 api_key / signature / user:pass@，裸 rtsp:// 标 playbackAvailable=false，https:// 标 true
        Map<String, Object> rawReview = Map.of("cameras", List.of(
                Map.of("cameraId", "CAM-KEY", "clipId", "C1", "status", "AVAILABLE",
                        "streamUrl", "https://video.example.com/live/c1.m3u8?api_key=SECRET_KEY_999"),
                Map.of("cameraId", "CAM-SIG", "clipId", "C2", "status", "AVAILABLE",
                        "streamUrl", "https://video.example.com/live/c2.m3u8?signature=SIG_TOKEN_888"),
                Map.of("cameraId", "CAM-RTSP", "clipId", "C3", "status", "AVAILABLE",
                        "streamUrl", "rtsp://10.10.1.8:554/ch1"),
                Map.of("cameraId", "CAM-HLS", "clipId", "C4", "status", "AVAILABLE",
                        "streamUrl", "https://video.example.com/live/c4.m3u8")));
        var enriched = svc.enrichReviewVideoIndex(rawReview, "CRANE-01", OffsetDateTime.parse("2026-12-25T10:00:00+08:00"));
        assertThat(enriched.toString()).doesNotContain("SECRET_KEY_999").doesNotContain("SIG_TOKEN_888");
        assertThat(enriched.path("cameras").get(0).path("streamUrl").isNull()).isTrue();
        assertThat(enriched.path("cameras").get(0).path("playbackAvailable").asBoolean()).isFalse();
        assertThat(enriched.path("cameras").get(1).path("streamUrl").isNull()).isTrue();
        assertThat(enriched.path("cameras").get(1).path("playbackAvailable").asBoolean()).isFalse();
        assertThat(enriched.path("cameras").get(2).path("streamUrl").asText()).isEqualTo("rtsp://10.10.1.8:554/ch1");
        assertThat(enriched.path("cameras").get(2).path("playbackAvailable").asBoolean()).isFalse();
        assertThat(enriched.path("cameras").get(3).path("streamUrl").asText()).isEqualTo("https://video.example.com/live/c4.m3u8");
        assertThat(enriched.path("cameras").get(3).path("playbackAvailable").asBoolean()).isTrue();

        // 驼峰、厂商前后缀、分号分隔与 fragment 里的凭据同样拦截；普通业务参数不误伤
        for (String leaky : List.of("accessToken=LEAK", "session_token=LEAK", "wsSecret=LEAK", "X-Amz-Signature=LEAK",
                "auth_key=LEAK", "AccessKeyId=LEAK", "sign=LEAK", "a=1;token=LEAK")) {
            assertThat(reviewStreamUrl(svc, "https://video.example.com/c.m3u8?ch=1&" + leaky)).as(leaky).isNull();
        }
        assertThat(reviewStreamUrl(svc, "https://video.example.com/c.m3u8#token=LEAK")).isNull();
        assertThat(reviewStreamUrl(svc, "https://video.example.com/c.m3u8?channel=1&profile=main&design=2"))
                .isEqualTo("https://video.example.com/c.m3u8?channel=1&profile=main&design=2");

        // 2. 非沈铁租户（PROJECT_C/SITE_C1）空片段复盘时严禁回退注入沈铁 8 路 CAD 摄像头
        bindScopedUser("PROJECT_C", "SITE_C1");
        var nonShenTieFallback = svc.enrichReviewVideoIndex(Map.of(), "CRANE-C1", OffsetDateTime.parse("2026-12-25T10:00:00+08:00"));
        assertThat(nonShenTieFallback.path("cameras")).isEmpty();
        assertThat(nonShenTieFallback.path("attributionFallback").asBoolean()).isFalse();

        // 3. 受控中文 areaCode 兼容（不抛 400），且 >24h 时间跨度显式拦截 400
        RequestContextHolder.resetRequestAttributes();
        var cnCams = svc.listCameras("SCS", "PROJECT_B", "SHEN_TIE", "翻箱机区", null);
        assertThat(cnCams.cameras()).isNotEmpty();
        assertThat(VideoSegmentQuery.of("SCS", null, "TIPPER-02", "装卸区 A",
                "2026-12-25T08:00:00+08:00", "2026-12-25T12:00:00+08:00").areaCode()).isEqualTo("装卸区 A");

        assertThatThrownBy(() -> svc.searchRecordings("SCS", "CAM-07",
                "2026-12-20T00:00:00+08:00", "2026-12-25T00:00:00+08:00", "ALL"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("24 小时");
        assertThatThrownBy(() -> svc.issuePlaybackUrl("SCS", "CAM-07",
                "2026-12-20T00:00:00+08:00", "2026-12-22T00:00:00+08:00", "HLS", null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("24 小时");
    }

    @Test
    @DisplayName("P1-11：跨午夜（23:55 -> 次日 00:03）保存告警与 AI 事件时，历史确认/处置/复核时间锚定在 12-25，零 +24h 未来漂移")
    void p111CrossMidnightSaveNeverDriftsTimestampsIntoFuture() {
        DriverManagerDataSource rawDs = new DriverManagerDataSource(
                "jdbc:h2:mem:p111_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        JdbcTemplate h2 = new JdbcTemplate(rawDs);
        h2.execute("CREATE SCHEMA safety");
        createH2AlertAndAiTables(h2);

        javax.sql.DataSource pgDs = wrapH2PgCompatDataSource(rawDs);
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(pgDs);
        // 模拟跨午夜后的当前系统时钟：2026-12-26 00:03:00+08:00
        Clock afterMidnightClock = Clock.fixed(OffsetDateTime.parse("2026-12-26T00:03:00+08:00").toInstant(), ZONE);

        JdbcAlertRepository alertRepo = new JdbcAlertRepository(named, mapper, new DemoMasterData(), afterMidnightClock);
        DemoAlert nightAlert = new DemoAlert();
        nightAlert.id = "ALM-NIGHT-001";
        nightAlert.title = "夜班跨零点边界验证";
        nightAlert.source = "人员安全";
        nightAlert.eventType = "电子围栏越界";
        nightAlert.riskCode = RiskLevels.SEVERE;
        nightAlert.statusCode = "CLOSED";
        nightAlert.occurredAt = OffsetDateTime.parse("2026-12-25T23:55:00+08:00");
        nightAlert.confirmUser = "李娜";
        nightAlert.confirmTime = "23:56:10"; // 故意仅传 HH:mm:ss 验证历史兜底也不漂移
        nightAlert.treatment = new TreatmentRecord(List.of("现场劝离"), "已解除", null, null, "23:58:20", "王建国");
        nightAlert.closedAt = OffsetDateTime.parse("2026-12-26T00:03:00+08:00");
        nightAlert.updatedAt = nightAlert.closedAt;
        alertRepo.save(nightAlert);

        DemoAlert reloadedAlert = alertRepo.findById("ALM-NIGHT-001").orElseThrow();
        assertThat(reloadedAlert.confirmedAt).isEqualTo(OffsetDateTime.parse("2026-12-25T23:56:10+08:00"));
        assertThat(reloadedAlert.treatment.submittedAt()).isEqualTo(OffsetDateTime.parse("2026-12-25T23:58:20+08:00"));
        assertThat(reloadedAlert.confirmedAt.isBefore(reloadedAlert.closedAt)).isTrue();
        assertThat(reloadedAlert.treatment.submittedAt().isBefore(reloadedAlert.closedAt)).isTrue();

        JdbcAiEventRepository aiRepo = new JdbcAiEventRepository(named, mapper, new DemoMasterData(), afterMidnightClock);
        DemoAiEvent nightAi = new DemoAiEvent();
        nightAi.id = "AI-NIGHT-001";
        nightAi.type = "未佩戴安全帽";
        nightAi.camera = "CAM-05";
        nightAi.area = "REBAR_HANDOVER";
        nightAi.confidence = 93.0;
        nightAi.threshold = 80.0;
        nightAi.statusCode = "CONFIRMED";
        nightAi.riskCode = "HIGH";
        nightAi.occurredAt = OffsetDateTime.parse("2026-12-25T23:54:00+08:00");
        nightAi.reviewer = "李娜";
        nightAi.reviewTime = "23:57:05";
        nightAi.timeline = List.of(new AiTimelineNode("23:57:05", "李娜确认违规", "done", "CONFIRMED", 1));
        aiRepo.save(nightAi);

        DemoAiEvent reloadedAi = aiRepo.findById("AI-NIGHT-001").orElseThrow();
        assertThat(reloadedAi.reviewedAt).isEqualTo(OffsetDateTime.parse("2026-12-25T23:57:05+08:00"));
        assertThat(reloadedAi.timeline).hasSize(1);
        assertThat(reloadedAi.timeline.get(0).at()).isEqualTo(OffsetDateTime.parse("2026-12-25T23:57:05+08:00"));
    }

    @Test
    @DisplayName("P1-12：/api/v1/ops/audit-logs/integrity?taskId= 支持多租户隔离下按工单号即时重算哈希核验（≤2s）并检出篡改")
    void p112AuditIntegrityByTaskIdVerificationAndMultiTenantIsolation() throws Exception {
        bindScopedUser("PROJECT_B", "SHEN_TIE");
        auditLogService.appendBusinessAudit("USER", "u-st", "OPERATOR", "TASK_INTERLOCK_PERMIT",
                "WORK_ORDER", "TL-GY000001", "CRANE-01", "REQ-01", "TR-01",
                Map.of("taskId", "TL-GY000001", "summary", "工单 TL-GY000001 安全许可核验通过"));
        auditLogService.appendBusinessAudit("USER", "u-st", "OPERATOR", "TASK_ALERT_CLOSED",
                "WORK_ORDER", "TL-GY000001", "CRANE-01", "REQ-02", "TR-02",
                Map.of("taskId", "TL-GY000001", "summary", "工单 TL-GY000001 关联告警闭环"));

        // 相近单号不得混入：前缀相同的更长单号与带后缀的子单号
        for (String near : List.of("TL-GY0000010", "TL-GY000001-2")) {
            auditLogService.appendBusinessAudit("USER", "u-st", "OPERATOR", "TASK_INTERLOCK_PERMIT",
                    "WORK_ORDER", near, "CRANE-01", "REQ-" + near, "TR-03",
                    Map.of("taskId", near, "summary", "工单 " + near + " 安全许可核验通过"));
        }

        var reportB = auditLogService.verifyIntegrity("TL-GY000001");
        assertThat(reportB.valid()).isTrue();
        assertThat(reportB.checkedCount()).isEqualTo(2);
        assertThat(reportB.taskId()).isEqualTo("TL-GY000001");
        assertThat(reportB.elapsedMs()).isNotNull().isLessThan(2000L);

        // 跨租户（PROJECT_C/SITE_C1）核验同一单号：严格隔离，checkedCount=0，不泄露沈铁单据存在性
        bindScopedUser("PROJECT_C", "SITE_C1");
        var reportC = auditLogService.verifyIntegrity("TL-GY000001");
        assertThat(reportC.valid()).isTrue();
        assertThat(reportC.checkedCount()).isZero();

        // HTTP Controller ?taskId= 契约测试（全链不带参也 100% 向后兼容）
        RequestContextHolder.resetRequestAttributes();
        String adminJwt = signHs256("u-admin", List.of("ADMIN"), "scs");
        mvc.perform(get("/api/v1/ops/audit-logs/integrity")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .param("taskId", "TL-GY000001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.checkedCount").value(2))
                .andExpect(jsonPath("$.taskId").value("TL-GY000001"))
                .andExpect(jsonPath("$.elapsedMs").isNumber());

        mvc.perform(get("/api/v1/ops/audit-logs/integrity")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true));

        // 篡改该单号首条记录的明细：按单号核验必须报异常并定位到该记录；相近单号不受牵连
        @SuppressWarnings("unchecked")
        List<Object> rows = (List<Object>) ReflectionTestUtils.getField(auditLogService, "memoryAudit");
        Object first = rows.get(0);
        var components = first.getClass().getRecordComponents();
        Object[] values = new Object[components.length];
        Class<?>[] types = new Class<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            var accessor = components[i].getAccessor();
            accessor.setAccessible(true);
            types[i] = components[i].getType();
            values[i] = accessor.invoke(first);
            if ("detailJson".equals(components[i].getName())) {
                values[i] = String.valueOf(values[i]).replace("安全许可核验通过", "安全许可核验未通过");
            }
        }
        Constructor<?> ctor = first.getClass().getDeclaredConstructor(types);
        ctor.setAccessible(true);
        rows.set(0, ctor.newInstance(values));
        var tampered = auditLogService.verifyIntegrity("TL-GY000001");
        assertThat(tampered.valid()).isFalse();
        assertThat(tampered.detail()).contains("篡改");
        assertThat(tampered.firstBrokenId()).isNotBlank();
        assertThat(auditLogService.verifyIntegrity("TL-GY0000010").valid()).isTrue();
        auditLogService.clearMemoryForTest();
    }

    @Test
    @DisplayName("P2-01 / P2-04 / P2-08：对账预热键带 scopeNs 前缀、completedAt 按 Instant 排序、跨租户混批 403、SLA 上界 43200 校验")
    void p201P204P208EdgeReconcileAndSlaUpperBoundChecks() {
        // 1. P2-04：AlertService.assign 拒绝 > 43200 分钟或 <= 0 分钟的异常 SLA 时限
        DemoAlert created = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                "人员安全", "P204:TEST:" + UUID.randomUUID(), "SLA 上界测试告警", "人员越界",
                RiskLevels.SEVERE, "装卸区 A", "张伟", null, null, "FENCE", "FENCE-01", "v1.0", 0,
                null, "测试触发", "测试生成"));
        alertService.confirm(created.id, null, null);
        assertThatThrownBy(() -> alertService.assign(created.id,
                new AssignRequest("王建国", "USR-002", "王建国", "紧急", 50_000, null, null, "超限"), null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("43200");

        // 2. P2-08：seedBaselineFromQueue 携带 scopeNs:: 前缀，乱序事件可准确命中预热时序基线
        InMemoryEdgeEventQueueRepository queueRepo = new InMemoryEdgeEventQueueRepository();
        EdgePendingEvent pending = new EdgePendingEvent();
        pending.eventId = "EP-01";
        pending.businessKey = "CRANE-01";
        pending.edgeOccurredAt = OffsetDateTime.parse("2026-12-25T10:00:00+08:00");
        queueRepo.save(pending);

        Clock fixed = Clock.fixed(OffsetDateTime.parse("2026-12-25T10:02:00+08:00").toInstant(), ZONE);
        EdgeIngestReconcileService recSvc = new EdgeIngestReconcileService(
                queueRepo, new InMemoryOpsEventLogRepository(), auditLogService, mapper, fixed, 300L, 60L, 7L);

        bindScopedUser("PROJECT_B", "SHEN_TIE");
        recSvc.seedBaselineFromQueue();
        var batch = recSvc.submit(new EdgeIngestReconcileService.BatchRequest(
                "edge-gw", "B-SEED-1", "EDGE-03",
                List.of(new EdgeIngestReconcileService.IngestItem(
                        "EV-LATE-1", "CRANE-01", "collision-risk",
                        "2026-12-25T09:59:00+08:00", null, 1L, "B-SEED-1", null)),
                1, null, null));
        assertThat(batch.outOfOrderCount()).isEqualTo(1);

        // 3. P2-01：无绑定上下文下，若单批同时混入 PROJECT_B 与 PROJECT_C 设备，反查归属表直接 403 拒绝防混写
        RequestContextHolder.resetRequestAttributes();
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:p201_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        JdbcTemplate h2 = new JdbcTemplate(ds);
        h2.execute("CREATE SCHEMA safety");
        h2.execute("CREATE TABLE safety.collision_device (device_code VARCHAR(64) PRIMARY KEY, project_id VARCHAR(64), region_id VARCHAR(64), subsystem_code VARCHAR(32))");
        h2.update("INSERT INTO safety.collision_device VALUES ('CRANE-01', 'PROJECT_B', 'SHEN_TIE', 'SCS')");
        h2.update("INSERT INTO safety.collision_device VALUES ('CRANE-C1', 'PROJECT_C', 'SITE_C1', 'SCS')");
        ReflectionTestUtils.setField(recSvc, "attributionJdbc", new NamedParameterJdbcTemplate(ds));
        // 模拟遗留 X-API-Key 边缘上报：不绑定租户上下文，仅携带 SCS_LEGACY_MACHINE_INGRESS 标记
        MockHttpServletRequest legacyReq = new MockHttpServletRequest("POST", "/api/v1/edge/reconcile/batches");
        legacyReq.setAttribute("SCS_LEGACY_MACHINE_INGRESS", Boolean.TRUE);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(legacyReq));

        assertThatThrownBy(() -> recSvc.submit(new EdgeIngestReconcileService.BatchRequest(
                "legacy-gw", "B-MIXED", null,
                List.of(
                        new EdgeIngestReconcileService.IngestItem("M1", "CRANE-01", "collision-risk", "2026-12-25T10:01:00+08:00", null, 1L, "B-MIXED", null),
                        new EdgeIngestReconcileService.IngestItem("M2", "CRANE-C1", "collision-risk", "2026-12-25T10:01:05+08:00", null, 2L, "B-MIXED", null)
                ), 2, null, null)))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("P1-11（阻断#1回归）：亚秒 occurredAt（.456）+ 同秒 HH:mm:ss 及 AiEventService 初始时间线锚定当日，绝不漂移 +24h")
    void p111SubSecondSameSecondAnchorNeverDrifts24Hours() {
        DriverManagerDataSource rawDs = new DriverManagerDataSource(
                "jdbc:h2:mem:p111_subsec_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        JdbcTemplate h2 = new JdbcTemplate(rawDs);
        h2.execute("CREATE SCHEMA safety");
        createH2AlertAndAiTables(h2);

        javax.sql.DataSource pgDs = wrapH2PgCompatDataSource(rawDs);
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(pgDs);
        OffsetDateTime subSecNow = OffsetDateTime.parse("2026-12-26T10:15:30.456+08:00");
        Clock subSecClock = Clock.fixed(subSecNow.toInstant(), ZONE);

        // 1. JdbcAiEventRepository：occurredAt 含 .456 毫秒，节点与 reviewTime 仅存同秒 "10:15:30"（at == null），落库必须锚定 12-26 而非 12-27
        JdbcAiEventRepository aiRepo = new JdbcAiEventRepository(named, mapper, new DemoMasterData(), subSecClock);
        DemoAiEvent sameSecAi = new DemoAiEvent();
        sameSecAi.id = "AI-SUBSEC-001";
        sameSecAi.type = "未佩戴安全帽";
        sameSecAi.camera = "CAM-07";
        sameSecAi.area = "装卸区 B";
        sameSecAi.confidence = 96.2;
        sameSecAi.threshold = 85.0;
        sameSecAi.statusCode = "CONFIRMED";
        sameSecAi.riskCode = "HIGH";
        sameSecAi.occurredAt = subSecNow;
        sameSecAi.reviewer = "李娜";
        sameSecAi.reviewTime = "10:15:30";
        sameSecAi.timeline = List.of(
                new AiTimelineNode("10:15:30", "AI 检测到疑似未佩戴安全帽", "done", "DETECTED", 1),
                new AiTimelineNode("10:15:30", "事件进入复核队列", "active", "QUEUED", 2));
        aiRepo.save(sameSecAi);

        DemoAiEvent reloadedAi = aiRepo.findById("AI-SUBSEC-001").orElseThrow();
        assertThat(reloadedAi.reviewedAt).isEqualTo(OffsetDateTime.parse("2026-12-26T10:15:30+08:00"));
        assertThat(reloadedAi.timeline).hasSize(2);
        assertThat(reloadedAi.timeline.get(0).at()).isEqualTo(OffsetDateTime.parse("2026-12-26T10:15:30+08:00"));
        assertThat(reloadedAi.timeline.get(1).at()).isEqualTo(OffsetDateTime.parse("2026-12-26T10:15:30+08:00"));

        // 2. JdbcAlertRepository：occurredAt 含 .456 毫秒，confirmTime 与 submitTime 为同秒 "10:15:30"，落库必须锚定 12-26
        JdbcAlertRepository alertRepo = new JdbcAlertRepository(named, mapper, new DemoMasterData(), subSecClock);
        DemoAlert sameSecAlert = new DemoAlert();
        sameSecAlert.id = "ALM-SUBSEC-001";
        sameSecAlert.title = "同秒亚秒锚点回归验证";
        sameSecAlert.source = "AI视觉";
        sameSecAlert.eventType = "未佩戴安全帽";
        sameSecAlert.riskCode = RiskLevels.SEVERE;
        sameSecAlert.statusCode = "PROCESSING";
        sameSecAlert.occurredAt = subSecNow;
        sameSecAlert.confirmUser = "李娜";
        sameSecAlert.confirmTime = "10:15:30";
        sameSecAlert.treatment = new TreatmentRecord(List.of("提醒佩戴"), "已完成", null, null, "10:15:30", "王建国");
        alertRepo.save(sameSecAlert);

        DemoAlert reloadedAlert = alertRepo.findById("ALM-SUBSEC-001").orElseThrow();
        assertThat(reloadedAlert.confirmedAt).isEqualTo(OffsetDateTime.parse("2026-12-26T10:15:30+08:00"));
        assertThat(reloadedAlert.treatment.submittedAt()).isEqualTo(OffsetDateTime.parse("2026-12-26T10:15:30+08:00"));

        // 3. AiEventService：ingest 与 simulate（new / low-confidence / camera-fault）均显式写入精确 subSecNow 到 timeline.at
        DemoMasterData demoMaster = new DemoMasterData();
        AiEventService jdbcBackedAiSvc = new AiEventService(
                aiRepo, mock(AlertService.class), new IdempotencyService(null, 60L), null,
                new DemoUserProperties("USR-001", "李娜", "ADMIN", "安全组", "白班", true),
                demoMaster, new com.bproject.safety.support.masterdata.DemoDeviceMasterData(demoMaster),
                subSecClock, () -> "AI-SIM-" + UUID.randomUUID().toString().substring(0, 8), new LiveEventGate(), mapper);

        DemoAiEvent ingested = jdbcBackedAiSvc.ingest(new com.bproject.safety.module.ai.dto.AiRequests.AiIngestRequest(
                "未佩戴安全帽", "CAM-01", "东门球机", "EAST_GATE", 94.0, 80.0, 1.2,
                "YOLOv8-Edge", "HIGH", null, null, null, null, List.of(), "张伟", "CAM-01", subSecNow),
                "IDEM-SUBSEC-INGEST");
        assertThat(ingested.timeline).hasSize(2);
        assertThat(ingested.timeline).allSatisfy(n -> assertThat(n.at()).isEqualTo(subSecNow));

        for (String kind : List.of("new", "low-confidence", "camera-fault")) {
            DemoAiEvent sim = jdbcBackedAiSvc.simulate(
                    new com.bproject.safety.module.ai.dto.AiRequests.SimulateRequest(kind), "IDEM-SIM-" + kind);
            assertThat(sim.timeline).hasSize(2);
            assertThat(sim.timeline).allSatisfy(n -> {
                assertThat(n.at().toLocalDate()).isEqualTo(subSecNow.toLocalDate());
                assertThat(n.at()).isEqualTo(subSecNow);
            });
        }
    }

    @Test
    @DisplayName("P1-06（阻断#2回归）：2-Pod 真实 DB 事务内无 buffer 调用 notifier，提交前零广播、提交后对端 Pod B 可查到已提交新告警")
    void p106TwoPodUnbufferedTransactionBroadcastWaitsUntilAfterCommit() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:p106_tx2pod_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        JdbcTemplate h2 = new JdbcTemplate(ds);
        h2.execute("CREATE SCHEMA safety");
        h2.execute("CREATE TABLE safety.safety_alert (id UUID PRIMARY KEY, alert_no VARCHAR(64) UNIQUE NOT NULL, project_id VARCHAR(64), region_id VARCHAR(64), subsystem_code VARCHAR(32))");

        org.springframework.jdbc.datasource.DataSourceTransactionManager txMgr =
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds);
        org.springframework.transaction.support.TransactionTemplate txTemplate =
                new org.springframework.transaction.support.TransactionTemplate(txMgr);

        CorefluxProperties mqttProps = new CorefluxProperties(
                true, "tcp://coreflux.bpoc-cloud.svc.cluster.local:1883", "", "", "",
                20, 5, 5, 1, true, "scs/live/events", "");
        IMqttClient clientA = mock(IMqttClient.class);
        when(clientA.isConnected()).thenReturn(true);

        ScopedLiveEventPolicy podBPolicy = new ScopedLiveEventPolicy(new NamedParameterJdbcTemplate(ds));
        List<ScopedLiveEventPolicy.Audience> podBResolutions = new ArrayList<>();
        AtomicReference<byte[]> wirePacket = new AtomicReference<>();

        // 模拟网络零延迟：Pod A 一旦向 Coreflux publish，Pod B 立即在独立数据库连接（READ COMMITTED）上解析 alert.new 归属
        doAnswer(inv -> {
            MqttMessage msg = inv.getArgument(1);
            wirePacket.set(msg.getPayload());
            var env = mapper.readTree(msg.getPayload());
            var liveEvt = mapper.readTree(env.path("payload").asText());
            podBResolutions.add(podBPolicy.resolve(liveEvt.path("type").asText(), liveEvt.path("data")));
            return null;
        }).when(clientA).publish(eq("scs/live/events"), any(MqttMessage.class));

        Constructor<CorefluxMqttGateway> gwCtor = CorefluxMqttGateway.class.getDeclaredConstructor(
                CorefluxProperties.class,
                Class.forName("com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway$ClientFactory"),
                String.class);
        gwCtor.setAccessible(true);
        Object factoryA = java.lang.reflect.Proxy.newProxyInstance(
                CorefluxMqttGateway.class.getClassLoader(),
                new Class<?>[]{Class.forName("com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway$ClientFactory")},
                (p, m, a) -> clientA);
        CorefluxMqttGateway gwPodA = gwCtor.newInstance(mqttProps, factoryA, "scs-pod-a-tx");
        ReflectionTestUtils.invokeMethod(gwPodA, "ensureConnected");

        WebSocketSessionRegistry regPodA = mock(WebSocketSessionRegistry.class);
        List<String> podAMessages = new ArrayList<>();
        doAnswer(inv -> { podAMessages.add(((TextMessage) inv.getArgument(0)).getPayload()); return null; })
                .when(regPodA).broadcast(any(TextMessage.class));

        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-26T02:00:00Z"), ZONE);
        LiveEventGate gateA = new LiveEventGate();
        WebSocketAlertChangeNotifier alertNotifierA =
                new WebSocketAlertChangeNotifier(regPodA, mapper, fixedClock, gateA, gwPodA);

        // 1. 事务提交场景：未包裹 gate.buffer，在 COMMIT 前调用 changed("new", alert)
        txTemplate.execute(status -> {
            h2.update("INSERT INTO safety.safety_alert VALUES (?, ?, 'PROJECT_B', 'SHEN_TIE', 'SCS')",
                    UUID.randomUUID(), "ALM-2POD-TX-01");
            DemoAlert a = new DemoAlert();
            a.id = "ALM-2POD-TX-01";
            a.title = "双副本事务提交后广播验证";
            a.riskCode = RiskLevels.URGENT;
            a.statusCode = "PENDING_CONFIRM";
            alertNotifierA.changed("new", a);

            // COMMIT 尚未发生：本机 WS 与跨副本 MQTT 均不得提前发出
            assertThat(podAMessages).isEmpty();
            assertThat(wirePacket.get()).isNull();
            assertThat(podBResolutions).isEmpty();
            return null;
        });

        // COMMIT 完成后：afterCommit 触发，Pod B 在独立连接上已能查到新提交的 ALM-2POD-TX-01 并成功授权推送
        assertThat(podAMessages).hasSize(1);
        assertThat(podBResolutions).hasSize(1);
        assertThat(podBResolutions.get(0).resolved()).isTrue();
        assertThat(podBResolutions.get(0).scopes()).containsExactly(new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS"));

        // 2. 事务回滚场景：回滚后绝不产生幽灵广播
        try {
            txTemplate.execute(status -> {
                h2.update("INSERT INTO safety.safety_alert VALUES (?, ?, 'PROJECT_B', 'SHEN_TIE', 'SCS')",
                        UUID.randomUUID(), "ALM-2POD-ROLLBACK");
                DemoAlert rb = new DemoAlert();
                rb.id = "ALM-2POD-ROLLBACK";
                rb.title = "回滚告警不得广播";
                rb.riskCode = RiskLevels.SEVERE;
                rb.statusCode = "PENDING_CONFIRM";
                alertNotifierA.changed("new", rb);
                throw new RuntimeException("simulate tx rollback");
            });
        } catch (RuntimeException ignored) {
        }
        assertThat(podAMessages).hasSize(1);
        assertThat(podBResolutions).hasSize(1);
    }

    @Test
    @DisplayName("P1-03（阻断#3回归）：未执行 v21 迁移的旧表缺失 project_id/region_id/subsystem_code 列时，JdbcRuleRepository 与 JdbcFenceRepository 安全降级不抛 SQL 500")
    void p103LegacyUnmigratedRuleAndFenceTablesWithoutScopeColumnsFallbackCleanly() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:p103_legacy_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        JdbcTemplate h2 = new JdbcTemplate(ds);
        h2.execute("CREATE SCHEMA safety");
        // 严格模拟未执行 v21/001-central-scope.sql 的旧基线表结构（无 project_id / region_id / subsystem_code 三列）
        h2.execute("""
                CREATE TABLE safety.safety_rule (
                    id BIGSERIAL PRIMARY KEY,
                    rule_code VARCHAR(64) UNIQUE NOT NULL,
                    rule_name VARCHAR(128) NOT NULL,
                    category VARCHAR(64),
                    rule_type VARCHAR(64),
                    scope_desc VARCHAR(255),
                    active_version VARCHAR(32),
                    platform_version VARCHAR(32),
                    risk_level_code VARCHAR(32),
                    status_code VARCHAR(32),
                    high_risk BOOLEAN DEFAULT FALSE,
                    owner_name_snapshot VARCHAR(64),
                    approver_name_snapshot VARCHAR(64),
                    effective_at TIMESTAMP WITH TIME ZONE,
                    description VARCHAR(512),
                    related_modules CLOB,
                    lock_version INT DEFAULT 0,
                    is_deleted BOOLEAN DEFAULT FALSE,
                    created_at TIMESTAMP WITH TIME ZONE,
                    updated_at TIMESTAMP WITH TIME ZONE
                )
                """);
        h2.execute("CREATE TABLE safety.safety_rule_area (id BIGSERIAL PRIMARY KEY, rule_id BIGINT NOT NULL, area_code VARCHAR(64))");
        h2.execute("CREATE TABLE safety.safety_rule_version (id BIGSERIAL PRIMARY KEY, rule_id BIGINT NOT NULL, version_no VARCHAR(32), status_code VARCHAR(32), params CLOB, actions CLOB, source_version VARCHAR(32), version_note VARCHAR(255), version_diffs CLOB, author_name_snapshot VARCHAR(64), created_at TIMESTAMP WITH TIME ZONE)");
        h2.execute("CREATE TABLE safety.safety_rule_edge_sync (id BIGSERIAL PRIMARY KEY, rule_id BIGINT NOT NULL, edge_node_code VARCHAR(64), expected_version VARCHAR(32), edge_version VARCHAR(32), sync_status VARCHAR(32), synced_at TIMESTAMP WITH TIME ZONE)");

        h2.execute("""
                CREATE TABLE safety.safety_fence (
                    id BIGSERIAL PRIMARY KEY,
                    fence_code VARCHAR(64) UNIQUE NOT NULL,
                    fence_name VARCHAR(128) NOT NULL,
                    fence_kind VARCHAR(64),
                    tone VARCHAR(32),
                    area_code VARCHAR(64),
                    active_version VARCHAR(32),
                    status_code VARCHAR(32),
                    effective_at TIMESTAMP WITH TIME ZONE,
                    expires_at TIMESTAMP WITH TIME ZONE,
                    approver_name_snapshot VARCHAR(64),
                    buffer_distance DOUBLE PRECISION DEFAULT 5.0,
                    lock_version INT DEFAULT 0,
                    is_deleted BOOLEAN DEFAULT FALSE,
                    created_at TIMESTAMP WITH TIME ZONE,
                    updated_at TIMESTAMP WITH TIME ZONE
                )
                """);
        h2.execute("CREATE TABLE safety.safety_fence_version (id BIGSERIAL PRIMARY KEY, fence_id BIGINT NOT NULL, version_no VARCHAR(32), risk_level_code VARCHAR(32), status_code VARCHAR(32), polygon CLOB, buffer_distance DOUBLE PRECISION DEFAULT 5.0, team_scope CLOB, created_at TIMESTAMP WITH TIME ZONE)");
        h2.execute("CREATE TABLE safety.safety_fence_edge_sync (id BIGSERIAL PRIMARY KEY, fence_id BIGINT NOT NULL, edge_node_code VARCHAR(64), expected_version VARCHAR(32), edge_version VARCHAR(32), sync_status VARCHAR(32), synced_at TIMESTAMP WITH TIME ZONE)");

        h2.update("""
                INSERT INTO safety.safety_rule (id, rule_code, rule_name, category, rule_type, active_version, risk_level_code, status_code, high_risk, is_deleted, created_at, updated_at)
                VALUES (1, 'RULE-LEGACY-01', '旧库防撞规则', '设备防撞', '距离阈值', 'v1.0', 'URGENT', 'ACTIVE', true, false, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """);
        h2.update("""
                INSERT INTO safety.safety_fence (id, fence_code, fence_name, fence_kind, tone, area_code, active_version, status_code, buffer_distance, is_deleted, created_at, updated_at)
                VALUES (1, 'FENCE-LEGACY-01', '旧库一号禁区', '危险区域', 'danger', 'LOADING_AREA_A', 'v1.0', 'EFFECTIVE', 5.0, false, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """);
        h2.update("""
                INSERT INTO safety.safety_fence_version (fence_id, version_no, risk_level_code, status_code, polygon, buffer_distance, created_at)
                VALUES (1, 'v1.0', 'SEVERE', 'EFFECTIVE', '[{"x":10,"y":10},{"x":20,"y":10},{"x":20,"y":20}]', 5.0, CURRENT_TIMESTAMP)
                """);

        Clock clock = Clock.fixed(Instant.parse("2026-12-26T02:00:00Z"), ZONE);
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(ds);
        com.bproject.safety.module.rule.repository.JdbcRuleRepository ruleRepo =
                new com.bproject.safety.module.rule.repository.JdbcRuleRepository(named, mapper, clock);
        com.bproject.safety.module.fence.repository.JdbcFenceRepository fenceRepo =
                new com.bproject.safety.module.fence.repository.JdbcFenceRepository(named, mapper, new DemoMasterData(), clock);

        // 1. 无租户上下文（启动预热 / 独立部署）：findAll / filter / findById / findDraft / count / RuleRuntimeService.refresh 全部正常返回不抛 BadSqlGrammarException
        RequestContextHolder.resetRequestAttributes();
        List<DemoRule> rules = ruleRepo.findAll();
        assertThat(rules).hasSize(1);
        assertThat(rules.get(0).id).isEqualTo("RULE-LEGACY-01");
        assertThat(rules.get(0).projectId).isNull();
        assertThat(ruleRepo.filter(new com.bproject.safety.module.rule.repository.RuleQuery("旧库", null, null, null))).hasSize(1);
        assertThat(ruleRepo.findById("RULE-LEGACY-01")).isPresent();
        assertThat(ruleRepo.count()).isEqualTo(1L);

        List<DemoFence> fences = fenceRepo.findAll();
        assertThat(fences).hasSize(1);
        assertThat(fences.get(0).id).isEqualTo("FENCE-LEGACY-01");
        assertThat(fences.get(0).projectId).isNull();
        assertThat(fenceRepo.findById("FENCE-LEGACY-01")).isPresent();
        assertThat(fenceRepo.findDraft("FENCE-LEGACY-01")).isEmpty();
        assertThat(fenceRepo.count()).isEqualTo(1L);

        RuleRuntimeService runtime = new RuleRuntimeService(ruleRepo, fenceRepo, mock(AlertService.class), clock);
        runtime.refresh();

        // 2. 受限租户上下文访问缺列旧表：安全 fail-closed 返回空列表，绝不抛 SQL 500 也不跨租户泄露
        bindScopedUser("PROJECT_C", "SITE_C1");
        assertThat(ruleRepo.findAll()).isEmpty();
        assertThat(fenceRepo.findAll()).isEmpty();
    }

    @Test
    @DisplayName("P2-A / P2-B / P2-C：DTS GLOBAL 占位符回退、按单号核验截断提示、六层联锁同批同设备归属反查去重")
    void p2aP2bP2cPlaceholderScopeFallbackTruncatedAuditDetailAndSixLayerBatchDedup() {
        // 1. P2-A：GLOBAL 管理员携带 LEGACY / UNASSIGNED 或 * 占位值时平滑回退默认项目/区域，不抛 400
        Object oldRefs = ReflectionTestUtils.getField(aiEventService, "centralReferences");
        ReflectionTestUtils.setField(aiEventService, "centralReferences", null);
        try {
            var f = ScopeSql.build(ScopeSql.Mode.GLOBAL, List.of());
            for (String[] placeholders : List.of(new String[]{"LEGACY", "UNASSIGNED"}, new String[]{"*", "*"})) {
                UserContext globalPlaceholderCtx = new UserContext(
                        2, "u-global", "u-global", "u-global", "u-global", "L1_SUPER", false, "SCS",
                        placeholders[0], placeholders[1], "SCS", ScopeSql.Mode.GLOBAL, List.of(), List.of(),
                        Set.of("ADMIN"), Set.of(), Map.of("SCS:overview", Set.of("VIEW")), Set.of(), "v1",
                        f.my_info(), f.my_project_zone_info(), f.my_info_template(), f.my_project_zone_info_template(), f.scope_params());
                var req = new MockHttpServletRequest("GET", "/api/v1/safety/dts/overlay");
                ScsCentralScope.bind(req, globalPlaceholderCtx);
                RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

                var overlay = serverDtsViewController.overlay(null, null, null, null, null, null, null, null);
                assertThat(overlay.path("project_id").asText()).isEqualTo("PROJECT_B");
                assertThat(overlay.path("region_id").asText()).isEqualTo("SHEN_TIE");
            }
        } finally {
            ReflectionTestUtils.setField(aiEventService, "centralReferences", oldRefs);
            RequestContextHolder.resetRequestAttributes();
        }

        // 2. P2-B：AuditLogService 按单号核验遇到 truncated == true 时，okDetail 明确附带截断提示
        bindScopedUser("PROJECT_B", "SHEN_TIE");
        auditLogService.appendBusinessAudit("USER", "u-st", "OPERATOR", "TASK_INTERLOCK_PERMIT",
                "WORK_ORDER", "TL-TRUNC-01", "CRANE-01", "REQ-T1", "TR-T1",
                Map.of("taskId", "TL-TRUNC-01", "summary", "截断提示核验测试"));
        ReflectionTestUtils.setField(auditLogService, "memoryTruncated", true);
        try {
            var truncReport = auditLogService.verifyIntegrity("TL-TRUNC-01");
            assertThat(truncReport.valid()).isTrue();
            assertThat(truncReport.truncated()).isTrue();
            assertThat(truncReport.detail()).contains("已截断");
        } finally {
            auditLogService.clearMemoryForTest();
            RequestContextHolder.resetRequestAttributes();
        }

        // 3. P2-C：SixLayerMonitorService 单批 6 层节点上报同一 deviceCode 时，归属反查 SQL 仅执行 1 次（非 6 次）
        Clock clock = Clock.fixed(Instant.parse("2026-12-26T02:00:00Z"), ZONE);
        NamedParameterJdbcTemplate mockAttrJdbc = mock(NamedParameterJdbcTemplate.class);
        when(mockAttrJdbc.queryForList(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyMap()))
                .thenReturn(List.of(Map.of("project_id", "PROJECT_B", "region_id", "SHEN_TIE", "subsystem_code", "SCS")));

        com.bproject.safety.module.interlock.SixLayerMonitorService sixSvc =
                new com.bproject.safety.module.interlock.SixLayerMonitorService(
                        clock, mock(AlertService.class), new InMemoryOpsEventLogRepository(),
                        new DomainLivePublisher(new WebSocketSessionRegistry(), mapper, clock, new LiveEventGate()),
                        new com.bproject.safety.module.collision.repository.InMemoryCollisionRepository(
                                new com.bproject.safety.support.masterdata.DemoDeviceMasterData(new DemoMasterData())),
                        30L);
        ReflectionTestUtils.setField(sixSvc, "attributionJdbc", mockAttrJdbc);

        MockHttpServletRequest legacyReq = new MockHttpServletRequest("POST", "/api/v1/ingest/interlock-node");
        legacyReq.setAttribute("SCS_LEGACY_MACHINE_INGRESS", Boolean.TRUE);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(legacyReq));

        List<com.bproject.safety.module.interlock.SixLayerMonitorService.NodeReport> sixReports = List.of(
                new com.bproject.safety.module.interlock.SixLayerMonitorService.NodeReport(null, "CRANE-01", "L1", "ACTIVE", false, "ok", "plc", null),
                new com.bproject.safety.module.interlock.SixLayerMonitorService.NodeReport(null, "CRANE-01", "L2", "ACTIVE", false, "ok", "plc", null),
                new com.bproject.safety.module.interlock.SixLayerMonitorService.NodeReport(null, "CRANE-01", "L3", "ACTIVE", false, "ok", "plc", null),
                new com.bproject.safety.module.interlock.SixLayerMonitorService.NodeReport(null, "CRANE-01", "L4", "ACTIVE", false, "ok", "plc", null),
                new com.bproject.safety.module.interlock.SixLayerMonitorService.NodeReport(null, "CRANE-01", "L5", "ACTIVE", false, "ok", "plc", null),
                new com.bproject.safety.module.interlock.SixLayerMonitorService.NodeReport(null, "CRANE-01", "L6", "ACTIVE", false, "ok", "plc", null));
        var applyRes = sixSvc.apply(sixReports, "plc-gw");
        assertThat(applyRes.applied()).isEqualTo(6);
        org.mockito.Mockito.verify(mockAttrJdbc, org.mockito.Mockito.times(1))
                .queryForList(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyMap());
    }

    // ==================== 测试辅助 ====================

    private static String reviewStreamUrl(VideoSegmentService svc, String url) {
        return svc.enrichReviewVideoIndex(
                Map.of("cameras", List.of(Map.of("cameraId", "CAM-X", "clipId", "CX", "status", "AVAILABLE", "streamUrl", url))),
                "CRANE-01", OffsetDateTime.parse("2026-12-25T10:00:00+08:00"))
                .path("cameras").get(0).path("streamUrl").asText(null);
    }

    private static void bindScopedUser(String projectId, String regionId) {
        ScopeTriple scope = new ScopeTriple(projectId, regionId, "SCS");
        UserContext ctx = buildUserContext("u-" + regionId.toLowerCase(Locale.ROOT), "L4_OPERATOR", false,
                ScopeSql.Mode.SCOPED, List.of(scope),
                Map.of("SCS:alarms", Set.of("VIEW", "CONFIRM"), "SCS:operations", Set.of("VIEW", "CONFIRM")));
        var req = new MockHttpServletRequest("GET", "/api/v1/safety/dts/overlay");
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    private static void bindDenyUser() {
        UserContext ctx = buildUserContext("u-deny", "L4_OPERATOR", true,
                ScopeSql.Mode.DENY, List.of(), Map.of());
        var req = new MockHttpServletRequest("GET", "/api/v1/safety/dts/overlay");
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    private static UserContext buildUserContext(String sub, String adminLevel, boolean readOnly,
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

    private String signHs256(String sub, List<String> roles, String aud) throws Exception {
        String header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        long exp = Instant.now().plusSeconds(600).getEpochSecond();
        String payloadJson = mapper.writeValueAsString(Map.of(
                "iss", "iam",
                "sub", sub,
                "aud", aud,
                "roles", roles,
                "exp", exp));
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
        return signingInput + "." + sig;
    }

    private static void createH2AlertAndAiTables(JdbcTemplate h2) {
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

    private static javax.sql.DataSource wrapH2PgCompatDataSource(javax.sql.DataSource delegate) {
        return (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(
                javax.sql.DataSource.class.getClassLoader(),
                new Class<?>[]{javax.sql.DataSource.class},
                (proxy, method, args) -> {
                    Object res = method.invoke(delegate, args);
                    if ("getConnection".equals(method.getName()) && res instanceof java.sql.Connection conn) {
                        return java.lang.reflect.Proxy.newProxyInstance(
                                java.sql.Connection.class.getClassLoader(),
                                new Class<?>[]{java.sql.Connection.class},
                                (cp, cm, ca) -> {
                                    Object cr = cm.invoke(conn, ca);
                                    if (cr instanceof java.sql.PreparedStatement ps) {
                                        return java.lang.reflect.Proxy.newProxyInstance(
                                                java.sql.PreparedStatement.class.getClassLoader(),
                                                new Class<?>[]{java.sql.PreparedStatement.class},
                                                (pp, pm, pa) -> {
                                                    if ("setObject".equals(pm.getName()) && pa != null && pa.length >= 2
                                                            && pa[1] instanceof org.postgresql.util.PGobject pg) {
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
