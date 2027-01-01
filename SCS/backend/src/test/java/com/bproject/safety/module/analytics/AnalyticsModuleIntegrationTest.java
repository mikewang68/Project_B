package com.bproject.safety.module.analytics;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.alert.seed.AlertDemoSeeder;
import com.bproject.safety.module.rule.repository.InMemoryRuleRepository;
import com.bproject.safety.module.rule.seed.RuleDemoSeeder;
import java.time.Clock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 统计分析后端集成测试：聚合数据集、明细分页 / 下钻、设备 / 人员详情、风险突增注入与恢复。
 * 统一使用覆盖固定种子日期（2026-09-04）的自定义时间窗口，避免依赖运行当天日期。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AnalyticsModuleIntegrationTest {

    private static final String FROM = "2026-09-01T00:00:00+08:00";

    private String queryTo() {
        return java.time.OffsetDateTime.now(clock).plusDays(1).toString();
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private AlertRepository alertRepository;
    @Autowired
    private InMemoryRuleRepository ruleRepository;
    @Autowired
    private com.bproject.safety.module.collision.repository.CollisionRepository collisionRepository;
    @Autowired
    private com.bproject.safety.module.personnel.repository.PersonnelRepository personnelRepository;
    @Autowired
    private Clock clock;

    @BeforeEach
    void reset() {
        ((InMemoryAlertRepository) alertRepository).clearDemoData();
        AlertDemoSeeder.buildSeeds(clock).forEach(alertRepository::save);
        ruleRepository.clearDemoData();
        RuleDemoSeeder.buildSeeds().forEach(ruleRepository::save);
    }

    @Test
    @DisplayName("聚合数据集：12 条种子，KPI 总数真实为 12，风险类型 / 区域 / 等级均非空")
    void dataset() throws Exception {
        mvc.perform(get("/api/v1/analytics/dataset").param("from", FROM).param("to", queryTo()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kpi[0].value", is("12")))
                .andExpect(jsonPath("$.riskTypes[0].count", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.areas", hasSize(greaterThanOrEqualTo(4))))
                .andExpect(jsonPath("$.levels", hasSize(4)))
                .andExpect(jsonPath("$.teams", hasSize(greaterThanOrEqualTo(3))));
    }

    @Test
    @DisplayName("今日只统计场区时区当天 0 点之后的告警，不含昨天")
    void todayStartsAtMidnight() throws Exception {
        ((InMemoryAlertRepository) alertRepository).clearDemoData();
        java.time.ZoneId zone = java.time.ZoneId.of("Asia/Shanghai");
        java.time.OffsetDateTime midnight = java.time.LocalDate.now(clock.withZone(zone))
                .atStartOfDay(zone).toOffsetDateTime();
        var seeds = AlertDemoSeeder.buildSeeds(clock);
        seeds.get(0).occurredAt = midnight;
        seeds.get(1).occurredAt = midnight.minusSeconds(1);
        alertRepository.save(seeds.get(0));
        alertRepository.save(seeds.get(1));

        mvc.perform(get("/api/v1/analytics/dataset").param("period", "今日"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kpi[0].value", is("1")));
        mvc.perform(get("/api/v1/analytics/dataset").param("period", "本周"))
                .andExpect(jsonPath("$.kpi[0].value", is("2")));
    }

    @Test
    @DisplayName("事件明细分页：total=12，pageSize=5 返回 5 条")
    void eventsPaging() throws Exception {
        mvc.perform(get("/api/v1/analytics/events").param("from", FROM).param("to", queryTo())
                        .param("page", "1").param("pageSize", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total", is(12)))
                .andExpect(jsonPath("$.list", hasSize(5)));
    }

    @Test
    @DisplayName("区域下钻：装卸区 A 3 条")
    void drillByArea() throws Exception {
        mvc.perform(get("/api/v1/analytics/events").param("from", FROM).param("to", queryTo())
                        .param("area", "装卸区 A"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total", is(3)));
    }

    @Test
    @DisplayName("设备详情：旧编号 G-CRANE-01 归一为实时台账 CRANE-01，聚合 2 条并标记已匹配台账")
    void deviceDetail() throws Exception {
        mvc.perform(get("/api/v1/analytics/devices/CRANE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.detail.deviceId", is("CRANE-01")))
                .andExpect(jsonPath("$.detail.count", is(2)))
                .andExpect(jsonPath("$.detail.ledgerMatched", is(true)));
        mvc.perform(get("/api/v1/analytics/events").param("from", FROM).param("to", queryTo())
                        .param("deviceId", "CRANE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total", is(2)))
                .andExpect(jsonPath("$.list[0].deviceId", is("CRANE-01")))
                .andExpect(jsonPath("$.list[0].deviceLinked", is(true)));
    }

    @Test
    @DisplayName("人员详情：旧编号 P-1003 按姓名归一为实时台账 P-ZHAO，聚合 1 条并标记已匹配台账")
    void personDetail() throws Exception {
        mvc.perform(get("/api/v1/analytics/persons/P-ZHAO"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.detail.personId", is("P-ZHAO")))
                .andExpect(jsonPath("$.detail.count", is(1)))
                .andExpect(jsonPath("$.detail.ledgerMatched", is(true)));
        mvc.perform(get("/api/v1/analytics/events").param("from", FROM).param("to", queryTo())
                        .param("person", "P-ZHAO"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total", is(1)))
                .andExpect(jsonPath("$.list[0].personId", is("P-ZHAO")))
                .andExpect(jsonPath("$.list[0].personLinked", is(true)));
    }

    @Test
    @DisplayName("设备 / 人员详情改为先查关键词后，每个台账对象的事件数仍与明细下钻一致")
    void detailMatchesDrillDownForEveryLedgerObject() throws Exception {
        int matched = 0;
        for (var device : collisionRepository.findAll()) {
            matched += assertSameTotal("devices", "deviceId", device.id);
        }
        for (var person : personnelRepository.findAll()) {
            matched += assertSameTotal("persons", "person", person.id);
        }
        org.assertj.core.api.Assertions.assertThat(matched).isPositive();
    }

    private int assertSameTotal(String path, String param, String id) throws Exception {
        String drill = mvc.perform(get("/api/v1/analytics/events").param("from", FROM).param("to", queryTo()).param(param, id))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        int total = com.jayway.jsonpath.JsonPath.read(drill, "$.total");
        mvc.perform(get("/api/v1/analytics/" + path + "/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events", hasSize(total)));
        return total;
    }

    @Test
    @DisplayName("设备 / 人员详情不再读取整表")
    void detailNeverLoadsWholeTable() {
        AlertRepository repository = org.mockito.Mockito.mock(AlertRepository.class);
        var service = new com.bproject.safety.module.analytics.service.AnalyticsService(
                repository, personnelRepository, collisionRepository, null, clock);
        service.deviceDetail("G-CRANE-01");
        service.personDetail("P-ZHAO");
        org.mockito.Mockito.verify(repository).findRecentByObjectTerms(
                org.mockito.ArgumentMatchers.argThat(t -> t.contains("CRANE-01")), org.mockito.ArgumentMatchers.eq(2000));
        org.mockito.Mockito.verify(repository, org.mockito.Mockito.times(2))
                .findRecentByObjectTerms(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(2000));
        org.mockito.Mockito.verifyNoMoreInteractions(repository);
    }

    @Test
    @DisplayName("结构化碰撞告警按去重键归一到设备台账编号，不再把人员工号误识别为设备")
    void structuredAlertResolvesLedgerDevice() throws Exception {
        com.bproject.safety.module.alert.model.DemoAlert alert =
                new com.bproject.safety.module.alert.model.DemoAlert();
        alert.id = "ALM-TEST-LEDGER-DEVICE";
        alert.title = "转运车辆 07距离翻箱机 02过近";
        alert.target = "转运车辆 07 / 翻箱机 02";
        alert.eventType = "设备距离风险";
        alert.dedupKey = "COLLISION:VEH-07:TIP-02";
        alert.riskCode = com.bproject.safety.module.alert.model.RiskLevels.SEVERE;
        alert.statusCode = com.bproject.safety.module.alert.model.AlertStatuses.PENDING_CONFIRM;
        alert.occurredAt = java.time.OffsetDateTime.parse("2026-09-04T12:00:00+08:00");
        alertRepository.save(alert);

        mvc.perform(get("/api/v1/analytics/events").param("from", FROM).param("to", queryTo())
                        .param("deviceId", "VEH-07"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total", is(1)))
                .andExpect(jsonPath("$.list[0].deviceId", is("VEH-07")))
                .andExpect(jsonPath("$.list[0].deviceLinked", is(true)));
        mvc.perform(get("/api/v1/analytics/dataset").param("from", FROM).param("to", queryTo()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.devices[?(@.deviceId=='VEH-07')].ledgerMatched")
                        .value(org.hamcrest.Matchers.contains(true)));
    }

    @Test
    @DisplayName("风险突增：注入 6 条后总数 18；恢复后回到 12")
    void surgeAndRestore() throws Exception {
        mvc.perform(post("/api/v1/analytics/simulate-surge").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"area\":\"装卸区 A\",\"active\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active", is(true)));
        mvc.perform(get("/api/v1/analytics/dataset").param("from", FROM).param("to", queryTo()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kpi[0].value", is("18")));
        mvc.perform(post("/api/v1/analytics/simulate-surge").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/analytics/dataset").param("from", FROM).param("to", queryTo()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kpi[0].value", is("12")));
    }

    @Test
    @DisplayName("重复开启突增不会重复注入（幂等）")
    void surgeIdempotent() throws Exception {
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/v1/analytics/simulate-surge").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"active\":true}")).andExpect(status().isOk());
        }
        mvc.perform(get("/api/v1/analytics/dataset").param("from", FROM).param("to", queryTo()))
                .andExpect(jsonPath("$.kpi[0].value", is("18")));
    }

    @Test
    @DisplayName("开→关→再开：CANCELLED 行保留在库但重开必须重新注入（守卫按活跃行判定）")
    void surgeReopenAfterRestore() throws Exception {
        mvc.perform(post("/api/v1/analytics/simulate-surge").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"area\":\"装卸区 A\",\"active\":true}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/analytics/simulate-surge").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/analytics/dataset").param("from", FROM).param("to", queryTo()))
                .andExpect(jsonPath("$.kpi[0].value", is("12")));
        // 再开：守卫不得被残留 CANCELLED 行误判为已注入
        mvc.perform(post("/api/v1/analytics/simulate-surge").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"area\":\"装卸区 A\",\"active\":true}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/analytics/dataset").param("from", FROM).param("to", queryTo()))
                .andExpect(jsonPath("$.kpi[0].value", is("18")));
    }
}
