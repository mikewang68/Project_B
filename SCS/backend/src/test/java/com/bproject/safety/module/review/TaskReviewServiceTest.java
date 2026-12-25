package com.bproject.safety.module.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.TimelineEvent;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.ops.service.AuditLogService;
import com.bproject.safety.module.psms.PsmsActiveOrderService;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RawTimelineRow;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.WorkOrderTimelineView;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.security.enabled=false",
        "app.demo.seed-enabled=false"
})
@DisplayName("TaskID 主线复盘：多源升序、无 taskId 兼容、PSMS 降级不 500、审计按 taskId 过滤、权限映射")
class TaskReviewServiceTest {

    @Autowired private MockMvc mvc;
    @Autowired private AuditLogService auditLogService;
    @Autowired private AlertRepository alertRepository;
    @Autowired private ObjectMapper mapper;
    @Autowired private com.bproject.safety.module.alert.service.AlertReviewService alertReviewService;

    private static final String TASK = "TL-GY000101";

    @BeforeEach
    void reset() {
        auditLogService.clearMemoryForTest();
        if (alertRepository instanceof InMemoryAlertRepository mem) {
            mem.clearDemoData();
        }
    }

    private DemoAlert seedAlert(String id, String dedupKey, String title, String at) {
        DemoAlert alert = new DemoAlert();
        alert.id = id;
        alert.title = title;
        alert.dedupKey = dedupKey;
        alert.riskCode = "SEVERE";
        alert.statusCode = "PENDING_CONFIRM";
        alert.eventType = "联锁中断";
        alert.area = "龙门吊作业区";
        alert.target = "CRANE-01";
        alert.source = "安全联锁";
        alert.occurredAt = OffsetDateTime.parse(at);
        alert.timeline = List.of(TimelineEvent.done("10:00:00", OffsetDateTime.parse(at), "系统生成告警"));
        return alertRepository.save(alert);
    }

    @Test
    @DisplayName("多源事件按时间升序、同刻按 seq 稳定排序，且只读标记与汇总正确")
    void multiSourceAscendingAndStableSort() {
        seedAlert("ALM-T1", "TASK:" + TASK + ":TEST", "联锁中断", "2026-12-22T08:36:00+08:00");
        seedAlert("ALM-OTHER", "PERSON:P1:FENCE-1", "无关告警", "2026-12-22T08:30:00+08:00");
        auditLogService.appendBusinessAudit("USER", "zhangsan", "OPERATOR", "CONFIRM", "ALERT", "ALM-T1",
                "CRANE-01", "req-1", null, Map.of("summary", "确认告警", "task_id", TASK));

        var timeline = new TaskReviewService(alertRepository, auditLogService, alertReviewService, emptyProvider(),
                emptyProvider(), emptyProvider(), emptyProvider(), Clock.systemDefaultZone()).timeline(TASK,
                null, null, null, false);

        assertThat(timeline.readonly()).isTrue();
        assertThat(timeline.taskId()).isEqualTo(TASK);
        assertThat(timeline.alerts()).hasSize(1);
        assertThat(timeline.alerts().get(0).alertId()).isEqualTo("ALM-T1");
        assertThat(timeline.summary().alertCount()).isEqualTo(1);
        assertThat(timeline.timeline()).isNotEmpty();
        assertThat(timeline.timeline()).allSatisfy(item ->
                assertThat(item.category()).isIn("TASK", "PERMIT", "ALERT", "OPERATION", "AUDIT", "EXTERNAL"));
        for (int i = 1; i < timeline.timeline().size(); i++) {
            var prev = timeline.timeline().get(i - 1);
            var cur = timeline.timeline().get(i);
            OffsetDateTime a = OffsetDateTime.parse(prev.at());
            OffsetDateTime b = OffsetDateTime.parse(cur.at());
            assertThat(a.isAfter(b)).as("必须按时间升序").isFalse();
            if (a.equals(b)) {
                assertThat(cur.seq()).as("同刻按 seq 稳定排序").isGreaterThan(prev.seq());
            }
        }
    }

    @Test
    @DisplayName("未关联工单号的告警不进入复盘；无任何数据时返回空时间轴而非报错")
    void alertsWithoutTaskIdAreExcludedAndEmptyResultIsOk() {
        seedAlert("ALM-NOTASK", "PERSON:P1:FENCE-1", "人员越界", "2026-12-22T08:30:00+08:00");
        var service = new TaskReviewService(alertRepository, auditLogService, alertReviewService, emptyProvider(),
                emptyProvider(), emptyProvider(), emptyProvider(), Clock.systemDefaultZone());
        var timeline = service.timeline(TASK, null, null, null, false);
        assertThat(timeline.alerts()).isEmpty();
        assertThat(timeline.timeline()).isEmpty();
        assertThat(timeline.summary().eventCount()).isZero();
        assertThat(timeline.summary().startAt()).isNull();
    }

    @Test
    @DisplayName("PSMS 外部时间轴抛异常时优雅降级为本地数据并写 warnings，绝不 500")
    void externalFailureDegradesGracefully() throws Exception {
        seedAlert("ALM-T2", "TASK:" + TASK + ":TEST", "联锁中断", "2026-12-22T08:36:00+08:00");
        PsmsActiveOrderService failing = new PsmsActiveOrderService(null, null, null, null, null) {
            @Override
            public WorkOrderTimelineView queryTimeline(String taskId) {
                throw new IllegalStateException("模拟工艺侧断连");
            }
        };
        var service = new TaskReviewService(alertRepository, auditLogService, alertReviewService,
                providerOf(failing), emptyProvider(), emptyProvider(), emptyProvider(),
                Clock.systemDefaultZone());
        var timeline = service.timeline(TASK, null, null, null, true);
        assertThat(timeline.alerts()).hasSize(1);
        assertThat(timeline.warnings()).anyMatch(w -> w.contains("降级"));

        mvc.perform(get("/api/v1/review/tasks/{taskId}/timeline", TASK))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.readonly").value(true))
                .andExpect(jsonPath("$.taskId").value(TASK))
                .andExpect(jsonPath("$.timeline").isArray());
    }

    @Test
    @DisplayName("外部工序事件合并进时间轴（EXTERNAL 分类）")
    void externalEventsMerged() {
        PsmsActiveOrderService connected = new PsmsActiveOrderService(null, null, null, null, null) {
            @Override
            public WorkOrderTimelineView queryTimeline(String taskId) {
                return new WorkOrderTimelineView(taskId, "CONNECTED", "已获取工艺工序时间轴", 47L,
                        "2026-12-22T08:40:00+08:00", false, List.of(
                        new RawTimelineRow(taskId, 7, "工序组织", "卸车", "区域清场", "CMD-101",
                                "2026-12-22T08:35:00+08:00", "2026-12-22T08:35:01+08:00", "P01", null)));
            }
        };
        var service = new TaskReviewService(alertRepository, auditLogService, alertReviewService, providerOf(connected),
                emptyProvider(), emptyProvider(), emptyProvider(), Clock.systemDefaultZone());
        var timeline = service.timeline(TASK, null, null, null, true);
        assertThat(timeline.timeline()).anyMatch(i -> "EXTERNAL".equals(i.category())
                && "CMD-101".equals(i.refId()));
        assertThat(timeline.warnings()).isEmpty();
    }

    @Test
    @DisplayName("审计查询与 CSV 导出按 taskId 过滤，CSV 含 task_id 列与 UTF-8 BOM")
    void auditQueryAndCsvFilterByTaskId() {
        auditLogService.appendBusinessAudit("USER", "zhangsan", "OPERATOR", "CONFIRM", "ALERT", "ALM-T1",
                "CRANE-01", "req-1", null, Map.of("summary", "确认告警", "task_id", TASK));
        auditLogService.appendBusinessAudit("USER", "lisi", "OPERATOR", "CONFIRM", "ALERT", "ALM-OTHER",
                "CRANE-02", "req-2", null, Map.of("summary", "无关告警"));

        var byTask = auditLogService.query(null, null, null, null, TASK, null, null, 1, 20);
        assertThat(byTask.total()).isEqualTo(1);
        assertThat(byTask.list().get(0).taskId()).isEqualTo(TASK);

        byte[] csv = auditLogService.exportCsv(null, null, null, null, TASK, null, null);
        String text = new String(csv, StandardCharsets.UTF_8);
        assertThat(csv[0]).isEqualTo((byte) 0xEF);
        assertThat(text).contains("工单号");
        assertThat(text).contains(TASK);
        assertThat(text).doesNotContain("ALM-OTHER");
    }

    @Test
    @DisplayName("复盘接口权限映射到已登记的 safety:module:alert:view；非法工单号 400")
    void permissionMappingAndValidation() throws Exception {
        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("GET",
                "/api/v1/review/tasks/" + TASK + "/timeline")).isEqualTo("safety:module:alert:view");
        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("GET",
                "/api/v1/review/tasks/" + TASK + "/review-pack")).isEqualTo("safety:module:alert:view");

        mvc.perform(get("/api/v1/review/tasks/{taskId}/timeline", "bad id!"))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/v1/review/tasks/{taskId}/timeline", TASK)
                        .param("from", "2026-12-23T00:00:00+08:00")
                        .param("to", "2026-12-22T00:00:00+08:00"))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/v1/review/tasks/{taskId}/review-pack", TASK))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.readonly").value(true))
                .andExpect(jsonPath("$.task.taskId").value(TASK))
                .andExpect(jsonPath("$.alerts").isArray())
                .andExpect(jsonPath("$.videoIndex").isArray());
    }

    @Test
    @DisplayName("P1-14 / HC-09 TaskIdResolver 修复 JSON 引号边界、忽略空白值、支持通用工单前缀")
    void taskIdResolverHandlesJsonQuotesBlanksAndGenericPrefixes() {
        assertThat(com.bproject.safety.module.alert.model.TaskIdResolver.parse("{\"detail\":\"处理 TASK:GD-2026-009\"}"))
                .contains("GD-2026-009");
        assertThat(com.bproject.safety.module.alert.model.TaskIdResolver.parse("TASK:PSMS-8801:STEP-2, 完成"))
                .contains("PSMS-8801");
        assertThat(com.bproject.safety.module.alert.model.TaskIdResolver.parseFromJsonText("{\"task_id\":\"   \",\"summary\":\"PSMS-8801\"}"))
                .contains("PSMS-8801");
        assertThat(com.bproject.safety.module.alert.model.TaskIdResolver.parseFromJsonText("{\"task_id\":\"   \"}"))
                .isEmpty();
    }

    @Test
    @DisplayName("P1-14 / P1-15 reviewPack 保留 taskSummary、跨租户隔离 PSMS 台账、运维菜单角色允许访问只读复盘接口")
    void reviewPackPreservesTaskSummaryAndPsmsScopeIsolationAndOpsPermits() {
        PsmsActiveOrderService connected = new PsmsActiveOrderService(null, null, null, null, null) {
            @Override
            public WorkOrderTimelineView queryTimeline(String taskId) {
                return new WorkOrderTimelineView(taskId, "CONNECTED", "已连接", 47L,
                        "2026-12-22T08:40:00+08:00", false, List.of(
                        new RawTimelineRow(taskId, 1, "工序", "卸车", "节点1", "CMD-1",
                                "2026-12-22T08:35:00+08:00", "2026-12-22T08:35:01+08:00", "P01", null)));
            }
        };
        var psmsProps = new com.bproject.safety.module.psms.PsmsIntegrationProperties();
        psmsProps.setProjectId("PROJECT_B");
        psmsProps.setRegionId("SHEN_TIE");
        var service = new TaskReviewService(alertRepository, auditLogService, alertReviewService,
                providerOf(connected), emptyProvider(), emptyProvider(), emptyProvider(), providerOf(psmsProps),
                Clock.systemDefaultZone(), 500, 2000, 2000, 200, 10, null);

        // 1) 无受限作用域下 reviewPack.task 包含 externalConnectionStatus / externalLedgerRevision 等 taskSummary 字段
        var pack = service.reviewPack(TASK, null, null, null, true);
        assertThat(pack.task()).containsEntry("externalConnectionStatus", "CONNECTED");
        assertThat(pack.task()).containsEntry("externalLedgerRevision", 47L);
        assertThat(pack.task()).containsEntry("externalEventCount", 1);

        // 2) 切换到 PROJECT_C / SITE_C1 租户：不得拉取 PROJECT_B 的 PSMS 外部工单时间轴
        var scopeC = new com.bproject.iam.context.ScopeTriple("PROJECT_C", "SITE_C1", "SCS");
        var fC = com.bproject.iam.context.ScopeSql.build(com.bproject.iam.context.ScopeSql.Mode.SCOPED, List.of(scopeC));
        var ctxC = new com.bproject.iam.context.UserContext(
                2, "u-c", "u-c", "u-c", "u-c", "L4_OPERATOR", false, "SCS",
                "PROJECT_C", "SITE_C1", "SCS", com.bproject.iam.context.ScopeSql.Mode.SCOPED,
                List.of(scopeC), List.of(scopeC), java.util.Set.of("OPERATOR"), java.util.Set.of(),
                Map.of("SCS:operations", java.util.Set.of("VIEW")), java.util.Set.of(), "v1",
                fC.my_info(), fC.my_project_zone_info(), fC.my_info_template(), fC.my_project_zone_info_template(), fC.scope_params());
        var req = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/review/tasks/" + TASK + "/timeline");
        com.bproject.safety.config.ScsCentralScope.bind(req, ctxC);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(req));
        try {
            var timelineC = service.timeline(TASK, null, null, null, true);
            assertThat(timelineC.timeline()).noneMatch(i -> "EXTERNAL".equals(i.category()));
            assertThat(timelineC.warnings()).anyMatch(w -> w.contains("跨租户"));

            // P1-15：中央范围同时放通 SCS:operations 与 SCS:alarms 查看任务复盘接口
            assertThat(com.bproject.safety.config.ScsCentralScope.permits(ctxC, "GET",
                    "/api/v1/review/tasks/" + TASK + "/timeline")).isTrue();
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> org.springframework.beans.factory.ObjectProvider<T> emptyProvider() {
        return new org.springframework.beans.factory.ObjectProvider<>() {
            @Override public T getObject() { throw new UnsupportedOperationException(); }
            @Override public T getObject(Object... args) { throw new UnsupportedOperationException(); }
            @Override public T getIfAvailable() { return null; }
            @Override public T getIfUnique() { return null; }
        };
    }

    private static <T> org.springframework.beans.factory.ObjectProvider<T> providerOf(T value) {
        return new org.springframework.beans.factory.ObjectProvider<>() {
            @Override public T getObject() { return value; }
            @Override public T getObject(Object... args) { return value; }
            @Override public T getIfAvailable() { return value; }
            @Override public T getIfUnique() { return value; }
        };
    }
}
