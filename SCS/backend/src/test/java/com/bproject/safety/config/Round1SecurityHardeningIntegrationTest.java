package com.bproject.safety.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.idempotency.IdempotencyService;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.ScopedLiveEventPolicy;
import com.bproject.safety.infrastructure.health.ReadinessAggregator;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.alert.repository.JdbcAlertRepository;
import com.bproject.safety.module.alert.service.AlertChangeNotifier;
import com.bproject.safety.module.alert.service.AlertNumberGenerator;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.interlock.SixLayerMonitorService;
import com.bproject.safety.module.ops.repository.InMemoryEdgeEventQueueRepository;
import com.bproject.safety.module.ops.repository.JdbcOpsEventLogRepository;
import com.bproject.safety.module.ops.repository.OpsEventLogRepository;
import com.bproject.safety.module.ops.service.AuditLogService;
import com.bproject.safety.module.ops.service.EdgeIngestReconcileService;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

/**
 * 清雷第 1 棒开启安全（app.security.enabled=true）全链路集成测试：
 * 覆盖 P0-02（补传双机器通道）、P0-03（联锁多层批报与派生告警 + 失败不脏写）、
 * P0-06（审计导出权限矩阵）、P0-08（AuditLogService 与 SixLayerMonitorService 多租户严格隔离）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.security.enabled=true",
        "app.security.browser-sso-only=false",
        "app.security.api-key=round1-test-shared-machine-key-0123456789",
        "app.security.jwt-secret=scs-round1-hs256-secret-0123456789abcdefgh",
        "app.security.jwt-issuer=iam",
        "app.demo.seed-enabled=true",
        "app.demo.simulator-enabled=false"
})
@DisplayName("清雷第 1 棒：开启安全（security.enabled=true）双机器通道、权限矩阵与多租户隔离")
class Round1SecurityHardeningIntegrationTest {

    private static final String SHARED_API_KEY = "round1-test-shared-machine-key-0123456789";
    private static final String NAMED_EDGE_KEY = "named-edge-reconcile-secret-key-0123456789";
    private static final String NAMED_PLC_KEY = "named-plc-interlock-secret-key-01234567890";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private ScsMachineBodyAdvice machineBodyAdvice;
    @Autowired private EdgeIngestReconcileService reconcileService;
    @Autowired private SixLayerMonitorService interlockService;
    @Autowired private AlertRepository alertRepository;
    @Autowired private AuditLogService auditLogService;
    @Autowired private ScsLocalPolicy localPolicy;

    @SpyBean private ScsMachineRegistry machineRegistry;
    @MockBean private ReadinessAggregator readinessAggregator;

    private Object originalAdviceJdbc;
    private DriverManagerDataSource h2DataSource;
    private NamedParameterJdbcTemplate h2NamedJdbc;

    @BeforeEach
    void setUp() {
        ScsDatabaseSchemas.resetDefaults();
        ScsDatabaseSchemas.configure("safety", "safety");
        reconcileService.resetForTest();
        auditLogService.clearMemoryForTest();
        if (alertRepository instanceof InMemoryAlertRepository mem) {
            mem.clearDemoData();
        }
        clearInterlockCache(interlockService);

        h2DataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:r1_sec_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate h2 = new JdbcTemplate(h2DataSource);
        h2.execute("CREATE SCHEMA safety");
        h2.execute("""
                CREATE TABLE safety.edge_node (
                    node_code VARCHAR(64) PRIMARY KEY,
                    project_id VARCHAR(64),
                    region_id VARCHAR(64),
                    subsystem_code VARCHAR(32)
                )
                """);
        h2.execute("""
                CREATE TABLE safety.collision_device (
                    device_code VARCHAR(64) PRIMARY KEY,
                    project_id VARCHAR(64),
                    region_id VARCHAR(64),
                    subsystem_code VARCHAR(32)
                )
                """);
        h2.execute("""
                CREATE TABLE safety.ops_event_log (
                    id BIGSERIAL PRIMARY KEY,
                    edge_node_code VARCHAR(64),
                    log_level VARCHAR(16),
                    event_type VARCHAR(64),
                    message VARCHAR(8192),
                    trace_id VARCHAR(64),
                    occurred_at TIMESTAMP WITH TIME ZONE,
                    project_id VARCHAR(64),
                    region_id VARCHAR(64),
                    subsystem_code VARCHAR(32)
                )
                """);
        h2.update("INSERT INTO safety.edge_node VALUES (?, ?, ?, ?)", "EDGE-03", "PROJECT_B", "SHEN_TIE", "SCS");
        h2.update("INSERT INTO safety.edge_node VALUES (?, ?, ?, ?)", "EDGE-C1", "PROJECT_C", "SITE_C1", "SCS");
        h2.update("INSERT INTO safety.collision_device VALUES (?, ?, ?, ?)", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SCS");
        h2.update("INSERT INTO safety.collision_device VALUES (?, ?, ?, ?)", "CRANE-C1", "PROJECT_C", "SITE_C1", "SCS");

        h2NamedJdbc = new NamedParameterJdbcTemplate(h2DataSource);
        originalAdviceJdbc = ReflectionTestUtils.getField(machineBodyAdvice, "jdbc");
        ReflectionTestUtils.setField(machineBodyAdvice, "jdbc", h2NamedJdbc);
    }

    @AfterEach
    void tearDown() {
        ReflectionTestUtils.setField(machineBodyAdvice, "jdbc", originalAdviceJdbc);
        RequestContextHolder.resetRequestAttributes();
        ScsDatabaseSchemas.resetDefaults();
    }

    // ---------- P0-02：补传双机器通道（开启安全） ----------

    @Test
    @DisplayName("P0-02 开启安全：POST /edge/reconcile/batches 共享 X-API-Key 放行，GET/simulate/未授权严格拒绝")
    void reconcileSharedApiKeyAndUnauthorizedGuards() throws Exception {
        String now = OffsetDateTime.now(ZoneId.of("Asia/Shanghai")).minusSeconds(30).toString();
        String payload = """
                {
                  "source": "edge-gw",
                  "batchId": "SEC-SHARED-1",
                  "nodeId": "EDGE-03",
                  "expectedCount": 1,
                  "items": [{"eventId":"SEC-E1","deviceCode":"CRANE-01","type":"person-intrusion","occurredAt":"%s","sequence":1}]
                }
                """.formatted(now);

        // 未携带凭据 -> 401
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isUnauthorized());

        // 错误 X-API-Key -> 401
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .header("X-API-Key", "wrong-machine-key")
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isUnauthorized());

        // 正确共享 X-API-Key -> POST /batches 200 OK
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .header("X-API-Key", SHARED_API_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batchId").value("SEC-SHARED-1"))
                .andExpect(jsonPath("$.acceptedCount").value(1))
                .andExpect(jsonPath("$.simulated").value(false));

        // 共享 X-API-Key 不得访问 GET 列表与 POST /simulate -> 403
        mvc.perform(get("/api/v1/edge/reconcile/batches")
                        .header("X-API-Key", SHARED_API_KEY))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/edge/reconcile/simulate")
                        .header("X-API-Key", SHARED_API_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"scene\":\"normal\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("P0-02 开启安全：命名机器源（EDGE_NODE 与 COLLISION 绑定）合法访问 /edge/reconcile/batches，越权/伪造元组 403")
    void reconcileNamedMachineSourceEndToEnd() throws Exception {
        // 1) 验证 ScsMachineRegistry.parse 真正允许 objects.EDGE_NODE
        var rawEntry = mapper.readTree("""
                {
                  "id": "edge-gw-b",
                  "projectId": "PROJECT_B",
                  "regionId": "SHEN_TIE",
                  "subsystemCode": "SCS",
                  "routes": ["/api/v1/edge/reconcile/batches"],
                  "objects": {"EDGE_NODE": ["EDGE-03"]},
                  "expiresAt": "2099-01-01T00:00:00Z"
                }
                """);
        ScsMachineRegistry.Binding parsed = ReflectionTestUtils.invokeMethod(
                new ScsMachineRegistry(mapper, ""), "parse", rawEntry, "rev-edge-1");
        assertThat(parsed).isNotNull();
        assertThat(parsed.objects()).containsKey(ScsCentralScope.Root.EDGE_NODE);
        assertThat(parsed.objects().get(ScsCentralScope.Root.EDGE_NODE)).containsExactly("EDGE-03");

        // 2) 通过真实 SecurityInterceptor + ScsMachineBodyAdvice(H2) + Controller 跑通命名机器源
        ScopeTriple scopeB = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
        ScsMachineRegistry.Binding edgeBinding = mockBinding(
                "edge-gw-b", scopeB, Set.of("/api/v1/edge/reconcile/batches"),
                Map.of(ScsCentralScope.Root.EDGE_NODE, Set.of("EDGE-03")));
        doReturn(edgeBinding).when(machineRegistry)
                .authenticate("edge-gw-b", NAMED_EDGE_KEY, "POST", "/api/v1/edge/reconcile/batches");

        String ts = OffsetDateTime.now(ZoneId.of("Asia/Shanghai")).minusSeconds(20).toString();
        String okBody = """
                {
                  "source": "edge-gw-b",
                  "batchId": "SEC-NAMED-EDGE-1",
                  "nodeId": "EDGE-03",
                  "expectedCount": 1,
                  "items": [{"eventId":"NE-1","deviceCode":"CRANE-01","type":"collision-risk","occurredAt":"%s","sequence":1}]
                }
                """.formatted(ts);
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .header("X-SCS-Source-ID", "edge-gw-b")
                        .header("X-API-Key", NAMED_EDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(okBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batchId").value("SEC-NAMED-EDGE-1"))
                .andExpect(jsonPath("$.acceptedCount").value(1));

        // 未授权 nodeId (EDGE-C1 属于 PROJECT_C) -> 403
        String foreignNodeBody = okBody.replace("EDGE-03", "EDGE-C1").replace("SEC-NAMED-EDGE-1", "SEC-NAMED-EDGE-BAD");
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .header("X-SCS-Source-ID", "edge-gw-b")
                        .header("X-API-Key", NAMED_EDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(foreignNodeBody))
                .andExpect(status().isForbidden());

        // 伪造租户字段 project_id -> 403
        String forgedBody = """
                {
                  "source": "edge-gw-b",
                  "batchId": "SEC-FORGED",
                  "nodeId": "EDGE-03",
                  "project_id": "PROJECT_C",
                  "items": [{"eventId":"NE-2","deviceCode":"CRANE-01","type":"collision-risk","occurredAt":"%s","sequence":1}]
                }
                """.formatted(ts);
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .header("X-SCS-Source-ID", "edge-gw-b")
                        .header("X-API-Key", NAMED_EDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(forgedBody))
                .andExpect(status().isForbidden());

        // 按 COLLISION 绑定的命名机器源（无 EDGE_NODE 绑定）同样可按逐条 deviceCode 通过校验
        ScsMachineRegistry.Binding devBinding = mockBinding(
                "dev-gw-b", scopeB, Set.of("/api/v1/edge/reconcile/batches"),
                Map.of(ScsCentralScope.Root.COLLISION, Set.of("CRANE-01")));
        doReturn(devBinding).when(machineRegistry)
                .authenticate("dev-gw-b", NAMED_EDGE_KEY, "POST", "/api/v1/edge/reconcile/batches");
        String devOk = """
                {
                  "source": "dev-gw-b",
                  "batchId": "SEC-NAMED-DEV-1",
                  "items": [{"eventId":"ND-1","deviceCode":"CRANE-01","type":"collision-risk","occurredAt":"%s","sequence":1}]
                }
                """.formatted(ts);
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .header("X-SCS-Source-ID", "dev-gw-b")
                        .header("X-API-Key", NAMED_EDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(devOk))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.acceptedCount").value(1));
    }

    // ---------- P0-03：联锁节点同设备多层批量上报 + 派生告警 + 异常不脏写 ----------

    @Test
    @DisplayName("P0-03 开启安全：命名源同设备多层级批量上报通过，SHIELDED 自动借派生授权建 URGENT 告警；同层重复 403")
    void interlockMultiLayerBatchAndDerivedAlertUnderSecurity() throws Exception {
        ScopeTriple scopeB = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
        ScsMachineRegistry.Binding plcBinding = mockBinding(
                "plc-gw-b", scopeB, Set.of("/api/v1/ingest/interlock-node"),
                Map.of(ScsCentralScope.Root.COLLISION, Set.of("CRANE-01")));
        doReturn(plcBinding).when(machineRegistry)
                .authenticate("plc-gw-b", NAMED_PLC_KEY, "POST", "/api/v1/ingest/interlock-node");

        // 同设备 CRANE-01 一批上报 L1 (ACTIVE) + L5 (SHIELDED)
        String multiLayerBody = """
                {
                  "source": "plc-gw-b",
                  "nodes": [
                    {"deviceCode": "CRANE-01", "layer": "L1_PRECONDITION", "state": "ACTIVE", "detail": "锁销到位"},
                    {"deviceCode": "CRANE-01", "layer": "L5_WIND", "state": "SHIELDED", "detail": "现场短接屏蔽"}
                  ]
                }
                """;
        mvc.perform(post("/api/v1/ingest/interlock-node")
                        .header("X-SCS-Source-ID", "plc-gw-b")
                        .header("X-API-Key", NAMED_PLC_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(multiLayerBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(2))
                .andExpect(jsonPath("$.ignored.length()").value(0));

        // 异常节点已借派生授权建出 URGENT 告警，且请求结束后派生授权已清理
        var openAlert = alertRepository.findOpenByDedupKey("COLLISION:CRANE-01:INTERLOCK:L5_WIND");
        assertThat(openAlert).isPresent();
        assertThat(openAlert.get().riskCode).isEqualTo("URGENT");
        assertThat(ScsCentralScope.derivedMachineAuth()).isNull();

        // 同设备同层级重复提交（L1 与 L1_PRECONDITION 归一化冲突）-> 403
        String dupLayerBody = """
                {
                  "source": "plc-gw-b",
                  "nodes": [
                    {"deviceCode": "CRANE-01", "layer": "L1", "state": "ACTIVE"},
                    {"deviceCode": "CRANE-01", "layer": "L1_PRECONDITION", "state": "FAULT"}
                  ]
                }
                """;
        mvc.perform(post("/api/v1/ingest/interlock-node")
                        .header("X-SCS-Source-ID", "plc-gw-b")
                        .header("X-API-Key", NAMED_PLC_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(dupLayerBody))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("P0-03 告警建单失败时绝不提前脏写 entries 状态，且派生授权在 finally 正确清理")
    void interlockApplyDoesNotDirtyEntriesWhenAlertCreationFails() {
        AlertService failingAlert = mock(AlertService.class);
        when(failingAlert.findOpenByDedupKeyForMachine(any(), any())).thenReturn(null);
        when(failingAlert.createRiskAlert(any())).thenAnswer(inv -> {
            // 验证调用建告警期间已绑定针对 CRANE-01 的 ALERT 派生授权
            var derived = ScsCentralScope.derivedMachineAuth();
            assertThat(derived).isNotNull();
            assertThat(derived.ownerRoot()).isEqualTo(ScsCentralScope.Root.COLLISION);
            assertThat(derived.ownerKey()).isEqualTo("CRANE-01");
            assertThat(derived.writeRoots()).contains(ScsCentralScope.Root.ALERT);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "simulated alert failure");
        });

        SixLayerMonitorService isolated = new SixLayerMonitorService(
                Clock.systemUTC(), failingAlert, mock(OpsEventLogRepository.class),
                mock(DomainLivePublisher.class), mock(CollisionRepository.class), 30L);

        ScopeTriple scopeB = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
        ScsMachineRegistry.Binding binding = mockBinding(
                "plc-gw-b", scopeB, Set.of("/api/v1/ingest/interlock-node"),
                Map.of(ScsCentralScope.Root.COLLISION, Set.of("CRANE-01")));
        var req = new MockHttpServletRequest("POST", "/api/v1/ingest/interlock-node");
        ScsMachineRegistry.bind(req, binding);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        assertThatThrownBy(() -> isolated.apply(List.of(
                new SixLayerMonitorService.NodeReport(null, "CRANE-01", "L5_WIND", "SHIELDED", true, "屏蔽", "plc-gw-b", null)
        ), "plc-gw-b")).isInstanceOf(ResponseStatusException.class);

        // entries 不得被脏写，且 derivedMachineAuth 已清理
        java.util.Map<?, ?> entries = (java.util.Map<?, ?>) ReflectionTestUtils.getField(isolated, "entries");
        assertThat(entries).isEmpty();
        assertThat(ScsCentralScope.derivedMachineAuth()).isNull();
    }

    // ---------- P0-06：审计导出全栈权限矩阵 ----------

    @Test
    @DisplayName("P0-06/P1-09 GET /api/v1/ops/audit-logs/export 权限矩阵：收紧为仅 EXPORT 动作（移除 VIEW 放宽），只读审计员与 ADMIN 亦须具备 SCS:operations EXPORT")
    void auditExportPermissionMatrix() {
        UserContext opsViewCtx = userContext("u-op", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS")),
                Map.of("SCS:operations", Set.of("VIEW")));
        UserContext opsExportCtx = userContext("u-op-exp", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS")),
                Map.of("SCS:operations", Set.of("VIEW", "EXPORT")));
        UserContext readonlyOpsViewOnlyCtx = userContext("u-ro-view", "L4_OPERATOR", true, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS")),
                Map.of("SCS:operations", Set.of("VIEW")));
        UserContext readonlyOpsExportCtx = userContext("u-ro", "L4_OPERATOR", true, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS")),
                Map.of("SCS:operations", Set.of("VIEW", "EXPORT")));
        UserContext noOpsMenuCtx = userContext("u-admin-no-ops", "L3_SUBSYSTEM_ADMIN", false, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS")),
                Map.of("SCS:overview", Set.of("VIEW")));

        var viewOnlyOp = new ScsLocalPolicy.Actor("u-op", "op", Set.of("OPERATOR"),
                Set.of("safety:module:ops:view"), false, false, opsViewCtx);
        var exportOp = new ScsLocalPolicy.Actor("u-op-exp", "op-exp", Set.of("OPERATOR"),
                Set.of("safety:module:ops:view", "safety:module:ops:export"), false, false, opsExportCtx);
        var exportOpViewMenu = new ScsLocalPolicy.Actor("u-op", "op", Set.of("OPERATOR"),
                Set.of("safety:module:ops:view", "safety:module:ops:export"), false, false, opsViewCtx);
        var readonlyAuditorViewOnly = new ScsLocalPolicy.Actor("u-ro-view", "auditor", Set.of(SecurityInterceptor.ROLE_PLATFORM_AUDITOR_READONLY),
                Set.of("safety:module:ops:view", "safety:module:ops:export"), true, false, readonlyOpsViewOnlyCtx);
        var readonlyAuditor = new ScsLocalPolicy.Actor("u-ro", "auditor", Set.of(SecurityInterceptor.ROLE_PLATFORM_AUDITOR_READONLY),
                Set.of("safety:module:ops:view", "safety:module:ops:export"), true, false, readonlyOpsExportCtx);
        var adminWithOpsViewOnly = new ScsLocalPolicy.Actor("u-admin", "admin", Set.of("ADMIN"),
                Set.of("safety:module:ops:view"), false, true, opsViewCtx);
        var adminWithOpsExport = new ScsLocalPolicy.Actor("u-admin-exp", "admin-exp", Set.of("ADMIN"),
                Set.of("safety:module:ops:view"), false, true, opsExportCtx);
        var adminNoOps = new ScsLocalPolicy.Actor("u-admin-no-ops", "admin2", Set.of("ADMIN"),
                Set.of("safety:module:ops:view"), false, true, noOpsMenuCtx);

        String path = "/api/v1/ops/audit-logs/export";
        assertThat(localPolicy.permits(viewOnlyOp, "GET", path)).isFalse();
        assertThat(localPolicy.permits(exportOp, "GET", path)).isTrue();
        assertThat(localPolicy.permits(exportOpViewMenu, "GET", path)).isFalse();
        assertThat(localPolicy.permits(readonlyAuditorViewOnly, "GET", path)).isFalse();
        assertThat(localPolicy.permits(readonlyAuditor, "GET", path)).isTrue();
        assertThat(localPolicy.permits(adminWithOpsViewOnly, "GET", path)).isFalse();
        assertThat(localPolicy.permits(adminWithOpsExport, "GET", path)).isTrue();
        assertThat(localPolicy.permits(adminNoOps, "GET", path)).isFalse();
    }

    // ---------- P0-08：多租户隔离（AuditLogService & SixLayerMonitorService） ----------

    @Test
    @DisplayName("P0-08 AuditLogService 清理 PROJECT_B/SHEN_TIE 兜底：多范围/L1 不错盖标签，Project C 绝不越权看到 Project B 或 LEGACY")
    void auditLogMultiTenantIsolationWithRealH2OpsLog() {
        JdbcTemplate h2 = new JdbcTemplate(h2DataSource);
        var nowTs = java.sql.Timestamp.from(java.time.Instant.now());
        h2.update("""
                INSERT INTO safety.ops_event_log (edge_node_code, log_level, event_type, message, trace_id, occurred_at, project_id, region_id, subsystem_code)
                VALUES (?, 'info', 'EDGE_HEARTBEAT', ?, 'tr-b', ?, 'PROJECT_B', 'SHEN_TIE', 'SCS')
                """, "EDGE-03", "Project B 运维心跳", nowTs);
        h2.update("""
                INSERT INTO safety.ops_event_log (edge_node_code, log_level, event_type, message, trace_id, occurred_at, project_id, region_id, subsystem_code)
                VALUES (?, 'info', 'EDGE_HEARTBEAT', ?, 'tr-c', ?, 'PROJECT_C', 'SITE_C1', 'SCS')
                """, "EDGE-C1", "Project C 运维心跳", nowTs);
        h2.update("""
                INSERT INTO safety.ops_event_log (edge_node_code, log_level, event_type, message, trace_id, occurred_at, project_id, region_id, subsystem_code)
                VALUES (?, 'warning', 'EDGE_HEARTBEAT', ?, 'tr-leg', ?, 'LEGACY', 'UNASSIGNED', 'SCS')
                """, "EDGE-OLD", "历史未归属运维心跳", nowTs);

        // 1) 真实 H2 ops_event_log 走 ScsScopedJdbcTemplate：Project C 只能看到 Project C，看不到 Project B / LEGACY
        AuditLogService serverAudit = new AuditLogService(mapper, h2NamedJdbc, h2DataSource, "server");
        bindUser(userContext("u-c1", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_C", "SITE_C1", "SCS")),
                Map.of("SCS:operations", Set.of("VIEW"))));
        var opsForC1 = serverAudit.query(null, null, null, "OPS", null, null, 1, 20);
        assertThat(opsForC1.list()).hasSize(1);
        assertThat(opsForC1.list().get(0).deviceCode()).isEqualTo("EDGE-C1");
        assertThat(opsForC1.list()).noneMatch(r -> r.summary().contains("Project B") || r.summary().contains("历史未归属"));

        // 2) 多区域 Project C 账号（SITE_C1 + SITE_C2）写入业务审计：绝不得错盖 PROJECT_B/SHEN_TIE
        AuditLogService memAudit = new AuditLogService(mapper, null, null, "test");
        bindUser(userContext("u-c-multi", "L2_PROJECT_ADMIN", false, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_C", "SITE_C1", "SCS"),
                        new ScopeTriple("PROJECT_C", "SITE_C2", "SCS")),
                Map.of("SCS:operations", Set.of("VIEW"))));
        memAudit.appendBusinessAudit("USER", "u-c-multi", "OPERATOR", "CONFIG_UPDATE", "OPS", "CFG-C", null, "r1", null,
                Map.of("summary", "多区配置更新"));

        // L1_SUPER 写入业务审计：绝不得错盖 PROJECT_B/SHEN_TIE
        bindUser(userContext("u-l1", "L1_SUPER", false, ScopeSql.Mode.GLOBAL, List.of(),
                Map.of("SCS:operations", Set.of("VIEW"))));
        memAudit.appendBusinessAudit("USER", "u-l1", "ADMIN", "GLOBAL_OP", "OPS", "CFG-GLOBAL", null, "r2", null,
                Map.of("summary", "全局平台运维"));

        // 切回 Project B/SHEN_TIE 租户查询：绝对看不到 Project C 多区记录和 L1 全局记录
        bindUser(userContext("u-b", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS")),
                Map.of("SCS:operations", Set.of("VIEW"))));
        var bizForB = memAudit.query(null, null, null, "BUSINESS", null, null, 1, 20);
        assertThat(bizForB.list()).isEmpty();

        // Project C 多区账号可看到自己项目级记录，仍看不到 L1 全局记录
        bindUser(userContext("u-c-multi", "L2_PROJECT_ADMIN", false, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_C", "SITE_C1", "SCS"),
                        new ScopeTriple("PROJECT_C", "SITE_C2", "SCS")),
                Map.of("SCS:operations", Set.of("VIEW"))));
        var bizForCMulti = memAudit.query(null, null, null, "BUSINESS", null, null, 1, 20);
        assertThat(bizForCMulti.list()).hasSize(1);
        assertThat(bizForCMulti.list().get(0).entityId()).isEqualTo("CFG-C");
    }

    @Test
    @DisplayName("P0-08 SixLayerMonitorService 租户隔离：Project C 视图绝不混入 24 个硬编码 Demo 节点，且按租户严格隔离节点状态")
    void sixLayerMonitorMultiTenantIsolationNoDemoLeak() {
        // Project C 租户查询 overview：必须为 0 节点（不得泄露 VEH-07/VEH-08/TIP-02/CRANE-01 等 24 个 Demo 假节点）
        bindUser(userContext("u-c1", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_C", "SITE_C1", "SCS")),
                Map.of("SCS:operations", Set.of("VIEW"))));
        var emptyForC = interlockService.overview(null, null);
        assertThat(emptyForC.totalNodes()).isZero();
        assertThat(emptyForC.layers()).hasSize(6);

        // Project C 命名机器上报 CRANE-C1 L1 ACTIVE
        ScopeTriple scopeC = new ScopeTriple("PROJECT_C", "SITE_C1", "SCS");
        ScsMachineRegistry.Binding plcC = mockBinding(
                "plc-gw-c", scopeC, Set.of("/api/v1/ingest/interlock-node"),
                Map.of(ScsCentralScope.Root.COLLISION, Set.of("CRANE-C1")));
        var reqC = new MockHttpServletRequest("POST", "/api/v1/ingest/interlock-node");
        ScsMachineRegistry.bind(reqC, plcC);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(reqC));
        var resC = interlockService.apply(List.of(
                new SixLayerMonitorService.NodeReport(null, "CRANE-C1", "L1_PRECONDITION", "ACTIVE", false, "正常", "plc-gw-c", null)
        ), "plc-gw-c");
        assertThat(resC.applied()).isEqualTo(1);

        // Project C 看到 CRANE-C1（1 个节点），看不到任何 Demo 设备
        bindUser(userContext("u-c1", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(scopeC), Map.of("SCS:operations", Set.of("VIEW"))));
        var viewC = interlockService.overview(null, null);
        assertThat(viewC.totalNodes()).isEqualTo(1);
        assertThat(interlockService.list(null, null, null))
                .extracting(SixLayerMonitorService.NodeView::deviceCode)
                .containsExactly("CRANE-C1");

        // Project B 租户绝对看不到 Project C 的 CRANE-C1，也看不到未归属内存 Demo 设备
        bindUser(userContext("u-b1", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED,
                List.of(new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS")),
                Map.of("SCS:operations", Set.of("VIEW"))));
        var viewB = interlockService.overview(null, null);
        assertThat(viewB.totalNodes()).isZero();
        assertThat(interlockService.recentEvents(50)).isEmpty();
    }

    // ---------- P0-R1：真实 H2 JDBC 看门狗跨租户隔离、后台正确盖戳、只读 GET 不写库不 403、按租户分组广播 ----------

    @Test
    @DisplayName("P0-R1 真实 H2 JdbcAlertRepository + JdbcOpsEventLogRepository：只读 GET 不写库不 403，后台看门狗按条目归属盖戳且按租户分组广播")
    void sixLayerWatchdogRealJdbcH2MultiTenantIsolationAndReadOnlyGet() throws Exception {
        JdbcTemplate h2 = new JdbcTemplate(h2DataSource);
        createH2AlertTables(h2);

        javax.sql.DataSource pgCompatDs = wrapH2PgCompatDataSource(h2DataSource);
        NamedParameterJdbcTemplate pgCompatJdbc = new NamedParameterJdbcTemplate(pgCompatDs);
        Clock clock = Clock.system(ZoneId.of("Asia/Shanghai"));
        JdbcAlertRepository jdbcAlertRepo = new JdbcAlertRepository(pgCompatJdbc, mapper, new DemoMasterData(), clock);
        JdbcOpsEventLogRepository jdbcOpsRepo = new JdbcOpsEventLogRepository(pgCompatJdbc);
        AtomicInteger seq = new AtomicInteger(1);
        AlertNumberGenerator numGen = () -> "ALM-20261225-" + String.format("%03d", seq.getAndIncrement());
        AlertService jdbcAlertService = new AlertService(
                jdbcAlertRepo, new IdempotencyService(null, 60L),
                new DemoUserProperties("USR-001", "安全员", "ADMIN", "安全组", "白班", true),
                new DemoMasterData(),
                clock, AlertChangeNotifier.NOOP, numGen, new DataSourceTransactionManager(pgCompatDs), null);
        DomainLivePublisher publisher = mock(DomainLivePublisher.class);
        SixLayerMonitorService monitor = new SixLayerMonitorService(
                clock, jdbcAlertService, jdbcOpsRepo, publisher, mock(CollisionRepository.class), 30L);

        ScopeTriple scopeB = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
        ScopeTriple scopeC = new ScopeTriple("PROJECT_C", "SITE_C1", "SCS");

        // 1) 租户 C 与租户 B 各自上报正常心跳
        ScsMachineRegistry.Binding plcC = mockBinding("plc-c", scopeC, Set.of("/api/v1/ingest/interlock-node"),
                Map.of(ScsCentralScope.Root.COLLISION, Set.of("CRANE-C1")));
        bindMachine(plcC);
        assertThat(monitor.apply(List.of(new SixLayerMonitorService.NodeReport(
                null, "CRANE-C1", "L1_PRECONDITION", "ACTIVE", false, "正常", "plc-c", null)), "plc-c").applied())
                .isEqualTo(1);

        ScsMachineRegistry.Binding plcB = mockBinding("plc-b", scopeB, Set.of("/api/v1/ingest/interlock-node"),
                Map.of(ScsCentralScope.Root.COLLISION, Set.of("CRANE-01")));
        bindMachine(plcB);
        assertThat(monitor.apply(List.of(new SixLayerMonitorService.NodeReport(
                null, "CRANE-01", "L1_PRECONDITION", "ACTIVE", false, "正常", "plc-b", null)), "plc-b").applied())
                .isEqualTo(1);

        org.mockito.Mockito.clearInvocations(publisher);

        // 2) 让租户 C 节点 CRANE-C1 心跳超时（120s 前）
        expireEntryInMonitor(monitor, "CRANE-C1", System.currentTimeMillis() - 120_000L);
        ReflectionTestUtils.setField(monitor, "lastWatchdogScanAt", -10_000L);

        // 2a) 租户 B 调用只读 overview() / recentEvents()：绝不触发写库，不替租户 C 建告警/写日志，不泄露节点
        bindUser(userContext("u-b", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(scopeB),
                Map.of("SCS:operations", Set.of("VIEW"))));
        var bOverview = monitor.overview(null, null);
        assertThat(bOverview.totalNodes()).isEqualTo(1);
        assertThat(monitor.list(null, null, null)).extracting(SixLayerMonitorService.NodeView::deviceCode)
                .containsExactly("CRANE-01");
        assertThat(h2.queryForObject("SELECT count(*) FROM safety.safety_alert", Integer.class)).isZero();
        assertThat(h2.queryForObject("SELECT count(*) FROM safety.ops_event_log WHERE event_type = 'INTERLOCK_NODE_ABNORMAL'", Integer.class))
                .isZero();

        // 2b) 租户 C 只读用户调用 overview()：绝不抛 403，实时呈现 OFFLINE 且不写库
        bindUser(userContext("u-c-ro", "L4_OPERATOR", true, ScopeSql.Mode.SCOPED, List.of(scopeC),
                Map.of("SCS:operations", Set.of("VIEW"))));
        var cRoOverview = monitor.overview(null, null);
        assertThat(cRoOverview.offline()).isEqualTo(1);
        assertThat(monitor.list("L1", "OFFLINE", "CRANE-C1")).hasSize(1);
        assertThat(h2.queryForObject("SELECT count(*) FROM safety.safety_alert", Integer.class)).isZero();
        assertThat(h2.queryForObject("SELECT count(*) FROM safety.ops_event_log WHERE event_type = 'INTERLOCK_NODE_ABNORMAL'", Integer.class))
                .isZero();

        // 3) 再让租户 B 节点也超时，然后由后台定时看门狗统一扫描（无 HTTP 上下文）
        expireEntryInMonitor(monitor, "CRANE-01", System.currentTimeMillis() - 120_000L);
        RequestContextHolder.resetRequestAttributes();
        ReflectionTestUtils.setField(monitor, "lastWatchdogScanAt", -10_000L);
        monitor.scheduledWatchdog();

        // 3a) 核查真实 H2 safety_alert 归属列：零 NULL 戳、零跨租户串戳
        List<Map<String, Object>> rawAlerts = h2.queryForList(
                "SELECT dedup_key, project_id, region_id, subsystem_code FROM safety.safety_alert ORDER BY dedup_key");
        assertThat(rawAlerts).hasSize(2);
        assertThat(rawAlerts).anySatisfy(row -> {
            assertThat(row.get("dedup_key")).isEqualTo("COLLISION:CRANE-C1:INTERLOCK:L1_PRECONDITION");
            assertThat(row.get("project_id")).isEqualTo("PROJECT_C");
            assertThat(row.get("region_id")).isEqualTo("SITE_C1");
            assertThat(row.get("subsystem_code")).isEqualTo("SCS");
        });
        assertThat(rawAlerts).anySatisfy(row -> {
            assertThat(row.get("dedup_key")).isEqualTo("COLLISION:CRANE-01:INTERLOCK:L1_PRECONDITION");
            assertThat(row.get("project_id")).isEqualTo("PROJECT_B");
            assertThat(row.get("region_id")).isEqualTo("SHEN_TIE");
            assertThat(row.get("subsystem_code")).isEqualTo("SCS");
        });

        // 3b) 核查真实 H2 ops_event_log 归属列：零 NULL 戳、零跨租户串戳
        List<Map<String, Object>> rawOpsLogs = h2.queryForList(
                "SELECT edge_node_code, event_type, message, project_id, region_id, subsystem_code "
                        + "FROM safety.ops_event_log WHERE event_type = 'INTERLOCK_NODE_ABNORMAL' ORDER BY edge_node_code");
        assertThat(rawOpsLogs).hasSize(2);
        assertThat(rawOpsLogs).anySatisfy(row -> {
            assertThat(row.get("edge_node_code")).isEqualTo("CRANE-C1");
            assertThat(String.valueOf(row.get("message"))).contains("正常生效 变为 节点离线");
            assertThat(row.get("project_id")).isEqualTo("PROJECT_C");
            assertThat(row.get("region_id")).isEqualTo("SITE_C1");
            assertThat(row.get("subsystem_code")).isEqualTo("SCS");
        });
        assertThat(rawOpsLogs).anySatisfy(row -> {
            assertThat(row.get("edge_node_code")).isEqualTo("CRANE-01");
            assertThat(row.get("project_id")).isEqualTo("PROJECT_B");
            assertThat(row.get("region_id")).isEqualTo("SHEN_TIE");
            assertThat(row.get("subsystem_code")).isEqualTo("SCS");
        });

        // 3c) 按租户作用域读取：租户 C 只见 CRANE-C1，租户 B 只见 CRANE-01
        bindUser(userContext("u-c", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(scopeC),
                Map.of("SCS:operations", Set.of("VIEW"), "SCS:alarms", Set.of("VIEW"))));
        assertThat(jdbcAlertRepo.findAll()).extracting(a -> a.dedupKey)
                .containsExactly("COLLISION:CRANE-C1:INTERLOCK:L1_PRECONDITION");
        assertThat(jdbcOpsRepo.recent(50, null, null, "INTERLOCK_NODE_ABNORMAL", null, null))
                .extracting(l -> l.nodeId).containsExactly("CRANE-C1");

        bindUser(userContext("u-b", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(scopeB),
                Map.of("SCS:operations", Set.of("VIEW"), "SCS:alarms", Set.of("VIEW"))));
        assertThat(jdbcAlertRepo.findAll()).extracting(a -> a.dedupKey)
                .containsExactly("COLLISION:CRANE-01:INTERLOCK:L1_PRECONDITION");
        assertThat(jdbcOpsRepo.recent(50, null, null, "INTERLOCK_NODE_ABNORMAL", null, null))
                .extracting(l -> l.nodeId).containsExactly("CRANE-01");

        // 3d) 核查 WS 广播按 scopeKey 分组独立发送，ScopedLiveEventPolicy 解析各自为单租户
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        org.mockito.Mockito.verify(publisher, org.mockito.Mockito.times(2))
                .publish(eq("interlock.nodes.changed"), payloadCaptor.capture());
        ScopedLiveEventPolicy wsPolicy = new ScopedLiveEventPolicy(h2NamedJdbc);
        List<Set<ScopeTriple>> resolvedScopes = payloadCaptor.getAllValues().stream()
                .map(p -> wsPolicy.resolve("interlock.nodes.changed", mapper.valueToTree(p)))
                .map(aud -> {
                    assertThat(aud.resolved()).isTrue();
                    return aud.scopes();
                })
                .toList();
        assertThat(resolvedScopes).containsExactlyInAnyOrder(Set.of(scopeB), Set.of(scopeC));
    }

    // ---------- P0-R2：EdgeIngestReconcileService 内存回退租户隔离与 DENY 短路 ----------

    @Test
    @DisplayName("P0-R2 EdgeIngestReconcileService 内存回退与模拟报告严格按租户隔离，DENY 写 403 查返空")
    void edgeReconcileMultiTenantMemoryFallbackAndDenyShortCircuit() {
        javax.sql.DataSource pgCompatDs = wrapH2PgCompatDataSource(h2DataSource);
        NamedParameterJdbcTemplate pgCompatJdbc = new NamedParameterJdbcTemplate(pgCompatDs);
        JdbcOpsEventLogRepository jdbcOpsRepo = new JdbcOpsEventLogRepository(pgCompatJdbc);
        EdgeIngestReconcileService svc = new EdgeIngestReconcileService(
                new InMemoryEdgeEventQueueRepository(), jdbcOpsRepo, auditLogService,
                mapper, Clock.system(ZoneId.of("Asia/Shanghai")), 300L, 60L, 7L);

        ScopeTriple scopeB = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
        ScopeTriple scopeC = new ScopeTriple("PROJECT_C", "SITE_C1", "SCS");
        UserContext userB = userContext("u-b", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(scopeB),
                Map.of("SCS:operations", Set.of("VIEW", "CONFIRM")));
        UserContext userC = userContext("u-c", "L4_OPERATOR", false, ScopeSql.Mode.SCOPED, List.of(scopeC),
                Map.of("SCS:operations", Set.of("VIEW", "CONFIRM")));
        UserContext userDeny = userContext("u-deny", "L4_OPERATOR", false, ScopeSql.Mode.DENY, List.of(),
                Map.of("SCS:operations", Set.of("VIEW")));

        String ts = OffsetDateTime.now(ZoneId.of("Asia/Shanghai")).minusSeconds(30).toString();
        var reqB = new EdgeIngestReconcileService.BatchRequest(
                "edge-gw-b", "B-TENANT-B-1", "EDGE-03",
                List.of(new EdgeIngestReconcileService.IngestItem("E-B1", "CRANE-01", "collision-risk", ts, null, 1L, "B-TENANT-B-1", null)),
                1, null, null);

        // 1) 租户 B 提交真实批次与隔离演示批次
        bindUser(userB);
        var submittedB = svc.submit(reqB);
        assertThat(submittedB.acceptedCount()).isEqualTo(1);
        var simB = svc.simulateScenario("normal");
        assertThat(simB.simulated()).isTrue();
        assertThat(svc.list(20, false)).extracting(EdgeIngestReconcileService.BatchReport::batchId)
                .containsExactly("B-TENANT-B-1");
        assertThat(svc.find("B-TENANT-B-1", false)).isPresent();
        assertThat(svc.slaSummary().get("batchCount")).isEqualTo(1);

        // 2) 0 批次的租户 C：读回为空后走内存回退也必须严格返回空，绝不泄露租户 B 的真实/演示批次与 SLA
        bindUser(userC);
        assertThat(svc.list(20, false)).isEmpty();
        assertThat(svc.list(20, true)).isEmpty();
        assertThat(svc.find("B-TENANT-B-1", false)).isEmpty();
        assertThat(svc.find(simB.batchId(), true)).isEmpty();
        assertThat(svc.slaSummary().get("batchCount")).isEqualTo(0);
        assertThat(svc.slaSummary().get("slaMetCount")).isEqualTo(0L);

        // 3) DENY 租户：查询返空、SLA 为 0，写 submit / simulateScenario 显式抛 403
        bindUser(userDeny);
        assertThat(svc.list(20, true)).isEmpty();
        assertThat(svc.find("B-TENANT-B-1", true)).isEmpty();
        assertThat(svc.find(simB.batchId(), true)).isEmpty();
        assertThat(svc.slaSummary().get("batchCount")).isEqualTo(0);
        assertThatThrownBy(() -> svc.submit(reqB))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThatThrownBy(() -> svc.simulateScenario("normal"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ---- helpers ----

    private static void bindMachine(ScsMachineRegistry.Binding binding) {
        var req = new MockHttpServletRequest("POST", "/api/v1/ingest/interlock-node");
        ScsMachineRegistry.bind(req, binding);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    @SuppressWarnings("unchecked")
    private static void expireEntryInMonitor(SixLayerMonitorService monitor, String deviceCode, long expiredMs) throws Exception {
        Map<Object, Object> map = (Map<Object, Object>) ReflectionTestUtils.getField(monitor, "entries");
        Object key = map.keySet().stream().filter(k -> k.toString().contains(deviceCode)).findFirst().orElseThrow();
        Object entry = map.get(key);
        java.lang.reflect.Constructor<?> ctor = entry.getClass().getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        String[] names = {"nodeCode", "deviceCode", "layerCode", "reportedState", "shieldedFlag", "detail",
                "source", "lastReportAt", "lastChangeAt", "lastSeenAtMs", "offlineSince", "alertId"};
        Object[] args = new Object[ctor.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            if (i == 9) {
                args[i] = expiredMs;
            } else {
                var accessor = entry.getClass().getDeclaredMethod(names[i]);
                accessor.setAccessible(true);
                args[i] = accessor.invoke(entry);
            }
        }
        map.put(key, ctor.newInstance(args));
    }

    private static void createH2AlertTables(JdbcTemplate h2) {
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
        h2.execute("""
                CREATE TABLE safety.safety_alert_timeline (
                    id BIGSERIAL PRIMARY KEY,
                    alert_id UUID NOT NULL,
                    sequence_no INT NOT NULL,
                    event_type VARCHAR(64),
                    state_code VARCHAR(32),
                    message VARCHAR(1000),
                    occurred_at TIMESTAMP WITH TIME ZONE,
                    created_at TIMESTAMP WITH TIME ZONE
                )
                """);
        h2.execute("""
                CREATE TABLE safety.safety_alert_evidence (
                    id BIGSERIAL PRIMARY KEY,
                    alert_id UUID NOT NULL,
                    evidence_type VARCHAR(64),
                    source_code VARCHAR(64),
                    occurred_at TIMESTAMP WITH TIME ZONE,
                    payload CLOB,
                    created_at TIMESTAMP WITH TIME ZONE
                )
                """);
        h2.execute("""
                CREATE TABLE safety.safety_alert_treatment (
                    id BIGSERIAL PRIMARY KEY,
                    alert_id UUID NOT NULL,
                    measures CLOB,
                    summary VARCHAR(1000),
                    operator_name_snapshot VARCHAR(128),
                    attachments CLOB,
                    submitted_at TIMESTAMP WITH TIME ZONE,
                    created_at TIMESTAMP WITH TIME ZONE
                )
                """);
        h2.execute("""
                CREATE TABLE safety.safety_alert_linkage (
                    id BIGSERIAL PRIMARY KEY,
                    alert_id UUID NOT NULL,
                    status_code VARCHAR(32),
                    started_at TIMESTAMP WITH TIME ZONE,
                    finished_at TIMESTAMP WITH TIME ZONE,
                    created_at TIMESTAMP WITH TIME ZONE
                )
                """);
        h2.execute("""
                CREATE TABLE safety.safety_alert_linkage_step (
                    id BIGSERIAL PRIMARY KEY,
                    linkage_id BIGINT NOT NULL,
                    step_no INT NOT NULL,
                    step_name VARCHAR(128),
                    status_code VARCHAR(32),
                    action_text VARCHAR(512),
                    created_at TIMESTAMP WITH TIME ZONE
                )
                """);
    }

    /** 仅测试用 H2-PG DataSource 轻量代理：将 INSERT ... RETURNING id 转为 H2 FINAL TABLE 并解包 PGobject。 */
    private static javax.sql.DataSource wrapH2PgCompatDataSource(javax.sql.DataSource delegate) {
        return (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(
                javax.sql.DataSource.class.getClassLoader(),
                new Class<?>[]{javax.sql.DataSource.class},
                (proxy, method, args) -> {
                    Object res = invokeUnwrapped(method, delegate, args);
                    if ("getConnection".equals(method.getName()) && res instanceof java.sql.Connection conn) {
                        return wrapH2PgCompatConnection(conn);
                    }
                    return res;
                });
    }

    private static java.sql.Connection wrapH2PgCompatConnection(java.sql.Connection delegate) {
        return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                java.sql.Connection.class.getClassLoader(),
                new Class<?>[]{java.sql.Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName()) && args != null && args.length > 0 && args[0] instanceof String sql) {
                        args[0] = rewriteReturningSql(sql);
                    }
                    Object res = invokeUnwrapped(method, delegate, args);
                    if (res instanceof java.sql.PreparedStatement ps) {
                        return wrapH2PgCompatPreparedStatement(ps);
                    }
                    return res;
                });
    }

    private static java.sql.PreparedStatement wrapH2PgCompatPreparedStatement(java.sql.PreparedStatement delegate) {
        return (java.sql.PreparedStatement) java.lang.reflect.Proxy.newProxyInstance(
                java.sql.PreparedStatement.class.getClassLoader(),
                new Class<?>[]{java.sql.PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("setObject".equals(method.getName()) && args != null && args.length >= 2
                            && args[1] instanceof org.postgresql.util.PGobject pg) {
                        delegate.setString((Integer) args[0], pg.getValue());
                        return null;
                    }
                    return invokeUnwrapped(method, delegate, args);
                });
    }

    private static Object invokeUnwrapped(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            throw ite.getTargetException();
        }
    }

    private static String rewriteReturningSql(String sql) {
        if (sql == null) return null;
        String normalized = sql.replaceAll("(?i)\\btimestamptz\\b", "TIMESTAMP WITH TIME ZONE");
        String trimmed = normalized.trim();
        String upper = trimmed.toUpperCase(java.util.Locale.ROOT);
        int idx = upper.lastIndexOf("RETURNING ID");
        if (idx > 0 && upper.startsWith("INSERT")) {
            return "SELECT id FROM FINAL TABLE (" + trimmed.substring(0, idx).trim() + ")";
        }
        return normalized;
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
                Set.of("MACHINE_INGEST"), Set.of(), Map.of(), Set.of(), "rev-test",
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
        var req = new MockHttpServletRequest("GET", "/api/v1/ops/audit-logs");
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    @SuppressWarnings("unchecked")
    private static void clearInterlockCache(SixLayerMonitorService svc) {
        var entries = (Map<?, ?>) ReflectionTestUtils.getField(svc, "entries");
        if (entries != null) entries.clear();
        var events = (java.util.Collection<Object>) ReflectionTestUtils.getField(svc, "events");
        if (events != null) events.clear();
    }
}
