package com.bproject.safety.module.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.infrastructure.database.DatabaseProbe;
import com.bproject.safety.infrastructure.health.ProbeResult;
import com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway;
import com.bproject.safety.module.ai.model.CameraInfo;
import com.bproject.safety.module.ai.service.AiEventService;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.model.SensorHealth;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.ops.model.DemoEdgeNode;
import com.bproject.safety.module.ops.model.EdgeNodeStatuses;
import com.bproject.safety.module.ops.repository.EdgeNodeRepository;
import com.bproject.safety.module.ops.repository.InMemoryEdgeNodeRepository;
import com.bproject.safety.module.ops.service.EdgeOpsService;
import com.bproject.safety.module.ops.service.OpsInventory;
import com.bproject.safety.module.platform.AiModelProxyClient;
import com.bproject.safety.module.platform.SysAiRuntimeClient;
import com.bproject.safety.module.platform.SysEffectiveConfigClient;
import com.bproject.safety.module.platform.SysTaskEventReporter;
import com.bproject.safety.module.psms.PsmsActiveOrderService;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ActiveOrdersBoardSnapshot;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OutboxItemView;
import com.bproject.safety.module.psms.PsmsIntegrationProperties;
import com.bproject.safety.module.psms.PsmsRevocationOutboxService;
import com.bproject.safety.module.wms.WmsDtos.WmsClientStatusView;
import com.bproject.safety.module.wms.WmsDtos.WmsEvidenceVerdict;
import com.bproject.safety.module.wms.WmsEvidenceService;
import com.bproject.safety.support.masterdata.DemoDeviceMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 块三（原 P2-06 第 2 项）：{@link OpsInventory} 在无 Demo 种子（生产 {@code seed-enabled=false}）下的
 * 真实只读设备投影、非阻塞接口健康投影、多租户严格隔离与 ★1.3.1 只读口径回归测试。
 */
@DisplayName("OpsInventory 无种子生产实时只读投影与多租户隔离测试")
class OpsInventoryLiveProjectionTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-29T04:00:00Z"), ZONE);
    private static final DemoDeviceMasterData DEVICE_MASTER_DATA = new DemoDeviceMasterData(new DemoMasterData());

    @AfterEach
    void cleanupRequestScope() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("生产无种子模式：动态投影真实碰撞设备、摄像头台账与边缘节点，排除删除/SIM，且只读禁改与零控制误导词")
    void liveProjectionMapsRealDevicesAndEnforcesReadOnlyBoundary() throws Exception {
        OpsInventory inventory = new OpsInventory(FIXED_CLOCK, DEVICE_MASTER_DATA);

        DemoCollisionDevice crane = new DemoCollisionDevice();
        crane.id = "CRANE-01";
        crane.name = "1号龙门吊";
        crane.type = "龙门吊";
        crane.area = "龙门吊作业区";
        crane.healthCode = SensorHealth.NORMAL;
        crane.communication = "正常";
        crane.radarStatus = "在线";
        crane.lastUpdated = "2026-12-29T12:00:00+08:00";

        DemoCollisionDevice faultyRadar = new DemoCollisionDevice();
        faultyRadar.id = "RAD-99";
        faultyRadar.name = "东侧测距雷达";
        faultyRadar.type = "毫米波雷达";
        faultyRadar.area = "龙门吊作业区";
        faultyRadar.healthCode = SensorHealth.RADAR_DOWN;

        DemoCollisionDevice simDevice = new DemoCollisionDevice();
        simDevice.id = "SIM-FAKE-01";
        simDevice.name = "模拟车";
        simDevice.type = "转运车辆";

        DemoCollisionDevice deletedDev = new DemoCollisionDevice();
        deletedDev.id = "CRANE-DEL";
        deletedDev.name = "已删设备";
        deletedDev.isDeleted = true;

        CollisionRepository collisionRepo = mock(CollisionRepository.class);
        when(collisionRepo.findAll()).thenReturn(List.of(crane, faultyRadar, simDevice, deletedDev));

        DemoEdgeNode edgeNode = new DemoEdgeNode();
        edgeNode.id = "EDGE-SHENTIE-01";
        edgeNode.name = "深铁站场边缘节点 1";
        edgeNode.area = "龙门吊作业区";
        edgeNode.status = EdgeNodeStatuses.ONLINE;
        edgeNode.cloudConnected = true;
        edgeNode.latencyMs = 22;
        edgeNode.lastHeartbeat = OffsetDateTime.now(FIXED_CLOCK);

        EdgeNodeRepository edgeRepo = mock(EdgeNodeRepository.class);
        when(edgeRepo.findAll()).thenReturn(List.of(edgeNode));

        AiEventService aiEventService = mock(AiEventService.class);
        when(aiEventService.cameras()).thenReturn(List.of(
                new CameraInfo("CAM-01", "1号龙门吊球机", "龙门吊作业区", true, 0.96, "正常", "2026-12-29T12:00:00+08:00"),
                new CameraInfo("CAM-02", "2号道口枪机", "装卸区 A", false, 0.0, "离线", "2026-12-29T11:30:00+08:00")
        ));

        ReflectionTestUtils.setField(inventory, "collisionRepository", collisionRepo);
        ReflectionTestUtils.setField(inventory, "edgeNodeRepository", edgeRepo);
        ReflectionTestUtils.setField(inventory, "aiEventService", aiEventService);

        assertThat(inventory.isDemoSeeded()).isFalse();
        List<OpsInventory.OpsDevice> devices = inventory.devices();

        assertThat(devices).extracting(OpsInventory.OpsDevice::id)
                .containsExactly("CAM-01", "CAM-02", "CRANE-01", "EDGE-SHENTIE-01", "RAD-99");

        var cam1 = devices.stream().filter(d -> "CAM-01".equals(d.id())).findFirst().orElseThrow();
        assertThat(cam1.status()).isEqualTo(OpsInventory.ONLINE);
        assertThat(cam1.edgeNodeId()).isEqualTo("EDGE-SHENTIE-01");

        var cam2 = devices.stream().filter(d -> "CAM-02".equals(d.id())).findFirst().orElseThrow();
        assertThat(cam2.status()).isEqualTo(OpsInventory.OFFLINE);

        var craneView = devices.stream().filter(d -> "CRANE-01".equals(d.id())).findFirst().orElseThrow();
        assertThat(craneView.type()).isEqualTo("防碰撞监视设备");
        assertThat(craneView.category()).isEqualTo("防碰撞监视");
        assertThat(craneView.status()).isEqualTo(OpsInventory.ONLINE);

        var radarView = devices.stream().filter(d -> "RAD-99".equals(d.id())).findFirst().orElseThrow();
        assertThat(radarView.type()).isEqualTo("雷达");
        assertThat(radarView.status()).isEqualTo(OpsInventory.FAULT);

        // ★1.3.1 / ★9.3.2 合规：无任何 PLC 控制 / 急停 / 停机指令误导文案
        assertThat(devices).allSatisfy(d -> {
            String combined = d.name() + "|" + d.type() + "|" + d.category() + "|" + (d.issue() == null ? "" : d.issue());
            assertThat(combined).doesNotContain("PLC 控制", "设备控制", "急停", "停机指令", "控制寄存器");
        });

        // 生产只读投影态下禁止写改模拟设备台账
        assertThatThrownBy(() -> inventory.saveDevice(craneView))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("只读监视");
    }

    @Test
    @DisplayName("多租户严格隔离：不同租户在 device_camera 与防碰撞台账下互不泄漏，DENY 返空，内存仓储不向 SCOPED 泄漏")
    void liveProjectionEnforcesStrictMultiTenantIsolation() throws Exception {
        OpsInventory inventory = new OpsInventory(FIXED_CLOCK, DEVICE_MASTER_DATA);

        // 模拟按 SQL 中的租户过滤条件返回不同租户的 device_camera 行
        NamedParameterJdbcTemplate fakeJdbc = mock(NamedParameterJdbcTemplate.class);
        when(fakeJdbc.query(anyString(), anyMap(), ArgumentMatchers.<RowMapper<Object>>any()))
                .thenAnswer(inv -> {
                    String sql = inv.getArgument(0, String.class);
                    @SuppressWarnings("unchecked")
                    RowMapper<Object> rowMapper = (RowMapper<Object>) inv.getArgument(2);
                    if (sql.contains("1 = 0") || sql.contains("1=0")) {
                        return List.of();
                    }
                    if (sql.contains("PROJECT_A")) {
                        ResultSet rs = mockCameraRs("CAM-A-01", "项目A摄像头", "AREA-A", "NORMAL", "EDGE-A1");
                        return List.of(rowMapper.mapRow(rs, 0));
                    }
                    // PROJECT_B 下数据库确为 0 台摄像头（绝不得回退到 AiEventService 演示摄像头！）
                    return List.of();
                });

        AiEventService aiEventService = mock(AiEventService.class);
        when(aiEventService.cameras()).thenReturn(List.of(
                new CameraInfo("CAM-DEMO-LEAK", "不应泄漏的演示摄像头", "装卸区 A", true, 0.99, "正常", null)));

        // 使用 InMemoryCollisionRepository 与 InMemoryEdgeNodeRepository 灌入无归属演示数据，验证 SCOPED 租户绝不串读
        InMemoryCollisionRepository memCollision = new InMemoryCollisionRepository(DEVICE_MASTER_DATA);
        memCollision.resetDemoData();
        InMemoryEdgeNodeRepository memEdge = new InMemoryEdgeNodeRepository(FIXED_CLOCK, DEVICE_MASTER_DATA);
        memEdge.resetDemoData();

        ReflectionTestUtils.setField(inventory, "rawJdbcTemplate", fakeJdbc);
        ReflectionTestUtils.setField(inventory, "aiEventService", aiEventService);
        ReflectionTestUtils.setField(inventory, "collisionRepository", memCollision);
        ReflectionTestUtils.setField(inventory, "edgeNodeRepository", memEdge);

        // 1. 租户 A 仅见 CAM-A-01，绝不见演示碰撞设备/边缘节点或演示摄像头
        bindScope(ScopeSql.Mode.SCOPED, List.of(new ScopeTriple("PROJECT_A", "REG_A", "SCS")));
        List<OpsInventory.OpsDevice> tenantA = inventory.devices();
        assertThat(tenantA).extracting(OpsInventory.OpsDevice::id).containsExactly("CAM-A-01");

        // 2. 租户 B 数据库 0 台摄像头 -> 诚实返回空列表，绝不泄漏租户 A 或 AiEventService 演示摄像头
        bindScope(ScopeSql.Mode.SCOPED, List.of(new ScopeTriple("PROJECT_B", "REG_B", "SCS")));
        List<OpsInventory.OpsDevice> tenantB = inventory.devices();
        assertThat(tenantB).isEmpty();
        verify(aiEventService, never()).cameras();

        // 3. DENY 作用域 -> 设备与接口列表全部短路返回空
        bindScope(ScopeSql.Mode.DENY, List.of());
        assertThat(inventory.devices()).isEmpty();
        assertThat(inventory.interfaces()).isEmpty();
    }

    @Test
    @DisplayName("生产接口监控：纯内存非阻塞读取真实客户端/基础设施快照，未启用标 disabled 不伪造绿灯，overview 区分 apiHealthy/apiDisabled")
    void liveInterfacesReadNonBlockingSnapshotsAndReportDisabledHonestly() {
        OpsInventory inventory = new OpsInventory(FIXED_CLOCK, DEVICE_MASTER_DATA);

        // 1. openGauss: 已有缓存探针快照 UP（验证绝不调用阻塞 probe()）
        DatabaseProbe dbProbe = mock(DatabaseProbe.class);
        when(dbProbe.lastSnapshot()).thenReturn(
                new DatabaseProbe.ProbeSnapshot(ProbeResult.up("openGauss SELECT 1 OK"), FIXED_CLOCK.instant(), 4L));

        // 2. Coreflux MQTT: 已启用且已连接
        CorefluxMqttGateway mqtt = mock(CorefluxMqttGateway.class);
        when(mqtt.isEnabled()).thenReturn(true);
        when(mqtt.isConnected()).thenReturn(true);
        when(mqtt.statusSnapshot()).thenReturn(Map.of(
                "subscribedTopics", List.of("scs/live/events"),
                "publishedCount", 12L,
                "receivedCount", 34L));

        // 3. SYS 配置客户端: 已配置且正向缓存有效（验证绝不调用同步 resolve()）
        SysEffectiveConfigClient sysCfg = mock(SysEffectiveConfigClient.class);
        when(sysCfg.isConfigured()).thenReturn(true);
        when(sysCfg.healthSnapshot()).thenReturn(
                new SysEffectiveConfigClient.HealthSnapshot(true, 1, 1, 0, 0, 18L, FIXED_CLOCK.instant()));

        // 4. SYS 任务事件上报: 已启用且 0 失败
        SysTaskEventReporter sysLog = mock(SysTaskEventReporter.class);
        when(sysLog.isEnabled()).thenReturn(true);
        when(sysLog.sentEventCount()).thenReturn(16L);
        when(sysLog.pendingCount()).thenReturn(0);
        when(sysLog.droppedEventCount()).thenReturn(0L);
        when(sysLog.failedBatchCount()).thenReturn(0L);
        when(sysLog.succeededBatchCount()).thenReturn(4L);
        when(sysLog.lastLatencyMs()).thenReturn(21L);
        when(sysLog.lastAttemptAt()).thenReturn(FIXED_CLOCK.instant());

        // 5. PSMS: 未启用（必须诚实标 disabled，绝不伪造绿灯）
        PsmsIntegrationProperties psmsProps = new PsmsIntegrationProperties();
        psmsProps.setEnabled(false);
        PsmsActiveOrderService psmsActive = mock(PsmsActiveOrderService.class);
        PsmsRevocationOutboxService psmsOutbox = mock(PsmsRevocationOutboxService.class);

        // 6. WMS: 未启用（必须诚实标 disabled，绝不伪造绿灯）
        WmsEvidenceService wms = mock(WmsEvidenceService.class);
        when(wms.status()).thenReturn(new WmsClientStatusView(
                false, false, "disabled", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                null, "scs", "svc-scs", "wms", "wms:scs:read", 120, 2000, 65536, 3000, 5000, 1000, 60, true, 0));

        ReflectionTestUtils.setField(inventory, "databaseProbe", dbProbe);
        ReflectionTestUtils.setField(inventory, "corefluxMqttGateway", mqtt);
        ReflectionTestUtils.setField(inventory, "sysEffectiveConfigClient", sysCfg);
        ReflectionTestUtils.setField(inventory, "sysTaskEventReporter", sysLog);
        ReflectionTestUtils.setField(inventory, "psmsIntegrationProperties", psmsProps);
        ReflectionTestUtils.setField(inventory, "psmsActiveOrderService", psmsActive);
        ReflectionTestUtils.setField(inventory, "psmsRevocationOutboxService", psmsOutbox);
        ReflectionTestUtils.setField(inventory, "wmsEvidenceService", wms);

        List<OpsInventory.OpsInterface> interfaces = inventory.interfaces();
        assertThat(interfaces).extracting(OpsInventory.OpsInterface::id)
                .containsExactly("IF-DB", "IF-MQTT", "IF-SYS-CFG", "IF-SYS-LOG", "IF-PSMS", "IF-WMS", "IF-AI-PROXY");

        Map<String, OpsInventory.OpsInterface> byId = new java.util.LinkedHashMap<>();
        interfaces.forEach(i -> byId.put(i.id(), i));

        assertThat(byId.get("IF-DB").status()).isEqualTo(OpsInventory.IF_NORMAL);
        assertThat(byId.get("IF-DB").latencyMs()).isEqualTo(4);
        assertThat(byId.get("IF-MQTT").status()).isEqualTo(OpsInventory.IF_NORMAL);
        assertThat(byId.get("IF-SYS-CFG").status()).isEqualTo(OpsInventory.IF_NORMAL);
        assertThat(byId.get("IF-SYS-LOG").status()).isEqualTo(OpsInventory.IF_NORMAL);
        assertThat(byId.get("IF-PSMS").status()).isEqualTo(OpsInventory.IF_DISABLED);
        assertThat(byId.get("IF-PSMS").latencyMs()).isNull();
        assertThat(byId.get("IF-PSMS").successRate()).isNull();
        assertThat(byId.get("IF-WMS").status()).isEqualTo(OpsInventory.IF_DISABLED);
        assertThat(byId.get("IF-AI-PROXY").status()).isEqualTo(OpsInventory.IF_DISABLED);
        assertThat(byId.get("IF-AI-PROXY").latencyMs()).isNull();
        assertThat(byId.get("IF-AI-PROXY").successRate()).isNull();
        assertThat(byId.get("IF-AI-PROXY").lastCheck()).isNull();

        // 验证绝无阻塞式外呼调用
        verify(dbProbe, never()).probe();
        verify(sysCfg, never()).resolve(any(), any(), any());
        verify(psmsActive, never()).syncAndSnapshot();
        verify(wms, never()).checkSteelLocation(any());
        verify(wms, never()).checkSiloMetering(any());

        // ★1.3.1 / ★9.3.2 口径校验
        assertThat(interfaces).allSatisfy(i -> {
            String text = i.name() + "|" + i.type() + "|" + (i.message() == null ? "" : i.message());
            assertThat(text).doesNotContain("PLC 控制", "设备控制", "急停", "停机指令", "指令通道");
        });

        // 启用 PSMS 并模拟在制已连通 -> 状态立即投影为 normal（且仍只调用内存 currentSnapshot）
        psmsProps.setEnabled(true);
        when(psmsActive.currentSnapshot()).thenReturn(new ActiveOrdersBoardSnapshot(
                "CONNECTED", "已同步 2 笔", 10L, "2026-12-29T12:00:00+08:00", 0, false, List.of(), List.of()));
        when(psmsOutbox.listUnconfirmed()).thenReturn(List.of());
        var psmsAfterEnable = inventory.interfaces().stream()
                .filter(i -> "IF-PSMS".equals(i.id())).findFirst().orElseThrow();
        assertThat(psmsAfterEnable.status()).isEqualTo(OpsInventory.IF_NORMAL);
        verify(psmsActive, never()).syncAndSnapshot();

        // EdgeOpsService.overview() 统计：apiHealthy=5, apiDisabled=2(WMS + AI-PROXY), apiDegraded=0
        var nodeRepo = mock(EdgeNodeRepository.class);
        when(nodeRepo.findAll()).thenReturn(List.of());
        var queueRepo = mock(com.bproject.safety.module.ops.repository.EdgeEventQueueRepository.class);
        when(queueRepo.findAll()).thenReturn(List.of());
        var alertSvc = mock(com.bproject.safety.module.alert.service.AlertService.class);
        when(alertSvc.metrics()).thenReturn(new com.bproject.safety.module.alert.service.AlertMetrics(0, 0, 0, 0, 0, 0));
        var opsService = new EdgeOpsService(
                nodeRepo, queueRepo, mock(com.bproject.safety.module.ops.repository.OpsEventLogRepository.class),
                inventory, mock(com.bproject.safety.module.ops.service.EdgeReplayService.class),
                mock(com.bproject.safety.module.ops.realtime.OpsLiveNotifier.class),
                mock(com.bproject.safety.module.rule.repository.RuleRepository.class),
                alertSvc, List.of(), FIXED_CLOCK);
        Map<String, Object> ov = opsService.overview();
        assertThat(ov.get("apiHealthy")).isEqualTo(5L);
        assertThat(ov.get("apiDisabled")).isEqualTo(2L);
        assertThat(ov.get("apiDegraded")).isEqualTo(0L);

        // 本地 Demo 模式（reset()）保持 60 台模拟设备与 6 条模拟链路不被破坏
        inventory.reset();
        assertThat(inventory.isDemoSeeded()).isTrue();
        assertThat(inventory.devices()).hasSize(60);
        assertThat(inventory.interfaces()).hasSize(6);
    }

    @Test
    @DisplayName("接口检查时间：从未检查过或未启用的一律留空，不用当前时间冒充；检查过的返回真实时间")
    void interfaceCheckTimeIsEmptyUntilActuallyChecked() {
        OpsInventory inventory = new OpsInventory(FIXED_CLOCK, DEVICE_MASTER_DATA);

        // 什么都没装配：全部未启用
        assertThat(inventory.interfaces()).hasSize(7).allSatisfy(i -> {
            assertThat(i.status()).isEqualTo(OpsInventory.IF_DISABLED);
            assertThat(i.lastCheck()).as(i.id()).isNull();
        });

        // 已启用，但一次都没检查过
        CorefluxMqttGateway mqtt = mock(CorefluxMqttGateway.class);
        when(mqtt.isEnabled()).thenReturn(true);
        when(mqtt.isConnected()).thenReturn(true);
        when(mqtt.statusSnapshot()).thenReturn(Map.of("lastConnectedAt", "2026-12-26T04:00:00Z"));
        SysEffectiveConfigClient sysCfg = mock(SysEffectiveConfigClient.class);
        when(sysCfg.isConfigured()).thenReturn(true);
        when(sysCfg.healthSnapshot()).thenReturn(
                new SysEffectiveConfigClient.HealthSnapshot(true, 0, 0, 0, 0, null, null));
        SysTaskEventReporter sysLog = mock(SysTaskEventReporter.class);
        when(sysLog.isEnabled()).thenReturn(true);
        when(sysLog.lastLatencyMs()).thenReturn(null);
        when(sysLog.lastAttemptAt()).thenReturn(null);
        PsmsIntegrationProperties psmsProps = new PsmsIntegrationProperties();
        psmsProps.setEnabled(true);
        PsmsActiveOrderService psmsActive = mock(PsmsActiveOrderService.class);
        when(psmsActive.currentSnapshot()).thenReturn(new ActiveOrdersBoardSnapshot(
                "NOT_SYNCED", "尚未同步工艺在制工单", null, null, 0, false, List.of(), List.of()));
        WmsEvidenceService wms = mock(WmsEvidenceService.class);
        when(wms.status()).thenReturn(new WmsClientStatusView(
                true, true, null, "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                null, "scs", "svc-scs", "wms", "wms:scs:read", 120, 2000, 65536, 3000, 5000, 1000, 60, true, 0));
        SysAiRuntimeClient aiRuntime = mock(SysAiRuntimeClient.class);
        when(aiRuntime.isConfigured()).thenReturn(true);
        when(aiRuntime.status()).thenReturn(new SysAiRuntimeClient.AiRuntimeStatus(
                true, false, false, null, null, null, false, "", "",
                null, null, null, 0L, null, null, SysAiRuntimeClient.SOURCE_DISABLED,
                null, null, null, 0L, 0L, null));

        ReflectionTestUtils.setField(inventory, "dataSource", mock(javax.sql.DataSource.class));
        ReflectionTestUtils.setField(inventory, "corefluxMqttGateway", mqtt);
        ReflectionTestUtils.setField(inventory, "sysEffectiveConfigClient", sysCfg);
        ReflectionTestUtils.setField(inventory, "sysTaskEventReporter", sysLog);
        ReflectionTestUtils.setField(inventory, "psmsIntegrationProperties", psmsProps);
        ReflectionTestUtils.setField(inventory, "psmsActiveOrderService", psmsActive);
        ReflectionTestUtils.setField(inventory, "wmsEvidenceService", wms);
        ReflectionTestUtils.setField(inventory, "sysAiRuntimeClient", aiRuntime);

        assertThat(inventory.interfaces()).allSatisfy(i -> {
            assertThat(i.status()).isNotEqualTo(OpsInventory.IF_DISABLED);
            assertThat(i.successRate()).as(i.id()).isNull();
            // MQTT 的连接状态是本次请求现读的：检查时间就是现在，而不是三天前连上的时刻
            assertThat(i.lastCheck()).as(i.id())
                    .isEqualTo("IF-MQTT".equals(i.id()) ? OffsetDateTime.now(FIXED_CLOCK) : null);
        });

        // 检查过之后，返回各自记录的真实时间
        Instant checkedAt = Instant.parse("2026-12-28T01:02:03Z");
        DatabaseProbe dbProbe = mock(DatabaseProbe.class);
        when(dbProbe.lastSnapshot()).thenReturn(new DatabaseProbe.ProbeSnapshot(ProbeResult.up("OK"), checkedAt, 4L));
        ReflectionTestUtils.setField(inventory, "databaseProbe", dbProbe);
        when(sysCfg.healthSnapshot()).thenReturn(
                new SysEffectiveConfigClient.HealthSnapshot(true, 1, 1, 0, 0, 18L, checkedAt));
        when(sysLog.lastAttemptAt()).thenReturn(checkedAt);
        when(psmsActive.currentSnapshot()).thenReturn(new ActiveOrdersBoardSnapshot(
                "CONNECTED", "已同步", 10L, "2026-12-28T09:02:03+08:00", 0, false, List.of(), List.of()));
        when(aiRuntime.status()).thenReturn(new SysAiRuntimeClient.AiRuntimeStatus(
                true, true, true, "openai-compatible",
                "http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1", "Qwen3.8-27B",
                true, "sk-****8888", "8888", 0.2, 1000, 55000, 8L, "GLOBAL", "2026-12-28T09:02:03",
                SysAiRuntimeClient.SOURCE_SYS, checkedAt, checkedAt, 15L, 1L, 0L, null));
        assertThat(inventory.interfaces()).filteredOn(i -> !List.of("IF-MQTT", "IF-WMS").contains(i.id()))
                .hasSize(5)
                .allSatisfy(i -> assertThat(i.lastCheck()).as(i.id())
                        .isEqualTo(OffsetDateTime.parse("2026-12-28T09:02:03+08:00")));
    }

    @Test
    @DisplayName("接口成功率：只返回按真实次数算出的比例；只知道通/不通的接口（数据库、MQTT、PSMS）一律留空")
    void interfaceSuccessRateComesOnlyFromRealCounts() {
        OpsInventory inventory = new OpsInventory(FIXED_CLOCK, DEVICE_MASTER_DATA);
        DatabaseProbe dbProbe = mock(DatabaseProbe.class);
        when(dbProbe.lastSnapshot()).thenReturn(
                new DatabaseProbe.ProbeSnapshot(ProbeResult.up("OK"), FIXED_CLOCK.instant(), 4L));
        CorefluxMqttGateway mqtt = mock(CorefluxMqttGateway.class);
        when(mqtt.isEnabled()).thenReturn(true);
        when(mqtt.isConnected()).thenReturn(true);
        when(mqtt.statusSnapshot()).thenReturn(Map.of());
        SysEffectiveConfigClient sysCfg = mock(SysEffectiveConfigClient.class);
        when(sysCfg.isConfigured()).thenReturn(true);
        when(sysCfg.healthSnapshot()).thenReturn(
                new SysEffectiveConfigClient.HealthSnapshot(true, 4, 3, 1, 0, 18L, FIXED_CLOCK.instant()));
        SysTaskEventReporter sysLog = mock(SysTaskEventReporter.class);
        when(sysLog.isEnabled()).thenReturn(true);
        when(sysLog.succeededBatchCount()).thenReturn(2L);
        when(sysLog.failedBatchCount()).thenReturn(1L);
        PsmsIntegrationProperties psmsProps = new PsmsIntegrationProperties();
        psmsProps.setEnabled(true);
        PsmsActiveOrderService psmsActive = mock(PsmsActiveOrderService.class);
        when(psmsActive.currentSnapshot()).thenReturn(new ActiveOrdersBoardSnapshot(
                "CONNECTED", "已同步", 10L, "2026-12-29T12:00:00+08:00", 0, false, List.of(), List.of()));
        PsmsRevocationOutboxService psmsOutbox = mock(PsmsRevocationOutboxService.class);
        WmsEvidenceVerdict ok = mock(WmsEvidenceVerdict.class);
        when(ok.httpStatus()).thenReturn(200);
        WmsEvidenceVerdict failed = mock(WmsEvidenceVerdict.class);
        when(failed.httpStatus()).thenReturn(503);
        WmsEvidenceService wms = mock(WmsEvidenceService.class);
        when(wms.status()).thenReturn(new WmsClientStatusView(
                true, true, null, "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                null, "scs", "svc-scs", "wms", "wms:scs:read", 120, 2000, 65536, 3000, 5000, 1000, 60, true, 0));
        when(wms.recentVerdicts(20, null)).thenReturn(List.of(ok, failed));

        SysAiRuntimeClient aiRuntime = mock(SysAiRuntimeClient.class);
        when(aiRuntime.isConfigured()).thenReturn(true);
        when(aiRuntime.status()).thenReturn(new SysAiRuntimeClient.AiRuntimeStatus(
                true, true, true, "openai-compatible",
                "http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1", "Qwen3.8-27B",
                true, "sk-****8888", "8888", 0.2, 1000, 55000, 8L, "GLOBAL", "2026-12-29T12:00:00",
                SysAiRuntimeClient.SOURCE_SYS, FIXED_CLOCK.instant(), FIXED_CLOCK.instant(), 20L, 4L, 0L, null));
        AiModelProxyClient aiProxy = mock(AiModelProxyClient.class);
        when(aiProxy.callHealthSnapshot()).thenReturn(new AiModelProxyClient.CallHealthSnapshot(
                4L, 3L, 1L, 0, false, 260L, FIXED_CLOCK.instant(), "OK", null));

        ReflectionTestUtils.setField(inventory, "databaseProbe", dbProbe);
        ReflectionTestUtils.setField(inventory, "corefluxMqttGateway", mqtt);
        ReflectionTestUtils.setField(inventory, "sysEffectiveConfigClient", sysCfg);
        ReflectionTestUtils.setField(inventory, "sysTaskEventReporter", sysLog);
        ReflectionTestUtils.setField(inventory, "psmsIntegrationProperties", psmsProps);
        ReflectionTestUtils.setField(inventory, "psmsActiveOrderService", psmsActive);
        ReflectionTestUtils.setField(inventory, "psmsRevocationOutboxService", psmsOutbox);
        ReflectionTestUtils.setField(inventory, "wmsEvidenceService", wms);
        ReflectionTestUtils.setField(inventory, "sysAiRuntimeClient", aiRuntime);
        ReflectionTestUtils.setField(inventory, "aiModelProxyClient", aiProxy);

        assertThat(successRates(inventory)).containsExactly(
                "IF-DB=null", "IF-MQTT=null", "IF-SYS-CFG=75.0", "IF-SYS-LOG=66.67",
                "IF-PSMS=null", "IF-WMS=50.0", "IF-AI-PROXY=75.0");

        // PSMS 有回执待确认：降级，但不编 85%
        when(psmsOutbox.listUnconfirmed()).thenReturn(List.of(mock(OutboxItemView.class)));
        var psms = inventory.interfaces().get(4);
        assertThat(psms.status()).isEqualTo(OpsInventory.IF_DEGRADED);
        assertThat(psms.successRate()).isNull();

        // 全部不通：没有次数的仍留空，有次数的如实为 0
        when(dbProbe.lastSnapshot()).thenReturn(
                new DatabaseProbe.ProbeSnapshot(ProbeResult.down("refused"), FIXED_CLOCK.instant(), 4L));
        when(mqtt.isConnected()).thenReturn(false);
        when(sysCfg.healthSnapshot()).thenReturn(
                new SysEffectiveConfigClient.HealthSnapshot(true, 2, 0, 0, 2, 18L, FIXED_CLOCK.instant()));
        when(sysLog.succeededBatchCount()).thenReturn(0L);
        when(psmsActive.currentSnapshot()).thenReturn(new ActiveOrdersBoardSnapshot(
                "DISCONNECTED", "连接失败", 10L, null, 0, false, List.of(), List.of()));
        when(wms.recentVerdicts(20, null)).thenReturn(List.of(failed));
        when(aiProxy.callHealthSnapshot()).thenReturn(new AiModelProxyClient.CallHealthSnapshot(
                3L, 0L, 3L, 3, true, 510L, FIXED_CLOCK.instant(), "ERROR", "PROXY_UPSTREAM_ERROR"));
        assertThat(inventory.interfaces()).allSatisfy(i ->
                assertThat(i.status()).as(i.id()).isEqualTo(OpsInventory.IF_FAULT));
        assertThat(successRates(inventory)).containsExactly(
                "IF-DB=null", "IF-MQTT=null", "IF-SYS-CFG=0.0", "IF-SYS-LOG=0.0",
                "IF-PSMS=null", "IF-WMS=0.0", "IF-AI-PROXY=0.0");
    }

    @Test
    @DisplayName("IF-AI-PROXY 运维实测态专项投影：disabled / normal / degraded / fault 完整覆盖且非阻塞 O(1)")
    void aiProxyInterfaceProjectionCoversDisabledNormalDegradedAndFault() {
        OpsInventory inventory = new OpsInventory(FIXED_CLOCK, DEVICE_MASTER_DATA);
        SysAiRuntimeClient aiRuntime = mock(SysAiRuntimeClient.class);
        AiModelProxyClient aiProxy = mock(AiModelProxyClient.class);
        ReflectionTestUtils.setField(inventory, "sysAiRuntimeClient", aiRuntime);
        ReflectionTestUtils.setField(inventory, "aiModelProxyClient", aiProxy);

        // 1. 未配置 -> disabled（不虚报 normal，lastCheck/latency/rate 全留空）
        when(aiRuntime.isConfigured()).thenReturn(false);
        var disabled = findInterface(inventory, "IF-AI-PROXY");
        assertThat(disabled.status()).isEqualTo(OpsInventory.IF_DISABLED);
        assertThat(disabled.latencyMs()).isNull();
        assertThat(disabled.successRate()).isNull();
        assertThat(disabled.lastCheck()).isNull();

        // 2. 已配置且热同步就绪（v8 Qwen3.8-27B），尚未发生代理调用 -> normal，使用真实同步延迟与成功率
        when(aiRuntime.isConfigured()).thenReturn(true);
        when(aiRuntime.status()).thenReturn(new SysAiRuntimeClient.AiRuntimeStatus(
                true, true, true, "openai-compatible",
                "http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1", "Qwen3.8-27B",
                true, "sk-****8888", "8888", 0.2, 1000, 55000, 8L, "GLOBAL", "2026-12-29T12:00:00",
                SysAiRuntimeClient.SOURCE_SYS, FIXED_CLOCK.instant(), FIXED_CLOCK.instant(), 14L, 2L, 0L, null));
        when(aiProxy.callHealthSnapshot()).thenReturn(new AiModelProxyClient.CallHealthSnapshot(
                0L, 0L, 0L, 0, false, null, null, null, null));
        var normal = findInterface(inventory, "IF-AI-PROXY");
        assertThat(normal.status()).isEqualTo(OpsInventory.IF_NORMAL);
        assertThat(normal.latencyMs()).isEqualTo(14);
        assertThat(normal.successRate()).isEqualTo(100.0);
        assertThat(normal.message()).contains("Qwen3.8-27B", "v8", "只读辅助");

        // 3. SYS 热同步降级保底（CACHE） -> degraded
        when(aiRuntime.status()).thenReturn(new SysAiRuntimeClient.AiRuntimeStatus(
                true, true, true, "openai-compatible",
                "http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1", "Qwen3.8-27B",
                true, "sk-****8888", "8888", 0.2, 1000, 55000, 8L, "GLOBAL", "2026-12-29T12:00:00",
                SysAiRuntimeClient.SOURCE_CACHE, FIXED_CLOCK.instant(), FIXED_CLOCK.instant(), 3000L, 2L, 1L, "SYS HTTP 503"));
        var degraded = findInterface(inventory, "IF-AI-PROXY");
        assertThat(degraded.status()).isEqualTo(OpsInventory.IF_DEGRADED);
        assertThat(degraded.successRate()).isEqualTo(66.67);
        assertThat(degraded.message()).contains("缓存");

        // 4. 代理调用熔断打开 -> fault
        when(aiProxy.callHealthSnapshot()).thenReturn(new AiModelProxyClient.CallHealthSnapshot(
                4L, 1L, 3L, 3, true, 420L, FIXED_CLOCK.instant(), "ERROR", "大模型代理服务暂不可用（HTTP 503）"));
        var fault = findInterface(inventory, "IF-AI-PROXY");
        assertThat(fault.status()).isEqualTo(OpsInventory.IF_FAULT);
        assertThat(fault.latencyMs()).isEqualTo(420);
        assertThat(fault.successRate()).isEqualTo(25.0);

        // 严禁在监控读取中触发阻塞外呼
        verify(aiRuntime, never()).refreshNow();
        verify(aiProxy, never()).complete(any());
    }

    private static OpsInventory.OpsInterface findInterface(OpsInventory inventory, String id) {
        return inventory.interfaces().stream()
                .filter(i -> id.equals(i.id()))
                .findFirst()
                .orElseThrow();
    }

    private static List<String> successRates(OpsInventory inventory) {
        return inventory.interfaces().stream().map(i -> i.id() + "=" + i.successRate()).toList();
    }

    private static ResultSet mockCameraRs(String code, String name, String areaCode,
                                          String healthCode, String edgeCode) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("camera_code")).thenReturn(code);
        when(rs.getString("camera_name")).thenReturn(name);
        when(rs.getString("area_code")).thenReturn(areaCode);
        when(rs.getString("health_code")).thenReturn(healthCode);
        when(rs.getString("assigned_edge_code")).thenReturn(edgeCode);
        when(rs.getTimestamp("last_heartbeat_at")).thenReturn(Timestamp.from(FIXED_CLOCK.instant()));
        when(rs.getTimestamp("updated_at")).thenReturn(Timestamp.from(FIXED_CLOCK.instant()));
        return rs;
    }

    private static void bindScope(ScopeSql.Mode mode, List<ScopeTriple> tuples) {
        var f = ScopeSql.build(mode, tuples);
        String p = tuples.isEmpty() ? null : tuples.get(0).projectId();
        String r = tuples.isEmpty() ? null : tuples.get(0).regionId();
        var ctx = new UserContext(
                2, "u-ops", "u-ops", "u-ops", "u-ops",
                "L3_SUBSYSTEM", false, "SCS", p, r, "SCS",
                mode, tuples, tuples,
                Set.of("ADMIN"), Set.of(), Map.of("SCS:operations", Set.of("VIEW")), Set.of(), "v1",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(), f.my_project_zone_info_template(), f.scope_params());
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/ops/devices");
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }
}
