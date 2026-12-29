package com.bproject.safety.module.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.module.ops.service.AuditLogService;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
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
@DisplayName("审计日志按人/设备/时段检索与哈希链核验")
class AuditLogServiceIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private AuditLogService service;
    @Autowired private com.bproject.safety.module.collision.repository.CollisionRepository collisionRepository;
    @Autowired private com.bproject.safety.module.alert.service.AlertService alertService;
    @Autowired private com.bproject.safety.module.alert.repository.AlertRepository alertRepository;

    @BeforeEach
    void reset() {
        com.bproject.safety.config.ScsRequestActor.clear();
        service.clearMemoryForTest();
        if (collisionRepository instanceof com.bproject.safety.module.collision.repository.InMemoryCollisionRepository mem) {
            mem.resetDemoData();
        }
    }

    @Test
    @DisplayName("业务写操作经拦截器自动写入哈希链审计，可按操作人/设备/时间段筛选")
    void businessWriteLoggedAndFilterable() throws Exception {
        mvc.perform(post("/api/v1/collision/devices/VEH-07/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"待机\"}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/ops/audit-logs").param("device", "VEH-07"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list[0].actionCode").exists());

        java.time.OffsetDateTime now = java.time.OffsetDateTime.now(java.time.ZoneId.of("Asia/Shanghai"));
        var result = service.query("anonymous-dev", "VEH-07", null, "BUSINESS",
                now.minusMinutes(5).toString(), now.plusMinutes(5).toString(), 1, 20);
        assertThat(result.list()).isNotEmpty();
        assertThat(result.list().get(0).deviceCode()).isEqualTo("VEH-07");

        var future = service.query(null, null, null, "BUSINESS",
                now.plusYears(10).toString(), now.plusYears(10).plusDays(1).toString(), 1, 20);
        assertThat(future.total()).isZero();
    }

    @Test
    @DisplayName("哈希链完整性：正常链校验通过；篡改记录后检出异常")
    void integrityVerificationDetectsTamper() {
        service.appendBusinessAudit("USER", "wangjianguo", "OPERATOR", "CONFIRM", "ALERT", "ALM-1", null, "r1", "t1",
                java.util.Map.of("summary", "confirm alert"));
        service.appendBusinessAudit("USER", "lina", "OPERATOR", "CLOSE", "ALERT", "ALM-1", null, "r2", "t2",
                java.util.Map.of("summary", "close alert"));

        var ok = service.verifyIntegrity();
        assertThat(ok.valid()).isTrue();
        assertThat(ok.checkedCount()).isEqualTo(2);

        service.corruptMemoryEntryActionForTest(1, "TAMPERED_ACTION");
        var bad = service.verifyIntegrity();
        assertThat(bad.valid()).isFalse();
        assertThat(bad.firstBrokenId()).isNotNull();
    }

    @Test
    @DisplayName("CSV 导出带 UTF-8 BOM、防公式注入，且导出行为本身写入审计留痕")
    void csvExportWritesBomAndSelfAudit() {
        service.appendBusinessAudit("USER", "=HYPERLINK", "OPERATOR", "CONFIRM", "ALERT", "ALM-2", "CRANE-01", "r1", null,
                java.util.Map.of("summary", "export test"));

        byte[] csvBytes = service.exportCsv(null, "CRANE-01", null, null, null, null);
        String csv = new String(csvBytes, StandardCharsets.UTF_8);
        assertThat(csv).startsWith("\uFEFF");
        assertThat(csv).contains("操作人");
        String dq = String.valueOf((char) 34);
        assertThat(csv).contains(dq + "'=HYPERLINK");

        var selfAudit = service.query(null, null, "AUDIT_LOG_EXPORT", "BUSINESS", null, null, 1, 20);
        assertThat(selfAudit.list()).hasSize(1);
    }

    @Test
    @DisplayName("HTTP 导出接口返回附件头；权限码映射为 ops:view / ops:export")
    void httpExportHeadersAndPermissions() throws Exception {
        mvc.perform(get("/api/v1/ops/audit-logs/export"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Content-Disposition", org.hamcrest.Matchers.containsString("audit-logs.csv")));

        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("GET", "/api/v1/ops/audit-logs"))
                .isEqualTo("safety:module:ops:view");
        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("GET", "/api/v1/ops/audit-logs/export"))
                .isEqualTo("safety:module:ops:export");
        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("GET", "/api/v1/ops/audit-logs/integrity"))
                .isEqualTo("safety:module:ops:view");
    }

    @Test
    @DisplayName("P1-01 混合时区（UTC Z 与 +08:00）按 Instant 真实时间倒序排列，不错乱 8 小时")
    void mixedTimezoneRecordsSortedByInstantNotLexicographicOrder() {
        // 先写一条更早的 OPS 事件（+08:00 字符串小时位大于 UTC 小时位），再写一条更新的业务审计（UTC Z）
        java.time.OffsetDateTime earlierShanghai = java.time.OffsetDateTime.now(java.time.ZoneId.of("Asia/Shanghai")).minusSeconds(10);
        service.appendMemoryOpsForTest("ops-tz-1", earlierShanghai.toString(), "CRANE-01", "EDGE_HEARTBEAT", "较早的+08:00运维日志");
        service.appendBusinessAudit("USER", "tester", "OPERATOR", "CONFIRM", "ALERT", "ALM-TZ-1", "CRANE-01",
                "req-tz", "trace-tz", java.util.Map.of("summary", "更新的UTC业务审计"));

        var res = service.query(null, "CRANE-01", null, null, null, null, 1, 20);
        assertThat(res.list()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(res.list().get(0).origin()).isEqualTo("BUSINESS");
        assertThat(res.list().get(1).origin()).isEqualTo("OPS");
    }

    @Test
    @DisplayName("P1-03 / HC-16 内存淘汰后锚定哈希不误报断链并显式标记 truncated=true；Environment 正确识别 server profile")
    void memoryEvictionPreservesHashChainAndEnvironmentDetectsServerProfile() {
        var env = new org.springframework.mock.env.MockEnvironment();
        env.setActiveProfiles("test");
        var bounded = new AuditLogService(new com.fasterxml.jackson.databind.ObjectMapper(),
                null, null, env, 5000, 50000, 10000, 5000, 10);
        for (int i = 1; i <= 15; i++) {
            bounded.appendBusinessAudit("USER", "u-" + i, "OPERATOR", "CONFIRM", "ALERT", "ALM-" + i,
                    null, "r-" + i, null, java.util.Map.of("summary", "entry " + i));
        }
        var report = bounded.verifyIntegrity();
        assertThat(report.valid()).isTrue();
        assertThat(report.checkedCount()).isEqualTo(10);
        assertThat(report.truncated()).isTrue();
        assertThat(report.detail()).contains("截断");

        var serverEnv = new org.springframework.mock.env.MockEnvironment();
        serverEnv.setActiveProfiles("prod", "server");
        var serverAware = new AuditLogService(new com.fasterxml.jackson.databind.ObjectMapper(),
                null, null, serverEnv, 5000, 50000, 10000, 5000, 100);
        assertThat(org.springframework.test.util.ReflectionTestUtils.getField(serverAware, "serverMode")).isEqualTo(true);
    }

    @Test
    @DisplayName("HC-08 / P1-18 AuditWriteInterceptor 覆盖 BS/CR/BC/EQ/RTG 及结构化设备路由并跳过只读推理 POST")
    void auditWriteInterceptorExtractsExtendedDevicesAndSkipsReadOnlyInfer() {
        var interceptor = new com.bproject.safety.module.ops.service.AuditWriteInterceptor(service);
        assertThat((String) org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.bproject.safety.module.ops.service.AuditWriteInterceptor.class, "extractDevice", "/api/v1/alerts/BS-01/confirm"))
                .isEqualTo("BS-01");
        assertThat((String) org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.bproject.safety.module.ops.service.AuditWriteInterceptor.class, "extractDevice", "/api/v1/alerts/CR-02/confirm"))
                .isEqualTo("CR-02");
        assertThat((String) org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.bproject.safety.module.ops.service.AuditWriteInterceptor.class, "extractDevice", "/api/v1/alerts/BC-07/confirm"))
                .isEqualTo("BC-07");
        assertThat((String) org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.bproject.safety.module.ops.service.AuditWriteInterceptor.class, "extractDevice", "/api/v1/alerts/EQ-108/confirm"))
                .isEqualTo("EQ-108");
        assertThat((String) org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.bproject.safety.module.ops.service.AuditWriteInterceptor.class, "extractDevice", "/api/v1/collision/devices/CUSTOM_DEV_9/status"))
                .isEqualTo("CUSTOM_DEV_9");

        // 只读推理 POST /api/v1/ai/models/infer 不得写入业务写操作审计
        var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/v1/ai/models/infer");
        var resp = new org.springframework.mock.web.MockHttpServletResponse();
        resp.setStatus(200);
        int before = service.query(null, null, null, "BUSINESS", null, null, 1, 50).total();
        interceptor.afterCompletion(req, resp, new Object(), null);
        assertThat(service.query(null, null, null, "BUSINESS", null, null, 1, 50).total()).isEqualTo(before);
    }

    @Test
    @DisplayName("P3-1 CSV 导出内容协商：强传 Accept: application/json 或 application/xml 返回标准 406；text/csv 或缺省 Accept 正常返 200")
    void exportEndpointsReturn406OnUnacceptableMediaTypeAnd200OnCsv() throws Exception {
        for (String endpoint : new String[]{"/api/v1/ops/audit-logs/export", "/api/v1/alerts/export"}) {
            mvc.perform(get(endpoint).accept(MediaType.APPLICATION_JSON))
                    .andExpect(status().isNotAcceptable())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                            .contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"))
                    .andExpect(jsonPath("$.details.supportedMediaTypes[0]").value(org.hamcrest.Matchers.containsString("text/csv")));

            mvc.perform(get(endpoint).accept(MediaType.APPLICATION_XML))
                    .andExpect(status().isNotAcceptable())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                            .contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));

            mvc.perform(get(endpoint).header("Accept", "text/csv, */*"))
                    .andExpect(status().isOk());

            mvc.perform(get(endpoint))
                    .andExpect(status().isOk());
        }
    }

    @Test
    @DisplayName("P3-2 告警确认/派单/接单/处置/复核写 audit_event 自动冗余 task_id，按单号查 integrity 精确命中且兼容既有无 task_id 历史链")
    void alertLifecycleWritesTaskIdToBusinessAuditAndAlignsIntegrityCheck() throws Exception {
        // 模拟历史已落库且不含 task_id 的既有审计行（必须保持全链兼容）
        service.appendBusinessAudit("USER", "legacy-auditor", "ADMIN", "UPDATE", "RULE", "RULE-LEGACY-1",
                null, "legacy-req", "legacy-trace", java.util.Map.of("summary", "历史存量规则变更"));

        // 构造关联完整 TaskID（紧邻中文，验证 TaskIdResolver 无截断）的联锁告警
        var created = alertService.createRiskAlert(new com.bproject.safety.module.alert.service.AlertService.NewRiskAlert(
                "联锁监视",
                "COLLISION:CRANE-01:INTERLOCK:L6_MAINTENANCE",
                "CRANE-01检修联锁异常TASK-SCS-JOINT-20261229A状态异常",
                "六层联锁节点异常",
                com.bproject.safety.module.alert.model.RiskLevels.URGENT,
                "龙门吊作业区",
                "CRANE-01（检修联锁）",
                null, null,
                com.bproject.safety.module.alert.model.DecisionSources.FENCE,
                null, "5.6", 0, null,
                "联锁节点 CRANE-01:L6:TASK-SCS-JOINT-20261229A 状态异常",
                "需人工确认闭环"));
        String alertId = created.id;

        mvc.perform(post("/api/v1/alerts/{id}/confirm", alertId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"operator\":\"安全主管\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/alerts/{id}/assign", alertId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"assigneeId\":\"USR-001\",\"priority\":\"高\",\"limitMin\":15}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/alerts/{id}/start", alertId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"handler\":\"李娜\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/alerts/{id}/treatment", alertId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"measures\":[\"现场核查联锁状态\"],\"result\":\"风险已解除\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/alerts/{id}/review", alertId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewer\":\"安全主管\",\"note\":\"核查通过\"}"))
                .andExpect(status().isOk());

        // 1. 全链校验：历史无 task_id 行 + 5 条新业务审计行（共 6 条）全部 valid=true
        mvc.perform(get("/api/v1/ops/audit-logs/integrity"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.checkedCount").value(6));

        // 2. 按完整单号核验：精确命中 5 条告警生命周期业务审计，valid=true
        mvc.perform(get("/api/v1/ops/audit-logs/integrity").param("taskId", "TASK-SCS-JOINT-20261229A"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.checkedCount").value(5))
                .andExpect(jsonPath("$.taskId").value("TASK-SCS-JOINT-20261229A"));

        // 3. 邻近单号与截断前缀不得误匹配
        mvc.perform(get("/api/v1/ops/audit-logs/integrity").param("taskId", "TASK-SCS-JOINT-20261229B"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.checkedCount").value(0));
        mvc.perform(get("/api/v1/ops/audit-logs/integrity").param("taskId", "TASK-SCS-JOINT-"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.checkedCount").value(0));

        // 4. 审计日志查询按 taskId + BUSINESS 同步命中且带回完整 taskId
        var queried = service.query(null, null, null, "BUSINESS", "TASK-SCS-JOINT-20261229A", null, null, 1, 20);
        assertThat(queried.total()).isEqualTo(5);
        assertThat(queried.list()).allSatisfy(r -> assertThat(r.taskId()).isEqualTo("TASK-SCS-JOINT-20261229A"));
    }
}
