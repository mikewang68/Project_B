package com.bproject.safety.module.projection;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.module.ai.repository.AiEventRepository;
import com.bproject.safety.module.ai.repository.InMemoryAiEventRepository;
import com.bproject.safety.module.ai.seed.AiDemoSeeder;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.alert.seed.AlertDemoSeeder;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.collision.service.CollisionService;
import com.bproject.safety.module.fence.repository.FenceRepository;
import com.bproject.safety.module.fence.repository.InMemoryFenceRepository;
import com.bproject.safety.module.personnel.repository.InMemoryPersonnelRepository;
import com.bproject.safety.module.personnel.repository.PersonnelRepository;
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
 * 安全态势首页聚合集成测试：告警口径真实聚合、地图风险覆盖来自未关闭高风险 Alert、
 * 风险演示开关走真实存储与广播、AI 确认后分布联动。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OverviewIntegrationTest {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private AlertRepository alertRepository;
    @Autowired
    private AiEventRepository aiEventRepository;
    @Autowired
    private AiDemoSeeder aiSeeder;
    @Autowired
    private PersonnelRepository personnelRepository;
    @Autowired
    private FenceRepository fenceRepository;
    @Autowired
    private CollisionRepository collisionRepository;
    @Autowired
    private CollisionService collisionService;
    @Autowired
    private com.bproject.safety.module.personnel.service.PersonnelZoneRiskService zoneRiskService;
    @Autowired
    private Clock clock;

    @BeforeEach
    void resetSeeds() {
        InMemoryAlertRepository alerts = (InMemoryAlertRepository) alertRepository;
        alerts.clearDemoData();
        AlertDemoSeeder.buildSeeds(clock).forEach(alertRepository::save);
        InMemoryAiEventRepository ais = (InMemoryAiEventRepository) aiEventRepository;
        ais.clearDemoData();
        aiSeeder.buildSeeds().forEach(aiEventRepository::save);
        ((InMemoryPersonnelRepository) personnelRepository).resetDemoData();
        ((InMemoryFenceRepository) fenceRepository).resetDemoData();
        ((InMemoryCollisionRepository) collisionRepository).resetDemoData();
        collisionService.resetAllPairs();
        zoneRiskService.resetAll();
    }

    @Test
    @DisplayName("首页指标：告警为真实聚合（活动9/紧急1/严重4），AI待复核5，在岗设备为 Demo 台账")
    void summary() throws Exception {
        mvc.perform(get("/api/v1/overview/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.onDuty", is(6)))
                .andExpect(jsonPath("$.onDutyDemo", is(false)))
                .andExpect(jsonPath("$.deviceDemo", is(false)))
                .andExpect(jsonPath("$.activeAlerts", is(9)))
                .andExpect(jsonPath("$.urgentAlerts", is(1)))
                .andExpect(jsonPath("$.severeAlerts", is(4)))
                .andExpect(jsonPath("$.pendingAi", is(5)));
    }

    @Test
    @DisplayName("地图人员颜色由位置风险状态机决定，并附带设备默认轮廓尺寸")
    void mapRiskOverlayFollowsZoneRisk() throws Exception {
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseDemo", is(true)))
                .andExpect(jsonPath("$.people", hasSize(7)))
                .andExpect(jsonPath("$.equipment", hasSize(4)))
                .andExpect(jsonPath("$.fences", hasSize(25)))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].state").value(org.hamcrest.Matchers.contains("normal")))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].zoneStatus").value(org.hamcrest.Matchers.contains("NORMAL")))
                .andExpect(jsonPath("$.people[?(@.id=='P-004')].state").value(org.hamcrest.Matchers.contains("normal")))
                .andExpect(jsonPath("$.equipment[?(@.id=='CRANE-01')].lengthM").value(org.hamcrest.Matchers.contains(12.0)))
                .andExpect(jsonPath("$.equipment[?(@.id=='CRANE-01')].widthM").value(org.hamcrest.Matchers.contains(30.0)));

        var fence = fenceRepository.findAll().stream()
                .filter(f -> !f.isDeleted && "危险区域".equals(f.kind))
                .findFirst().orElseThrow();
        double insideX = fence.polygon.stream().mapToDouble(p -> p.x()).average().orElseThrow();
        double insideY = fence.polygon.stream().mapToDouble(p -> p.y()).average().orElseThrow();

        var person = personnelRepository.findById("P-ZHAO").orElseThrow();
        person.x = insideX;
        person.y = insideY;
        personnelRepository.save(person);
        // P1-04：GET 只读不推进状态机；进入/离开危险区的状态跃迁由真实上报写路径驱动
        zoneRiskService.evaluate("P-ZHAO", insideX, insideY, false);
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].state").value(org.hamcrest.Matchers.contains("danger")))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].zoneStatus").value(org.hamcrest.Matchers.contains("IN_DANGER")))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].liveOverlay").value(org.hamcrest.Matchers.contains(true)));

        // 离开危险区后变为待复核（黄色）
        person.x = 95.0;
        person.y = 5.0;
        personnelRepository.save(person);
        zoneRiskService.evaluate("P-ZHAO", 95.0, 5.0, false);
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].state").value(org.hamcrest.Matchers.contains("warning")))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].zoneStatus").value(org.hamcrest.Matchers.contains("PENDING_REVIEW")));

        // 复核解除后恢复正常
        mvc.perform(post("/api/v1/personnel/P-ZHAO/zone-review")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"operator\":\"刘志明\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].state").value(org.hamcrest.Matchers.contains("normal")))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].liveOverlay").value(org.hamcrest.Matchers.contains(false)));
    }

    @Test
    @DisplayName("无告警单时配对双方随雷达变色，10 米恢复正常，其他设备不受影响")
    void liveWarningDoesNotRequireAnAlert() throws Exception {
        ((InMemoryAlertRepository) alertRepository).clearDemoData();
        for (double distance : new double[] {6.01, 6.0, 9.99, 10.0}) {
            collisionService.applyExternalRadar(java.util.List.of(
                    new CollisionService.ExternalRadarReading("VEH-08", distance, 1.0, 93.0, "正常")));
            String expected = distance < 10 ? "warning" : "normal";
            mvc.perform(get("/api/v1/overview/map"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.equipment[?(@.id=='VEH-08')].state").value(org.hamcrest.Matchers.contains(expected)))
                    .andExpect(jsonPath("$.equipment[?(@.id=='CRANE-01')].state").value(org.hamcrest.Matchers.contains(expected)))
                    .andExpect(jsonPath("$.equipment[?(@.id=='VEH-07')].state").value(org.hamcrest.Matchers.contains("normal")))
                    .andExpect(jsonPath("$.liveOverlay", is(distance < 10)));
        }
        org.assertj.core.api.Assertions.assertThat(alertRepository.count()).isZero();
    }

    @Test
    @DisplayName("非围栏位置告警（AI/区域告警）不改变地图人员颜色")
    void targetedAlertDoesNotColorBystanders() throws Exception {
        ((InMemoryAlertRepository) alertRepository).clearDemoData();
        DemoAlert alert = new DemoAlert();
        alert.id = "ALM-TEST-AI";
        alert.source = "AI违规";
        alert.area = "装卸区 A";
        alert.target = "作业人员 P-ZHAO";
        alert.riskCode = RiskLevels.SEVERE;
        alert.statusCode = AlertStatuses.PENDING_CONFIRM;
        alertRepository.save(alert);
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].state").value(org.hamcrest.Matchers.contains("normal")))
                .andExpect(jsonPath("$.people[?(@.id=='P-002')].state").value(org.hamcrest.Matchers.contains("normal")));
        alert.source = "系统异常";
        alert.target = null;
        alertRepository.save(alert);
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(jsonPath("$.people[?(@.id=='P-002')].state").value(org.hamcrest.Matchers.contains("normal")));

        // 人员安全告警标题含「龙门吊」不应把 CRANE-01 误标红
        DemoAlert personAlert = new DemoAlert();
        personAlert.id = "ALM-TEST-PERSON-CRANE";
        personAlert.source = "人员安全";
        personAlert.title = "人员进入龙门吊作业区域";
        personAlert.target = "赵磊（P-1003）";
        personAlert.riskCode = RiskLevels.URGENT;
        personAlert.statusCode = AlertStatuses.PROCESSING;
        alertRepository.save(personAlert);
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(jsonPath("$.equipment[?(@.id=='CRANE-01')].state").value(org.hamcrest.Matchers.contains("normal")));
    }

    @Test
    @DisplayName("地图风险覆盖：碰撞告警只覆盖去重键中的设备对，同类型其他设备不被误标红")
    void collisionOverlayTargetsOnlyPairedDevices() throws Exception {
        InMemoryAlertRepository alerts = (InMemoryAlertRepository) alertRepository;
        alerts.clearDemoData();
        com.bproject.safety.module.alert.model.DemoAlert collision =
                new com.bproject.safety.module.alert.model.DemoAlert();
        collision.id = "ALM-TEST-COLLISION";
        collision.title = "转运车辆 07距离翻箱机 02过近";
        collision.target = "转运车辆 07 / 翻箱机 02";
        collision.eventType = "设备距离风险";
        collision.dedupKey = "COLLISION:VEH-07:TIP-02";
        collision.riskCode = com.bproject.safety.module.alert.model.RiskLevels.SEVERE;
        collision.statusCode = com.bproject.safety.module.alert.model.AlertStatuses.PENDING_CONFIRM;
        alertRepository.save(collision);
        collisionService.applyExternalRadar(java.util.List.of(
                new CollisionService.ExternalRadarReading("VEH-07", 4.0, 1.0, 96.0, "正常")));

        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.equipment[?(@.id=='VEH-07')].state").value(org.hamcrest.Matchers.contains("danger")))
                .andExpect(jsonPath("$.equipment[?(@.id=='TIP-02')].state").value(org.hamcrest.Matchers.contains("danger")))
                .andExpect(jsonPath("$.equipment[?(@.id=='VEH-08')].state").value(org.hamcrest.Matchers.contains("normal")))
                .andExpect(jsonPath("$.equipment[?(@.id=='CRANE-01')].state").value(org.hamcrest.Matchers.contains("normal")));

        // 设备已回到安全距离后，即使告警单仍待人工闭环，地图当前风险色也应恢复
        collisionService.applyExternalRadar(java.util.List.of(
                new CollisionService.ExternalRadarReading("VEH-07", 12.0, -1.0, 96.0, "正常")));
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.equipment[?(@.id=='VEH-07')].state").value(org.hamcrest.Matchers.contains("normal")))
                .andExpect(jsonPath("$.equipment[?(@.id=='TIP-02')].state").value(org.hamcrest.Matchers.contains("normal")));
    }

    @Test
    void mapUsesEffectiveFenceMetadataAndKeepsRiskSeparateFromPosition() throws Exception {
        var fences = fenceRepository.findAll();
        var draft = fences.get(0);
        draft.statusCode = com.bproject.safety.module.fence.model.FenceStatuses.DRAFT;
        fenceRepository.save(draft);
        var effective = fences.get(1);
        effective.kind = "授权区域";
        effective.bufferDistance = 2.75;
        fenceRepository.save(effective);
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fences", hasSize(fences.size() - 1)))
                .andExpect(jsonPath("$.fences[0].id", is(effective.id)))
                .andExpect(jsonPath("$.fences[0].kind", is(effective.kind)))
                .andExpect(jsonPath("$.fences[0].bufferDistance", is(2.75)))
                .andExpect(jsonPath("$.fences[0].status", is("已生效")))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].liveOverlay").value(org.hamcrest.Matchers.contains(false)))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].positionSource").value(org.hamcrest.Matchers.contains("snapshot")))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].positioningQuality").value(org.hamcrest.Matchers.contains("优秀")))
                .andExpect(jsonPath("$.people[?(@.id=='P-ZHAO')].reportedAt").isEmpty());
    }

    @Test
    @DisplayName("态势地图附带实时防碰撞配对距离、风险态与雷达降级态")
    void mapIncludesCollisionPairsConsistentWithRadar() throws Exception {
        ((InMemoryAlertRepository) alertRepository).clearDemoData();
        collisionService.applyExternalRadar(java.util.List.of(
                new CollisionService.ExternalRadarReading("VEH-08", 7.4, 1.3, 94.0, "正常")));
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collisionPairs", hasSize(2)))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-08' && @.toId=='CRANE-01')].state")
                        .value(org.hamcrest.Matchers.contains("warning")))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-08' && @.toId=='CRANE-01')].risk")
                        .value(org.hamcrest.Matchers.contains("预警")))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-08' && @.toId=='CRANE-01')].distance")
                        .value(org.hamcrest.Matchers.contains(7.4)))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-08' && @.toId=='CRANE-01')].live")
                        .value(org.hamcrest.Matchers.contains(true)));

        collisionService.simulate("VEH-07", "radarDown");
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-07' && @.toId=='TIP-02')].state")
                        .value(org.hamcrest.Matchers.contains("uncertain")))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-07' && @.toId=='TIP-02')].radarDown")
                        .value(org.hamcrest.Matchers.contains(true)));
    }

    @Test
    @DisplayName("多维防碰撞：高空错层与平行错车不标红不建单，仅标 mitigated；共线且高度干涉才触发严重")
    void multiDimensionalCollisionMitigatesHeightClearAndParallelPass() throws Exception {
        ((InMemoryAlertRepository) alertRepository).clearDemoData();
        // 1) 高空错层：吊具 8.4m vs 车高 3.8m（净空 4.6m > 1.5m），即使水平距离 5.0m 也不报碰撞
        collisionService.applyExternalRadar(java.util.List.of(
                new CollisionService.ExternalRadarReading(
                        "VEH-08", 5.0, 1.4, 95.0, "正常", 0.3, null, 8.4, 3.8, true)));
        // 2) 平行错车：横向偏距 5.2m > 2.5m 且不共线，水平距离 5.4m 也不报碰撞
        collisionService.applyExternalRadar(java.util.List.of(
                new CollisionService.ExternalRadarReading(
                        "VEH-07", 5.4, 1.2, 95.0, "正常", 5.2, 0.0, null, 3.8, false)));

        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.equipment[?(@.id=='VEH-08')].state").value(org.hamcrest.Matchers.contains("normal")))
                .andExpect(jsonPath("$.equipment[?(@.id=='CRANE-01')].state").value(org.hamcrest.Matchers.contains("normal")))
                .andExpect(jsonPath("$.equipment[?(@.id=='VEH-07')].state").value(org.hamcrest.Matchers.contains("normal")))
                .andExpect(jsonPath("$.equipment[?(@.id=='TIP-02')].state").value(org.hamcrest.Matchers.contains("normal")))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-08')].state").value(org.hamcrest.Matchers.contains("mitigated")))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-08')].mitigationLabel").value(org.hamcrest.Matchers.contains("高空错层")))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-07')].state").value(org.hamcrest.Matchers.contains("mitigated")))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-07')].mitigationLabel").value(org.hamcrest.Matchers.contains("平行错车")));
        org.assertj.core.api.Assertions.assertThat(alertRepository.count()).isZero();

        // 3) 吊具下放至 4.2m（净空 0.4m <= 1.5m）且共线逼近 5.0m → 触发严重风险并标红
        collisionService.applyExternalRadar(java.util.List.of(
                new CollisionService.ExternalRadarReading(
                        "VEH-08", 5.0, 1.4, 95.0, "正常", 0.3, null, 4.2, 3.8, true)));
        mvc.perform(get("/api/v1/overview/map"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.equipment[?(@.id=='VEH-08')].state").value(org.hamcrest.Matchers.contains("danger")))
                .andExpect(jsonPath("$.equipment[?(@.id=='CRANE-01')].state").value(org.hamcrest.Matchers.contains("danger")))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-08')].state").value(org.hamcrest.Matchers.contains("danger")))
                .andExpect(jsonPath("$.collisionPairs[?(@.fromId=='VEH-08')].ttcSeconds").value(org.hamcrest.Matchers.contains(3.6)));
    }

    @Test
    @DisplayName("实时告警流：返回 list 包装，按时间倒序")
    void feed() throws Exception {
        mvc.perform(get("/api/v1/overview/alerts/feed").param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list", hasSize(5)))
                .andExpect(jsonPath("$.list[0].id", is("ALM-20260904-001")))
                .andExpect(jsonPath("$.list[0].timeline", hasSize(greaterThanOrEqualTo(1))));
    }

    @Test
    @DisplayName("首页告警详情复用 Alert 权威数据，时间线完整")
    void alertDetail() throws Exception {
        mvc.perform(get("/api/v1/overview/alerts/ALM-20260904-001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id", is("ALM-20260904-001")))
                .andExpect(jsonPath("$.level", is("紧急")))
                .andExpect(jsonPath("$.timeline", hasSize(greaterThanOrEqualTo(9))));
    }

    @Test
    @DisplayName("趋势：默认 7 天 7 点，24h 为 24 点，均标记 demo")
    void trend() throws Exception {
        mvc.perform(get("/api/v1/overview/risk-trend"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.demo", is(true)))
                .andExpect(jsonPath("$.points", hasSize(7)));
        mvc.perform(get("/api/v1/overview/risk-trend").param("range", "24h"))
                .andExpect(jsonPath("$.points", hasSize(24)));
    }

    @Test
    @DisplayName("风险分布：AI 确认违规生成 Alert 后，对应类型计数实时 +1")
    void distributionFollowsAiConfirm() throws Exception {
        Integer before = countOfType("未佩戴安全帽");
        // 026 为未佩戴安全帽，确认违规生成一条 AI 来源 Alert
        mvc.perform(post("/api/v1/ai-events/AI-E-20260903-026/confirm")
                .contentType(MediaType.APPLICATION_JSON).content("{\"reviewer\":\"李娜\"}"))
                .andExpect(status().isOk());
        Integer after = countOfType("未佩戴安全帽");
        org.assertj.core.api.Assertions.assertThat(after).isEqualTo(before + 1);
    }

    private Integer countOfType(String type) throws Exception {
        org.springframework.test.web.servlet.MvcResult r = mvc.perform(get("/api/v1/overview/risk-distribution"))
                .andExpect(status().isOk()).andReturn();
        java.util.List<java.util.Map<String, Object>> items =
                com.jayway.jsonpath.JsonPath.read(r.getResponse().getContentAsString(), "$.items");
        return items.stream()
                .filter(m -> type.equals(m.get("type")))
                .map(m -> ((Number) m.get("count")).intValue())
                .findFirst().orElse(0);
    }
}
