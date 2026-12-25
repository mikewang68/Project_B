package com.bproject.safety.module.personnel;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import com.bproject.safety.module.personnel.repository.PersonnelTrackRepository;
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

/** 人员定位后端集成测试：列表/详情/轨迹/实时位置/异常模拟/越界建 Alert 与去重。 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PersonnelModuleIntegrationTest {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private AlertRepository alertRepository;
    @Autowired
    private PersonnelRepository personnelRepository;
    @Autowired
    private FenceRepository fenceRepository;
    @Autowired
    private CollisionRepository collisionRepository;
    @Autowired
    private CollisionService collisionService;
    @Autowired
    private Clock clock;
    @Autowired
    private com.bproject.safety.module.personnel.service.PersonnelService personnelService;
    @Autowired
    private com.bproject.safety.module.personnel.service.PersonnelZoneRiskService zoneRiskService;
    @Autowired
    private PersonnelTrackRepository trackRepository;

    @BeforeEach
    void reset() {
        InMemoryAlertRepository alerts = (InMemoryAlertRepository) alertRepository;
        alerts.clearDemoData();
        AlertDemoSeeder.buildSeeds(clock).forEach(alertRepository::save);
        ((InMemoryPersonnelRepository) personnelRepository).resetDemoData();
        ((InMemoryFenceRepository) fenceRepository).resetDemoData();
        ((InMemoryCollisionRepository) collisionRepository).resetDemoData();
        collisionService.resetAllPairs();
        zoneRiskService.resetAll();
        trackRepository.clear();
    }

    @Test
    @DisplayName("人员列表：7 条种子 + stats 在线/异常/手环离线/低电量")
    void listAndStats() throws Exception {
        mvc.perform(get("/api/v1/personnel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list", hasSize(7)))
                .andExpect(jsonPath("$.stats.online", is(6)))
                .andExpect(jsonPath("$.stats.bandOffline", is(1)))
                .andExpect(jsonPath("$.stats.lowBattery", greaterThanOrEqualTo(1)));
    }

    @Test
    @DisplayName("人员列表：未关闭告警归集到 activeAlertIds，但不改变位置风险颜色")
    void listOverlaysActiveAlertRiskByDedupKey() throws Exception {
        InMemoryAlertRepository alerts = (InMemoryAlertRepository) alertRepository;
        alerts.clearDemoData();
        com.bproject.safety.module.alert.model.DemoAlert alert =
                new com.bproject.safety.module.alert.model.DemoAlert();
        alert.id = "ALM-TEST-PERSON";
        alert.title = "测试人员越界";
        alert.target = "测试对象（T-0001）";
        alert.dedupKey = "PERSON_INTRUSION:P-ZHAO:SIM-DEMO-SCS-20261113-RULE-03";
        alert.riskCode = com.bproject.safety.module.alert.model.RiskLevels.WARNING;
        alert.statusCode = com.bproject.safety.module.alert.model.AlertStatuses.PENDING_CONFIRM;
        alertRepository.save(alert);

        mvc.perform(get("/api/v1/personnel").param("keyword", "赵磊"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list", hasSize(1)))
                .andExpect(jsonPath("$.list[0].risk", is("正常")))
                .andExpect(jsonPath("$.list[0].state", is("normal")))
                .andExpect(jsonPath("$.list[0].activeAlertIds[0]", is("ALM-TEST-PERSON")));
        // 陈晨初始不再硬编码高风险
        mvc.perform(get("/api/v1/personnel").param("keyword", "陈晨"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list[0].risk", is("正常")))
                .andExpect(jsonPath("$.list[0].state", is("normal")));
    }

    @Test
    @DisplayName("人员空间风险：进入围栏标红，离开后变黄待复核，复核解除恢复正常并关闭关联告警")
    void spatialAlertOverlayClearsAfterLeavingFence() throws Exception {
        InMemoryAlertRepository alerts = (InMemoryAlertRepository) alertRepository;
        alerts.clearDemoData();
        var fence = fenceRepository.findAll().stream()
                .filter(f -> !f.isDeleted && "危险区域".equals(f.kind) && f.polygon != null && f.polygon.size() >= 3)
                .findFirst().orElseThrow();
        double insideX = fence.polygon.stream().mapToDouble(p -> p.x()).average().orElseThrow();
        double insideY = fence.polygon.stream().mapToDouble(p -> p.y()).average().orElseThrow();

        com.bproject.safety.module.alert.model.DemoAlert alert =
                new com.bproject.safety.module.alert.model.DemoAlert();
        alert.id = "ALM-TEST-SPATIAL";
        alert.title = "测试人员进入围栏";
        alert.target = "测试对象（T-0002）";
        alert.dedupKey = "PERSON_INTRUSION:P-ZHAO:" + fence.id;
        alert.riskCode = com.bproject.safety.module.alert.model.RiskLevels.SEVERE;
        alert.statusCode = com.bproject.safety.module.alert.model.AlertStatuses.PENDING_CONFIRM;
        alertRepository.save(alert);

        var person = personnelRepository.findById("P-ZHAO").orElseThrow();
        person.x = insideX;
        person.y = insideY;
        person.riskCode = "NORMAL";
        person.state = "normal";
        personnelRepository.save(person);
        // P1-04：GET 只读绝不推进状态机，人员进入危险区由真实 UWB 上报写路径 evaluateTransition 推进
        zoneRiskService.evaluate("P-ZHAO", insideX, insideY, false);
        mvc.perform(get("/api/v1/personnel").param("keyword", "赵磊"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list[0].risk", is("高风险")))
                .andExpect(jsonPath("$.list[0].state", is("danger")))
                .andExpect(jsonPath("$.list[0].zoneStatus", is("IN_DANGER")))
                .andExpect(jsonPath("$.list[0].activeAlertIds[0]", is("ALM-TEST-SPATIAL")));

        // 仍在危险区内：拒绝复核解除
        mvc.perform(post("/api/v1/personnel/P-ZHAO/zone-review")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"尝试解除\"}"))
                .andExpect(status().isUnprocessableEntity());

        person.x = 95.0;
        person.y = 5.0;
        personnelRepository.save(person);
        zoneRiskService.evaluate("P-ZHAO", 95.0, 5.0, false);
        mvc.perform(get("/api/v1/personnel").param("keyword", "赵磊"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list[0].risk", is("关注")))
                .andExpect(jsonPath("$.list[0].state", is("warning")))
                .andExpect(jsonPath("$.list[0].zoneStatus", is("PENDING_REVIEW")))
                .andExpect(jsonPath("$.list[0].activeAlertIds[0]", is("ALM-TEST-SPATIAL")));

        // 离开后复核解除：恢复正常并同步关闭关联告警
        mvc.perform(post("/api/v1/personnel/P-ZHAO/zone-review")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"operator\":\"张明\",\"note\":\"核查无误\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is("NORMAL")))
                .andExpect(jsonPath("$.reviewedBy", is("张明")))
                .andExpect(jsonPath("$.closedAlertIds[0]", is("ALM-TEST-SPATIAL")));

        mvc.perform(get("/api/v1/personnel").param("keyword", "赵磊"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list[0].risk", is("正常")))
                .andExpect(jsonPath("$.list[0].state", is("normal")))
                .andExpect(jsonPath("$.list[0].zoneStatus", is("NORMAL")));
        org.assertj.core.api.Assertions.assertThat(alertRepository.findById("ALM-TEST-SPATIAL").orElseThrow().statusCode)
                .isEqualTo(com.bproject.safety.module.alert.model.AlertStatuses.CLOSED);
    }

    @Test
    @DisplayName("人员详情与轨迹：没有落库历史时返回空轨迹，不再现编固定样本")
    void detailAndTrack() throws Exception {
        mvc.perform(get("/api/v1/personnel/P-ZHAO"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name", is("赵磊")))
                .andExpect(jsonPath("$.braceletId", is("WB-018")));
        mvc.perform(get("/api/v1/personnel/P-ZHAO/track"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points", hasSize(0)));
    }

    @Test
    @DisplayName("实时位置 live：仅返回在线人员")
    void live() throws Exception {
        mvc.perform(get("/api/v1/personnel/live"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list", hasSize(6)));
    }

    @Test
    @DisplayName("不存在人员返回 404")
    void notFound() throws Exception {
        mvc.perform(get("/api/v1/personnel/NOBODY"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is("NOT_FOUND")));
    }

    @Test
    @DisplayName("低电量模拟：赵磊电量降到 8、手环低电量，且不改变位置风险颜色")
    void lowBattery() {
        var p = personnelService.simulateAbnormal("P-ZHAO", "lowBattery");
        org.assertj.core.api.Assertions.assertThat(p.battery).isEqualTo(8);
        org.assertj.core.api.Assertions.assertThat(p.getBraceletStatus()).isEqualTo("低电量");
        org.assertj.core.api.Assertions.assertThat(p.state).isEqualTo("normal");
    }

    @Test
    @DisplayName("越界：进入危险围栏生成人员越界 Alert，且重复触发不重复建单")
    void intrusionCreatesAlertOnce() throws Exception {
        long before = alertRepository.count();
        // 第一次越界：新增 1 条人员安全告警（服务层，端点已随人员定位模拟按钮移除）
        var intruded = personnelService.simulateAbnormal("P-ZHAO", "intrusion");
        org.assertj.core.api.Assertions.assertThat(intruded.getRisk()).isEqualTo("高风险");
        org.assertj.core.api.Assertions.assertThat(intruded.activeAlertIds).hasSize(1);
        org.assertj.core.api.Assertions.assertThat(alertRepository.count()).isEqualTo(before + 1);
        String alertId = alertRepository.findAll().stream()
                .filter(a -> "人员越界".equals(a.eventType)).findFirst().orElseThrow().id;

        // 第二次越界：命中去重键，复用同一 Alert，不新增
        personnelService.simulateAbnormal("P-ZHAO", "intrusion");
        org.assertj.core.api.Assertions.assertThat(alertRepository.count()).isEqualTo(before + 1);
        // 人员相关告警接口可查到该告警
        mvc.perform(get("/api/v1/personnel/P-ZHAO/alerts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list[0].id", is(alertId)))
                .andExpect(jsonPath("$.list[0].source", is("人员安全")));
    }

    @Test
    @DisplayName("手环提醒返回 sent=true")
    void remind() throws Exception {
        mvc.perform(post("/api/v1/personnel/P-ZHAO/remind")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"撤离\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent", is(true)))
                .andExpect(jsonPath("$.time", notNullValue()));
    }
}
