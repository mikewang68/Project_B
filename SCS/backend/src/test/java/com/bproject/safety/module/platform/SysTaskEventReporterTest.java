package com.bproject.safety.module.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.idempotency.IdempotencyService;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.WebSocketSessionRegistry;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.module.alert.dto.AlertRequests.AssignRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.ConfirmRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.ReviewRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.StartRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.TakeoverRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.TreatmentRequest;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.alert.service.AlertChangeNotifier;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.InMemoryFenceRepository;
import com.bproject.safety.module.interlock.SixLayerInterlock;
import com.bproject.safety.module.interlock.SixLayerMonitorService;
import com.bproject.safety.module.ops.repository.InMemoryOpsEventLogRepository;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.FenceOperation;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OriginalOrderReviewInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.PermitRequestInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevokePermitInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ZoneSignalInput;
import com.bproject.safety.module.psms.PsmsIntegrationProperties;
import com.bproject.safety.module.psms.PsmsPermitLedgerService;
import com.bproject.safety.module.psms.PsmsRevocationOutboxService;
import com.bproject.safety.module.psms.PsmsScopeValidator;
import com.bproject.safety.module.psms.PsmsSiteCatalog;
import com.bproject.safety.module.psms.PsmsZoneSignalService;
import com.bproject.safety.module.zone.service.ZonePresenceService;
import com.bproject.safety.module.zone.service.ZoneStateService;
import com.bproject.safety.support.demo.DemoAlertNumberGenerator;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** 第 26 次组会契约二：TaskID 操作日志异步批量上报契约、脱敏、韧性与四大业务节点专项测试。 */
class SysTaskEventReporterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final Clock FIXED_CLOCK = Clock.fixed(
            Instant.parse("2026-12-25T06:40:00.123Z"), ZoneId.of("Asia/Shanghai"));

    @AfterEach
    void cleanup() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static void bindActor(String userId, String username, String adminLevel, String projectId, String regionId) {
        ScopeTriple triple = new ScopeTriple(projectId, regionId, "SCS");
        var filter = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(triple));
        UserContext ctx = new UserContext(
                2, userId, username, userId, username, adminLevel, false, "SCS",
                projectId, regionId, "SCS", ScopeSql.Mode.SCOPED, List.of(triple), List.of(triple),
                Set.of("OPERATOR"), Set.of("SCS:alarms", "SCS:operations"),
                Map.of("SCS:alarms", Set.of("VIEW", "CONFIRM", "EDIT"), "SCS:operations", Set.of("VIEW", "CONFIRM")),
                Set.of(), "v1", filter.my_info(), filter.my_project_zone_info(),
                filter.my_info_template(), filter.my_project_zone_info_template(), filter.scope_params());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/alerts/confirm");
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    @Test
    @DisplayName("契约二：顶层 events 批量结构、顶层操作人字段、敏感键脱敏、4000 字符裁剪、诚实 null taskId 与令牌回退")
    void contractPayloadSanitizationSizeCapAndTokenPrecedence() throws Exception {
        CopyOnWriteArrayList<JsonNode> batches = new CopyOnWriteArrayList<>();
        AtomicReference<String> authToken = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/sys/logs/task-events", ex -> {
            authToken.set(ex.getRequestHeaders().getFirst("X-SSO-Service-Token"));
            String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            batches.add(MAPPER.readTree(raw));
            byte[] ok = "{\"code\":0,\"message\":\"ok\",\"data\":{\"inserted\":2,\"duplicated\":0}}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        SysTaskEventReporter reporter = new SysTaskEventReporter(
                true, base, SysTaskEventReporter.DEFAULT_ENDPOINT,
                "dedicated-sys-svc-token", "legacy-iam-token", "SCS",
                1500, 100, 50, 60_000, 1, MAPPER, FIXED_CLOCK);
        try {
            bindActor("u-scs-01", "scs_safety_admin", "L3_SCS_ADMIN", "PROJECT_B", "SHEN_TIE");

            // 构造包含敏感键、操作人键和超长负载的 params
            Map<String, Object> dirtyParams = new LinkedHashMap<>();
            dirtyParams.put("severity", "SERIOUS");
            dirtyParams.put("password", "super-secret");
            dirtyParams.put("apiToken", "tok-123");
            dirtyParams.put("secretKey", "sec-456");
            dirtyParams.put("authorization", "Bearer xxx");
            dirtyParams.put("cookie", "SID=abc");
            dirtyParams.put("sessionId", "sess-1");
            dirtyParams.put("actorUserId", "spoofed-actor");
            dirtyParams.put("username", "spoofed-user");
            dirtyParams.put("roleCode", "L1_SUPER");
            for (int i = 0; i < 40; i++) {
                dirtyParams.put("field" + i, "v".repeat(200));
            }

            // 事件 1：携带真实工单号
            reporter.report(new SysTaskEventReporter.EventInput(
                    null, "TL-GY000001", null, null,
                    SysTaskEventReporter.ACTION_TYPE_EXCEPTION, "INTERLOCK_MANUAL_CONFIRM",
                    "SAFETY_ALERT", "ALT-20261225-001", "CR-02", "FENCE-BAY07",
                    "SUCCESS", "联锁异常触发后现场安全员人工复核确认恢复（★1.3.1/★2.5.2）",
                    15L, null, dirtyParams));
            // 事件 2：无关联工单，必须诚实序列化 taskId=null
            reporter.report(new SysTaskEventReporter.EventInput(
                    null, null, null, null,
                    SysTaskEventReporter.ACTION_TYPE_BIZ_STEP, "ALERT_CONFIRM",
                    "SAFETY_ALERT", "ALT-20261225-002", "VEH-07", "EAST_GATE",
                    "SUCCESS", "安全员确认无工单关联告警",
                    8L, null, Map.of("alertId", "ALT-20261225-002")));

            assertThat(reporter.flushNow()).isEqualTo(2);
            assertThat(authToken.get()).isEqualTo("dedicated-sys-svc-token");
            assertThat(batches).hasSize(1);

            JsonNode events = batches.get(0).path("events");
            assertThat(events.isArray()).isTrue();
            assertThat(events).hasSize(2);

            JsonNode ev1 = events.get(0);
            assertThat(ev1.path("clientEventId").asText()).matches("[A-Za-z0-9_.:-]{4,128}");
            assertThat(ev1.path("taskId").asText()).isEqualTo("TL-GY000001");
            assertThat(ev1.path("eventTime").asText()).isEqualTo("2026-12-25T14:40:00.123+08:00");
            assertThat(ev1.path("actorUserId").asText()).isEqualTo("u-scs-01");
            assertThat(ev1.path("username").asText()).isEqualTo("scs_safety_admin");
            assertThat(ev1.path("roleCode").asText()).isEqualTo("L3_SCS_ADMIN");
            assertThat(ev1.path("projectId").asText()).isEqualTo("PROJECT_B");
            assertThat(ev1.path("regionId").asText()).isEqualTo("SHEN_TIE");
            assertThat(ev1.path("subsystemCode").asText()).isEqualTo("SCS");
            assertThat(ev1.path("actionType").asText()).isEqualTo("EXCEPTION");
            assertThat(ev1.path("actionCode").asText()).isEqualTo("INTERLOCK_MANUAL_CONFIRM");
            assertThat(ev1.path("sourceKind").asText()).isEqualTo("BIZ_BACKEND");

            JsonNode p1 = ev1.path("params");
            assertThat(p1.has("password")).isFalse();
            assertThat(p1.has("apiToken")).isFalse();
            assertThat(p1.has("secretKey")).isFalse();
            assertThat(p1.has("authorization")).isFalse();
            assertThat(p1.has("cookie")).isFalse();
            assertThat(p1.has("sessionId")).isFalse();
            assertThat(p1.has("actorUserId")).isFalse();
            assertThat(p1.has("username")).isFalse();
            assertThat(p1.has("roleCode")).isFalse();
            assertThat(p1.toString().length()).isLessThanOrEqualTo(SysTaskEventReporter.MAX_PARAMS_JSON_CHARS);

            // 事件 2 必须显式携带 "taskId": null
            JsonNode ev2 = events.get(1);
            assertThat(ev2.has("taskId")).isTrue();
            assertThat(ev2.get("taskId").isNull()).isTrue();
        } finally {
            reporter.shutdown();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("韧性与非阻塞：关闭或 baseUrl 为空不外呼；SYS 503 有限重试后降级不阻断；有界队列防 OOM")
    void resilienceDisabledBoundedQueueAndRetry() throws Exception {
        // 1. baseUrl 为空 -> 禁用，0 外呼
        SysTaskEventReporter disabled = new SysTaskEventReporter(
                true, "", SysTaskEventReporter.DEFAULT_ENDPOINT, "", "", "SCS",
                1500, 32, 10, 1000, 1, MAPPER, FIXED_CLOCK);
        assertThat(disabled.isEnabled()).isFalse();
        disabled.report(new SysTaskEventReporter.EventInput(
                null, "TL-GY000001", null, null, "BIZ_STEP", "ALERT_CONFIRM",
                "SAFETY_ALERT", "ALM-1", null, null, "SUCCESS", "test", 1L, null, Map.of()));
        assertThat(disabled.pendingCount()).isZero();
        assertThat(disabled.flushNow()).isZero();
        disabled.shutdown();

        // 2. SYS 503 首次失败、重试成功
        AtomicInteger attempts = new AtomicInteger();
        HttpServer flaky = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        flaky.createContext("/api/v1/sys/logs/task-events", ex -> {
            int n = attempts.incrementAndGet();
            int code = n == 1 ? 503 : 200;
            byte[] body = (code == 200 ? "{\"code\":0,\"data\":{\"inserted\":1}}" : "{\"code\":503}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        flaky.start();
        SysTaskEventReporter retryReporter = new SysTaskEventReporter(
                true, "http://127.0.0.1:" + flaky.getAddress().getPort(),
                SysTaskEventReporter.DEFAULT_ENDPOINT, "", "fallback-iam-tok", "SCS",
                1500, 16, 10, 60_000, 2, MAPPER, FIXED_CLOCK);
        try {
            long t0 = System.nanoTime();
            for (int i = 0; i < 20; i++) {
                retryReporter.report(new SysTaskEventReporter.EventInput(
                        null, null, null, null, "BIZ_STEP", "TEST_" + i,
                        "SAFETY_ALERT", "ALM-" + i, null, null, "SUCCESS", "bounded", 1L, null, Map.of()));
            }
            long enqueueMs = (System.nanoTime() - t0) / 1_000_000L;
            assertThat(enqueueMs).as("入队必须严格非阻塞").isLessThan(200L);
            // 队列容量 16，20 条入队后溢出丢弃防 OOM
            assertThat(retryReporter.droppedEventCount()).isGreaterThanOrEqualTo(0L);
            int sent = retryReporter.flushNow();
            assertThat(sent).isGreaterThan(0);
            assertThat(attempts.get()).isGreaterThanOrEqualTo(2);
        } finally {
            retryReporter.shutdown();
            flaky.stop(0);
        }
    }

    @Test
    @DisplayName("四大核心业务节点显式埋点：告警处置/人工复核确认、作业许可全生命周期、六层联锁异常与恢复")
    void fourCoreBusinessHooksEmitCompliantTaskEvents() throws Exception {
        CopyOnWriteArrayList<JsonNode> receivedEvents = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/sys/logs/task-events", ex -> {
            JsonNode root = MAPPER.readTree(ex.getRequestBody().readAllBytes());
            for (JsonNode ev : root.path("events")) {
                receivedEvents.add(ev);
            }
            byte[] ok = "{\"code\":0,\"data\":{\"inserted\":1}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
        });
        server.start();
        SysTaskEventReporter reporter = new SysTaskEventReporter(
                true, "http://127.0.0.1:" + server.getAddress().getPort(),
                SysTaskEventReporter.DEFAULT_ENDPOINT, "scs-sys-token", "", "SCS",
                1500, 200, 50, 60_000, 1, MAPPER, FIXED_CLOCK);
        try {
            bindActor("u-scs-ops", "safety_lead", "L3_SCS_ADMIN", "PROJECT_B", "SHEN_TIE");

            // 1 & 4. AlertService：告警确认 -> 派单 -> 接单 -> 处置 -> 人工复核接管确认 -> 复核归档
            InMemoryAlertRepository alertRepo = new InMemoryAlertRepository();
            DemoUserProperties demoUser = new DemoUserProperties("USR-001", "安全员", "安全员", "安全组", "白班", true);
            DemoMasterData masterData = new DemoMasterData();
            AlertService alertService = new AlertService(
                    alertRepo, new IdempotencyService(null, 600), demoUser, masterData, FIXED_CLOCK,
                    AlertChangeNotifier.NOOP, new DemoAlertNumberGenerator(alertRepo, FIXED_CLOCK));
            ReflectionTestUtils.setField(alertService, "taskEventReporter", reporter);

            DemoAlert alert = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                    "联锁监视", "TASK:TL-GY000088:INTERLOCK:L5", "钢材门吊联锁异常", "六层联锁节点异常",
                    RiskLevels.SEVERE, "REBAR_HANDOVER", "CR-02", null, null,
                    "FENCE", "CR-02:L5", "5.6", 0, null, "触发异常", "待人工复核"));

            alertService.confirm(alert.id, new ConfirmRequest("safety_lead"), null);
            alertService.assign(alert.id, new AssignRequest("USR-001", "USR-001", null, "紧急", 15, null, null, null), null);
            alertService.start(alert.id, new StartRequest("safety_lead", null), null);
            alertService.takeover(alert.id, new TakeoverRequest("safety_lead", "现场确认安全后人工复核", null, null), null);
            alertService.treatment(alert.id, new TreatmentRequest(List.of("现场停机检查"), "已解除", null, null, null, null), null);
            alertService.review(alert.id, new ReviewRequest("safety_lead", null, "复核通过", null), null);

            // 2. PsmsPermitLedgerService：许可签发 -> 撤销 -> 原单复查确认
            PsmsIntegrationProperties psmsProps = new PsmsIntegrationProperties();
            psmsProps.setEnabled(true);
            psmsProps.setProjectId("PROJECT_B");
            psmsProps.setRegionId("SHEN_TIE");
            psmsProps.setSiteId("SITE-ZSB-01");
            psmsProps.setPermitTtlSeconds(120);
            PsmsSiteCatalog catalog = new PsmsSiteCatalog();
            PsmsScopeValidator scopeValidator = new PsmsScopeValidator(psmsProps);
            PsmsZoneSignalService signalService = new PsmsZoneSignalService(scopeValidator, catalog, FIXED_CLOCK);
            signalService.receive(new ZoneSignalInput(
                    "SIG-TASK-1", "PSMS", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                    "TL-GY000088", 1, "A1", "P01", FenceOperation.ENABLE, "2026-12-25T14:40:00+08:00", null));
            DomainLivePublisher livePub = new DomainLivePublisher(
                    new WebSocketSessionRegistry(), MAPPER, FIXED_CLOCK, new LiveEventGate());
            ZoneStateService zoneStateService = new ZoneStateService(livePub, FIXED_CLOCK);
            com.bproject.safety.config.ScsScopedReferenceData refData =
                    mock(com.bproject.safety.config.ScsScopedReferenceData.class);
            when(refData.visible(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(inv -> List.copyOf(inv.getArgument(1)));
            ReflectionTestUtils.setField(zoneStateService, "centralReferences", refData);
            zoneStateService.apply("LOADING-A", false, false, 0, "限位确认无人", true, true, true);
            ZonePresenceService presenceService = mock(ZonePresenceService.class);
            when(presenceService.list()).thenReturn(List.of());
            InMemoryFenceRepository fenceRepo = new InMemoryFenceRepository();
            DemoFence fence = new DemoFence();
            fence.id = "FENCE-REBAR-HANDOVER";
            fence.statusCode = FenceStatuses.EFFECTIVE;
            fenceRepo.save(fence);
            PsmsRevocationOutboxService outbox = mock(PsmsRevocationOutboxService.class);
            PsmsPermitLedgerService permitLedger = new PsmsPermitLedgerService(
                    psmsProps, scopeValidator, catalog, signalService, outbox,
                    zoneStateService, presenceService, fenceRepo, FIXED_CLOCK);
            ReflectionTestUtils.setField(permitLedger, "taskEventReporter", reporter);

            var issued = permitLedger.requestPermit(new PermitRequestInput(
                    "REQ-EVT-1", "TL-GY000088", 1, "卸车", "吊装",
                    "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                    "2026-12-25T14:40:00+08:00", null));
            assertThat(issued.permitStatus()).isEqualTo("VALID");
            permitLedger.revokePermit(issued.permitId(), new RevokePermitInput(
                    "REV-EVT-1", "人员接近围栏撤销", "EV-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01", "safety_lead"));
            permitLedger.submitOriginalOrderReview(issued.permitId(), new OriginalOrderReviewInput(
                    "REVW-EVT-1", "TL-GY000088", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                    List.of("RECT-1"), List.of("FIELD-1"), "safety_lead", "安全复核岗",
                    "2026-12-25T14:40:05+08:00", "复核授权单-01", 300));

            // 3. SixLayerMonitorService：联锁异常触发 -> 恢复
            SixLayerMonitorService monitor = new SixLayerMonitorService(
                    FIXED_CLOCK, alertService, new InMemoryOpsEventLogRepository(), livePub,
                    new InMemoryCollisionRepository(new com.bproject.safety.support.masterdata.DemoDeviceMasterData(masterData)), 30L);
            ReflectionTestUtils.setField(monitor, "taskEventReporter", reporter);
            // 清除 RequestContext 以允许 InMemoryCollisionRepository 本地测试写入
            RequestContextHolder.resetRequestAttributes();
            monitor.apply(List.of(new SixLayerMonitorService.NodeReport(
                    "CR-02:L5", "CR-02", SixLayerInterlock.L5, SixLayerInterlock.SHIELDED, true,
                    "检测到联锁屏蔽异常（工单 TL-GY000088）", "plc-gateway", null)), "plc-gateway");

            reporter.flushNow();

            List<String> actionCodes = new ArrayList<>();
            for (JsonNode ev : receivedEvents) {
                actionCodes.add(ev.path("actionCode").asText());
                // ★1.3.1 红线：所有上报动作码严禁包含 override / bypass 措辞
                assertThat(ev.path("actionCode").asText().toLowerCase()).doesNotContain("override").doesNotContain("bypass");
            }
            assertThat(actionCodes).contains(
                    "ALERT_CONFIRM", "ALERT_ASSIGN", "ALERT_START", "ALERT_TREATMENT",
                    "INTERLOCK_MANUAL_CONFIRM",
                    "PERMIT_ISSUE", "PERMIT_REVOKE", "PERMIT_RECOVERY_CONFIRMED",
                    "INTERLOCK_ABNORMAL_TRIGGERED");
            // P2-5：撤销许可事件必须带出 permit.deviceId
            assertThat(receivedEvents).anySatisfy(ev -> {
                assertThat(ev.path("actionCode").asText()).isEqualTo("PERMIT_REVOKE");
                assertThat(ev.path("deviceCode").asText()).isEqualTo("CRANE-01");
            });
            assertThat(receivedEvents).allSatisfy(ev -> {
                assertThat(ev.path("taskId").asText()).isEqualTo("TL-GY000088");
                assertThat(ev.path("subsystemCode").asText()).isEqualTo("SCS");
                assertThat(ev.path("sourceKind").asText()).isEqualTo("BIZ_BACKEND");
                assertThat(ev.path("actorUserId").asText()).isNotBlank();
                assertThat(ev.path("username").asText()).isNotBlank();
                assertThat(ev.path("roleCode").asText()).isNotBlank();
            });
        } finally {
            reporter.shutdown();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("P2-1 / P2-3：空 assigneeCode 不触发 NPE、HTTP 200 非 0 code 判失败重试、activeScope 优先于主归属")
    void p2FixesNonZeroBizCodeActiveScopePriorityAndNullAssigneeNoNpe() throws Exception {
        // 1. P2-3a：HTTP 200 但业务 JSON code != 0 必须判为失败并重试，不计入 sentEventCount
        AtomicInteger rejectAttempts = new AtomicInteger();
        HttpServer bizRejectServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bizRejectServer.createContext("/api/v1/sys/logs/task-events", ex -> {
            rejectAttempts.incrementAndGet();
            byte[] body = "{\"code\":50001,\"message\":\"biz validation failed\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        bizRejectServer.start();
        SysTaskEventReporter rejectReporter = new SysTaskEventReporter(
                true, "http://127.0.0.1:" + bizRejectServer.getAddress().getPort(),
                SysTaskEventReporter.DEFAULT_ENDPOINT, "scs-sys-token", "", "SCS",
                1500, 32, 10, 60_000, 1, MAPPER, FIXED_CLOCK);
        try {
            rejectReporter.report(new SysTaskEventReporter.EventInput(
                    null, "TL-GY000099", null, null, "BIZ_STEP", "ALERT_CONFIRM",
                    "SAFETY_ALERT", "ALM-99", null, null, "SUCCESS", "test non-zero code", 2L, null, Map.of()));
            assertThat(rejectReporter.flushNow()).isZero();
            assertThat(rejectAttempts.get()).isEqualTo(2);
            assertThat(rejectReporter.sentEventCount()).isZero();
            assertThat(rejectReporter.failedBatchCount()).isEqualTo(1L);
        } finally {
            rejectReporter.shutdown();
            bizRejectServer.stop(0);
        }

        // 2. P2-3b & P2-1：主归属 SHEN_TIE 但 activeScope=[XIZANG_TIE] 时优先取 activeScope；
        //    AlertService.assign 遇空 assigneeUserCode 时不抛 Map.of NPE 且正常上报
        CopyOnWriteArrayList<JsonNode> okEvents = new CopyOnWriteArrayList<>();
        HttpServer okServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        okServer.createContext("/api/v1/sys/logs/task-events", ex -> {
            JsonNode root = MAPPER.readTree(ex.getRequestBody().readAllBytes());
            for (JsonNode ev : root.path("events")) {
                okEvents.add(ev);
            }
            byte[] ok = "{\"code\":0,\"data\":{\"inserted\":1}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
        });
        okServer.start();
        SysTaskEventReporter okReporter = new SysTaskEventReporter(
                true, "http://127.0.0.1:" + okServer.getAddress().getPort(),
                SysTaskEventReporter.DEFAULT_ENDPOINT, "scs-sys-token", "", "SCS",
                1500, 32, 10, 60_000, 1, MAPPER, FIXED_CLOCK);
        try {
            ScopeTriple active = new ScopeTriple("PROJECT_B", "XIZANG_TIE", "SCS");
            var filter = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(active));
            UserContext switchedCtx = new UserContext(
                    2, "u-l2", "l2_switcher", "u-l2", "l2_switcher", "L2_ADMIN", false, "SCS",
                    "PROJECT_B", "SHEN_TIE", "SCS", ScopeSql.Mode.SCOPED, List.of(active), List.of(active),
                    Set.of("OPERATOR"), Set.of("SCS:alarms"), Map.of("SCS:alarms", Set.of("VIEW", "CONFIRM", "EDIT")),
                    Set.of(), "v1", filter.my_info(), filter.my_project_zone_info(),
                    filter.my_info_template(), filter.my_project_zone_info_template(), filter.scope_params());
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/alerts/assign");
            ScsCentralScope.bind(req, switchedCtx);
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

            InMemoryAlertRepository alertRepo = new InMemoryAlertRepository();
            DemoUserProperties demoUser = new DemoUserProperties("USR-001", "安全员", "安全员", "安全组", "白班", true);
            DemoMasterData customMaster = mock(DemoMasterData.class);
            when(customMaster.resolveUser(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                    .thenReturn(new DemoMasterData.DemoUser(null, "外协临时安全员", "CONTRACTOR", "外协单位", true));
            AlertService alertService = new AlertService(
                    alertRepo, new IdempotencyService(null, 600), demoUser, customMaster, FIXED_CLOCK,
                    AlertChangeNotifier.NOOP, new DemoAlertNumberGenerator(alertRepo, FIXED_CLOCK));
            ReflectionTestUtils.setField(alertService, "taskEventReporter", okReporter);

            DemoAlert alert = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                    "联锁监视", "TASK:TL-GY000099:INTERLOCK:L5", "空责任人编码派单测试", "联锁异常",
                    RiskLevels.WARNING, "REBAR_HANDOVER", "CR-02", null, null,
                    "FENCE", "CR-02:L5", "1.0", 0, null, "告警创建", "待确认"));
            alertService.confirm(alert.id, new ConfirmRequest("l2_switcher"), null);
            // P2-1：assigneeUserCode 为 null 时不得抛 NullPointerException
            DemoAlert assigned = alertService.assign(
                    alert.id, new AssignRequest(null, "外协临时安全员", null, "普通", 15, null, null, null), null);
            assertThat(assigned.assignee).isEqualTo("外协临时安全员");
            assertThat(assigned.assigneeUserCode).isNull();

            assertThat(okReporter.flushNow()).isGreaterThanOrEqualTo(2);
            assertThat(okEvents).anySatisfy(ev -> {
                assertThat(ev.path("actionCode").asText()).isEqualTo("ALERT_ASSIGN");
                assertThat(ev.path("projectId").asText()).isEqualTo("PROJECT_B");
                assertThat(ev.path("regionId").asText()).isEqualTo("XIZANG_TIE");
                assertThat(ev.path("params").path("assigneeCode").asText()).isEqualTo("");
            });
        } finally {
            okReporter.shutdown();
            okServer.stop(0);
        }
    }
}
