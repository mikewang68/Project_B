package com.bproject.safety.module.alert.model;

import static org.assertj.core.api.Assertions.assertThat;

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
import com.bproject.safety.module.alert.dto.AlertRequests.TreatmentRequest;
import com.bproject.safety.module.alert.repository.AlertQuery;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.alert.service.AlertChangeNotifier;
import com.bproject.safety.module.alert.service.AlertReviewService;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.interlock.SixLayerInterlock;
import com.bproject.safety.module.interlock.SixLayerMonitorService;
import com.bproject.safety.module.ops.repository.InMemoryOpsEventLogRepository;
import com.bproject.safety.module.ops.service.AuditLogService;
import com.bproject.safety.module.platform.SysTaskEventReporter;
import com.bproject.safety.module.review.TaskReviewService;
import com.bproject.safety.support.demo.DemoAlertNumberGenerator;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoDeviceMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 2026-12-28 公网实盘复测缺陷回归：
 * 1) TaskIdResolver 摆脱 JDK 17 \b Unicode 中文边界截断，确保中英文紧邻与各常见前缀完整提取；
 * 2) DeviceCodeNormalizer 剥离告警 target 展示括号后缀，确保 SYS/DTS/复盘拿到纯设备编码，
 *    同时保留前端告警卡片友好展示文案；
 * 3) 联锁触发/恢复（3 步）+ 告警处置（5 步）8 步 100% 合流同一完整 TaskID 与纯 CRANE-01 设备编码，
 *    以及同日连续建单（L6 关闭后再建 L5）流水号递增、审计哈希链完整。
 */
@DisplayName("TaskID 中文边界防截断、纯设备编码归一化与 8 步闭环合流回归")
class TaskIdResolverAndDeviceCodeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final Clock FIXED_CLOCK = Clock.fixed(
            Instant.parse("2026-12-28T11:54:36.152Z"), ZoneId.of("Asia/Shanghai"));

    @AfterEach
    void cleanup() {
        RequestContextHolder.resetRequestAttributes();
        TaskIdResolver.configureBarePattern(null);
    }

    @Test
    @DisplayName("先复现根因：旧 \\b 正则在 JDK 17 Unicode 词边界语义下截断为 TASK-SCS-JOINT-，新正则完全免疫")
    void reproducesJdk17WordBoundaryTruncationAndVerifiesFix() {
        String prodTimeline = "联锁节点CRANE-01:L6:TASK-SCS-JOINT-20261228状态异常：状态异常";

        // 复现线上 JDK 17 根因（JDK-8282129 修复前 \b 按 Unicode isLetterOrDigit 判定，等效 UNICODE_CHARACTER_CLASS）
        Pattern legacyBuggy = Pattern.compile(
                "\\b((?:TL-GY|WO-|GD-|PSMS-|GY-|TASK-|ORDER-)[A-Za-z0-9_-]{2,64})\\b",
                Pattern.UNICODE_CHARACTER_CLASS);
        Matcher buggyMatcher = legacyBuggy.matcher(prodTimeline);
        assertThat(buggyMatcher.find()).isTrue();
        assertThat(buggyMatcher.group(1)).isEqualTo("TASK-SCS-JOINT-");

        // 验证修复后的 DEFAULT_BARE_PATTERN 在默认与 UNICODE_CHARACTER_CLASS 两种模式下均完整提取
        Pattern fixedDefault = Pattern.compile(TaskIdResolver.DEFAULT_BARE_PATTERN);
        Pattern fixedUnicode = Pattern.compile(TaskIdResolver.DEFAULT_BARE_PATTERN, Pattern.UNICODE_CHARACTER_CLASS);
        for (Pattern pat : List.of(fixedDefault, fixedUnicode)) {
            Matcher m = pat.matcher(prodTimeline);
            assertThat(m.find()).isTrue();
            assertThat(m.group(1)).isEqualTo("TASK-SCS-JOINT-20261228");
        }
        assertThat(TaskIdResolver.parse(prodTimeline)).contains("TASK-SCS-JOINT-20261228");
    }

    @Test
    @DisplayName("TaskIdResolver 兼容中英文紧邻、标点分隔、全部常见工单前缀与 TASK: 显式前缀")
    void parsesAllPrefixesAndChineseAdjacentBoundaries() {
        assertThat(TaskIdResolver.parse("联锁节点CRANE-01:L6:TASK-SCS-JOINT-20261228状态异常：状态异常"))
                .contains("TASK-SCS-JOINT-20261228");
        assertThat(TaskIdResolver.parse("工单TASK-SCS-JOINT-20261228状态异常"))
                .contains("TASK-SCS-JOINT-20261228");
        assertThat(TaskIdResolver.parse("【联调测试】TASK-SCS-JOINT-20261228，完成"))
                .contains("TASK-SCS-JOINT-20261228");
        assertThat(TaskIdResolver.parse("CRANE-01:L5:TASK-SCS20261228:TEST"))
                .contains("TASK-SCS20261228");
        assertThat(TaskIdResolver.parse("钢材卸车工单TL-GY000001进入交接区"))
                .contains("TL-GY000001");
        assertThat(TaskIdResolver.parse("派工WO-20261228-01（门吊）"))
                .contains("WO-20261228-01");
        assertThat(TaskIdResolver.parse("工单号：GD-2026-009。"))
                .contains("GD-2026-009");
        assertThat(TaskIdResolver.parse("工艺单PSMS-8801状态更新"))
                .contains("PSMS-8801");
        assertThat(TaskIdResolver.parse("单据GY-2026-003_A复核通过"))
                .contains("GY-2026-003_A");
        assertThat(TaskIdResolver.parse("指令ORDER-20261228-88已确认"))
                .contains("ORDER-20261228-88");
        assertThat(TaskIdResolver.parse("联锁节点TASK:CUSTOM-20261228状态异常"))
                .contains("CUSTOM-20261228");
        assertThat(TaskIdResolver.parse("TASK:PSMS-8801:STEP-2状态异常"))
                .contains("PSMS-8801");
        // 末尾多余标点连接符不截断核心号也不残留连字符
        assertThat(TaskIdResolver.parse("TASK-SCS-JOINT-20261228-状态说明"))
                .contains("TASK-SCS-JOINT-20261228");

        // 负向用例：嵌套在英文单词中或无工单号时返回空，绝不误判或臆造
        assertThat(TaskIdResolver.parse("MYTASK-20261228")).isEmpty();
        assertThat(TaskIdResolver.parse("foo_TASK-20261228")).isEmpty();
        assertThat(TaskIdResolver.parse("CRANE-01检修联锁状态异常")).isEmpty();
    }

    @Test
    @DisplayName("DeviceCodeNormalizer 干净剥离纯设备编码括号后缀，保留纯编码与中文人员文案")
    void deviceCodeNormalizerStripsDisplaySuffixSafely() {
        assertThat(DeviceCodeNormalizer.normalize("CRANE-01（检修联锁）")).isEqualTo("CRANE-01");
        assertThat(DeviceCodeNormalizer.normalize("CRANE-01(检修联锁)")).isEqualTo("CRANE-01");
        assertThat(DeviceCodeNormalizer.normalize("CRANE-01 （风速联锁）")).isEqualTo("CRANE-01");
        assertThat(DeviceCodeNormalizer.normalize("CR-01（区域安全联锁）")).isEqualTo("CR-01");
        assertThat(DeviceCodeNormalizer.normalize("CAM-01(高清球机)")).isEqualTo("CAM-01");

        // 纯编码原样保留
        assertThat(DeviceCodeNormalizer.normalize("CRANE-01")).isEqualTo("CRANE-01");
        assertThat(DeviceCodeNormalizer.normalize("CR-01")).isEqualTo("CR-01");
        assertThat(DeviceCodeNormalizer.normalize("CAM-01")).isEqualTo("CAM-01");
        assertThat(DeviceCodeNormalizer.normalize("TIP-02")).isEqualTo("TIP-02");

        // 中文人员或复合对象不被误剥离
        assertThat(DeviceCodeNormalizer.normalize("赵磊（P-1003）")).isEqualTo("赵磊（P-1003）");
        assertThat(DeviceCodeNormalizer.normalize("作业人员 P-1042")).isEqualTo("作业人员 P-1042");
        assertThat(DeviceCodeNormalizer.normalize("转运车辆 07 / 翻箱机 02")).isEqualTo("转运车辆 07 / 翻箱机 02");
        assertThat(DeviceCodeNormalizer.normalize(null)).isNull();
        assertThat(DeviceCodeNormalizer.normalize("   ")).isNull();
    }

    @Test
    @DisplayName("8 步实盘闭环（3 条联锁监视 + 5 条告警处置）100% 合流同一 TaskID 且 deviceCode 恒为纯 CRANE-01，同日二次建单流水号递增")
    void fullEightStepFlowConvergesTaskIdAndPureDeviceCodeAndSupportsSecondSameDayAlert() throws Exception {
        CopyOnWriteArrayList<JsonNode> sysEvents = new CopyOnWriteArrayList<>();
        HttpServer sysServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sysServer.createContext("/api/v1/sys/logs/task-events", ex -> {
            JsonNode root = MAPPER.readTree(ex.getRequestBody().readAllBytes());
            for (JsonNode ev : root.path("events")) {
                sysEvents.add(ev);
            }
            byte[] ok = "{\"code\":0,\"data\":{\"inserted\":1}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
        });
        sysServer.start();

        SysTaskEventReporter reporter = new SysTaskEventReporter(
                true, "http://127.0.0.1:" + sysServer.getAddress().getPort(),
                SysTaskEventReporter.DEFAULT_ENDPOINT, "test-sys-token", "", "SCS",
                1500, 200, 50, 60_000, 1, MAPPER, FIXED_CLOCK);
        try {
            InMemoryAlertRepository alertRepo = new InMemoryAlertRepository(FIXED_CLOCK);
            DemoUserProperties demoUser = new DemoUserProperties("USR-001", "李娜", "安全员", "安全组", "白班", true);
            DemoMasterData masterData = new DemoMasterData();
            AlertService alertService = new AlertService(
                    alertRepo, new IdempotencyService(null, 600), demoUser, masterData, FIXED_CLOCK,
                    AlertChangeNotifier.NOOP, new DemoAlertNumberGenerator(alertRepo, FIXED_CLOCK));
            ReflectionTestUtils.setField(alertService, "taskEventReporter", reporter);

            DomainLivePublisher livePub = new DomainLivePublisher(
                    new WebSocketSessionRegistry(), MAPPER, FIXED_CLOCK, new LiveEventGate());
            SixLayerMonitorService monitor = new SixLayerMonitorService(
                    FIXED_CLOCK, alertService, new InMemoryOpsEventLogRepository(), livePub,
                    new InMemoryCollisionRepository(new DemoDeviceMasterData(masterData)), 30L);
            ReflectionTestUtils.setField(monitor, "taskEventReporter", reporter);

            AuditLogService auditLogService = new AuditLogService(MAPPER, null, null, "test");
            AlertReviewService alertReviewService = new AlertReviewService(alertRepo, emptyProvider());
            TaskReviewService taskReviewService = new TaskReviewService(
                    alertRepo, auditLogService, alertReviewService,
                    emptyProvider(), emptyProvider(), emptyProvider(), emptyProvider(), FIXED_CLOCK);

            // Step 1-3：模拟公网实测 L6_MAINTENANCE 触发 -> 恢复（detail 不重复工单号也能从 nodeCode 继承）-> 离线收口
            String nodeCode1 = "CRANE-01:L6:TASK-SCS-JOINT-20261228";
            monitor.apply(List.of(new SixLayerMonitorService.NodeReport(
                    nodeCode1, "CRANE-01", SixLayerInterlock.L6, SixLayerInterlock.FAULT, false,
                    "【联调测试】TASK-SCS-JOINT-20261228 六层联锁业务监视告警触发", "user-report", null)), "user-report");
            monitor.apply(List.of(new SixLayerMonitorService.NodeReport(
                    nodeCode1, "CRANE-01", SixLayerInterlock.L6, SixLayerInterlock.ACTIVE, false,
                    "联锁节点已恢复正常", "user-report", null)), "user-report");
            monitor.apply(List.of(new SixLayerMonitorService.NodeReport(
                    nodeCode1, "CRANE-01", SixLayerInterlock.L6, SixLayerInterlock.OFFLINE, false,
                    "【联调测试】虚拟节点离线收口", "user-report", null)), "user-report");

            DemoAlert alert1 = alertRepo.findOpenByDedupKey("COLLISION:CRANE-01:INTERLOCK:L6_MAINTENANCE").orElseThrow();
            assertThat(alert1.id).isEqualTo("ALM-20261228-001");
            // 前端卡片友好展示文案不受破坏
            assertThat(alert1.target).isEqualTo("CRANE-01（检修联锁）");
            // 告警详情 taskId 完整不截断
            assertThat(alert1.getTaskId()).isEqualTo("TASK-SCS-JOINT-20261228");
            // 按纯设备编码过滤也能查到该告警
            assertThat(alertRepo.filter(AlertQuery.fromParameters(Map.of("deviceCode", "CRANE-01"), 1, 20)))
                    .extracting(a -> a.id).contains("ALM-20261228-001");

            // Step 4-8：绑定单租户安全管理员执行完整 5 步处置闭环
            bindScopedUser("u-scs-admin", "leiwen_scs_admin", "L3_SUBSYSTEM", "PROJECT_B", "SHEN_TIE");
            alertService.confirm(alert1.id, new ConfirmRequest("leiwen_scs_admin"), null);
            alertService.assign(alert1.id, new AssignRequest("USR-001", "李娜", null, "紧急", 15, null, null, null), null);
            alertService.start(alert1.id, new StartRequest("leiwen_scs_admin", null), null);
            alertService.treatment(alert1.id, new TreatmentRequest(
                    List.of("【联调测试】核查检修联锁状态"), "【联调测试】已确认恢复", null, null, null, null), null);
            DemoAlert closed1 = alertService.review(alert1.id, new ReviewRequest("leiwen_scs_admin", null, "【联调测试】复核归档", null), null);
            assertThat(closed1.statusCode).isEqualTo(AlertStatuses.CLOSED);
            assertThat(closed1.getTaskId()).isEqualTo("TASK-SCS-JOINT-20261228");

            // 刷出 SYS 事件：3 条联锁监视 + 5 条告警处置 = 8 条，全部合流同一 TaskID 且 deviceCode 均为纯 CRANE-01
            assertThat(reporter.flushNow()).isEqualTo(8);
            assertThat(sysEvents).hasSize(8);
            assertThat(sysEvents).extracting(ev -> ev.path("actionCode").asText()).containsExactly(
                    "INTERLOCK_ABNORMAL_TRIGGERED",
                    "INTERLOCK_NODE_RECOVERED",
                    "INTERLOCK_ABNORMAL_TRIGGERED",
                    "ALERT_CONFIRM",
                    "ALERT_ASSIGN",
                    "ALERT_START",
                    "ALERT_TREATMENT",
                    "INTERLOCK_MANUAL_CONFIRM");
            assertThat(sysEvents).allSatisfy(ev -> {
                assertThat(ev.path("taskId").asText()).isEqualTo("TASK-SCS-JOINT-20261228");
                assertThat(ev.path("deviceCode").asText()).isEqualTo("CRANE-01");
            });

            // 核验告警复盘包与 TaskID 复盘视图均输出纯设备编码 CRANE-01
            var reviewPack = alertReviewService.review(alert1.id);
            assertThat(reviewPack.deviceCode()).isEqualTo("CRANE-01");

            RequestContextHolder.resetRequestAttributes();
            var timeline = taskReviewService.timeline("TASK-SCS-JOINT-20261228", null, null, null, false);
            assertThat(timeline.alerts()).hasSize(1);
            assertThat(timeline.alerts().get(0).alertId()).isEqualTo("ALM-20261228-001");
            assertThat(timeline.alerts().get(0).deviceCode()).isEqualTo("CRANE-01");

            // 同日第二笔联锁告警（L5_WIND）：验证不报异常、流水号递增至 ALM-20261228-002、TaskID 与纯设备编码正确
            monitor.apply(List.of(new SixLayerMonitorService.NodeReport(
                    "CRANE-01:L5:TASK-SCS20261228:TEST", "CRANE-01", SixLayerInterlock.L5, SixLayerInterlock.FAULT, false,
                    "【联调测试】同日第二笔风速联锁异常", "user-report", null)), "user-report");
            DemoAlert alert2 = alertRepo.findOpenByDedupKey("COLLISION:CRANE-01:INTERLOCK:L5_WIND").orElseThrow();
            assertThat(alert2.id).isEqualTo("ALM-20261228-002");
            assertThat(alert2.target).isEqualTo("CRANE-01（风速联锁）");
            assertThat(alert2.getTaskId()).isEqualTo("TASK-SCS20261228");

            // 验证审计哈希链完整
            auditLogService.appendBusinessAudit("USER", "leiwen_scs_admin", "L3_SUBSYSTEM",
                    "CREATE_OR_ACTION", "INTERLOCK_NODE", "CRANE-01:L6:TASK-SCS-JOINT-20261228",
                    "CRANE-01", "req-1", "trace-1", Map.of("task_id", "TASK-SCS-JOINT-20261228"));
            auditLogService.appendBusinessAudit("USER", "leiwen_scs_admin", "L3_SUBSYSTEM",
                    "CREATE_OR_ACTION", "INTERLOCK_NODE", "CRANE-01:L5:TASK-SCS20261228:TEST",
                    "CRANE-01", "req-2", "trace-2", Map.of("task_id", "TASK-SCS20261228"));
            var integrity = auditLogService.verifyIntegrity();
            assertThat(integrity.valid()).isTrue();
            assertThat(integrity.checkedCount()).isEqualTo(2);
        } finally {
            reporter.shutdown();
            sysServer.stop(0);
        }
    }

    private static void bindScopedUser(String userId, String username, String adminLevel,
                                       String projectId, String regionId) {
        ScopeTriple triple = new ScopeTriple(projectId, regionId, "SCS");
        var filter = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(triple));
        UserContext ctx = new UserContext(
                2, userId, username, userId, username, adminLevel, false, "SCS",
                projectId, regionId, "SCS", ScopeSql.Mode.SCOPED, List.of(triple), List.of(triple),
                Set.of("ADMIN"), Set.of("SCS:alarms", "SCS:operations"),
                Map.of("SCS:alarms", Set.of("VIEW", "CONFIRM", "EDIT"),
                        "SCS:operations", Set.of("VIEW", "CONFIRM", "EXECUTE")),
                Set.of(), "v1", filter.my_info(), filter.my_project_zone_info(),
                filter.my_info_template(), filter.my_project_zone_info_template(), filter.scope_params());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/alerts/confirm");
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    private static <T> ObjectProvider<T> emptyProvider() {
        return new ObjectProvider<>() {
            @Override public T getObject() { throw new UnsupportedOperationException(); }
            @Override public T getObject(Object... args) { throw new UnsupportedOperationException(); }
            @Override public T getIfAvailable() { return null; }
            @Override public T getIfUnique() { return null; }
            @Override public java.util.stream.Stream<T> stream() { return java.util.stream.Stream.empty(); }
            @Override public java.util.stream.Stream<T> orderedStream() { return java.util.stream.Stream.empty(); }
        };
    }
}
