package com.bproject.safety.support.phasea;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.collision.model.CollisionStep;
import com.bproject.safety.module.collision.service.CollisionService;
import com.bproject.safety.module.ops.service.EdgeOpsService;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 模拟关闭时（生产默认）不得留下没有发生过的联动 / 校时记录：
 * 没有接入设备的联动被拒绝且不写库，真实接近读数不再附带“已触发、已推送”，边缘维护动作不可用。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.demo.simulator-enabled=false",
        "app.security.enabled=false"
})
class ScriptedLinkageDisabledTest {

    @Autowired private MockMvc mvc;
    @Autowired private AlertRepository alerts;
    @Autowired private CollisionService collisionService;
    @Autowired private EdgeOpsService edgeOps;

    @Test
    @DisplayName("普通告警发起联动：422，步骤与时间线都不变")
    void scriptedAlertLinkageIsRejectedWithoutTrace() throws Exception {
        String id = "ALM-20260904-001";
        DemoAlert before = alerts.findById(id).orElseThrow();

        mvc.perform(post("/api/v1/alerts/" + id + "/linkage")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"success\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message", containsString("未接入联动设备")));

        DemoAlert after = alerts.findById(id).orElseThrow();
        assertThat(after.linkageFinished).isFalse();
        assertThat(after.linkage).isEqualTo(before.linkage);
        assertThat(after.timeline).isEqualTo(before.timeline);
    }

    @Test
    @DisplayName("防碰撞声光告警仍可发起，按设备实际回执记录（未配置时如实记为失败）")
    void soundLightLinkageStillRecordsRealReceipt() throws Exception {
        DemoAlert alert = alerts.findById("ALM-20260904-001").orElseThrow();
        alert.id = "ALM-SOUND-LIGHT-01";
        alert.statusCode = AlertStatuses.PENDING_CONFIRM;
        alert.decisionSourceType = "COLLISION";
        alert.decisionSourceCode = "PAIR-01";
        alert.dedupKey = null;
        alerts.save(alert);

        mvc.perform(post("/api/v1/alerts/" + alert.id + "/linkage").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.linkage", hasSize(1)))
                .andExpect(jsonPath("$.linkage[0].id").value("sound-light"))
                .andExpect(jsonPath("$.linkageFinished").value(false))
                .andExpect(jsonPath("$.linkageFailed").value(true));
    }

    @Test
    @DisplayName("未配对设备：联动请求被拒绝；真实接近读数只标记风险识别，不声称已提醒或已推送")
    void unpairedCollisionNeverClaimsDelivery() throws Exception {
        collisionService.applyExternalRadar(List.of(
                new CollisionService.ExternalRadarReading("VEH-07", 5.0, 0.5, 90.0, "NORMAL")));
        mvc.perform(post("/api/v1/collision/linkage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceId\":\"VEH-07\",\"mode\":\"success\"}"))
                .andExpect(status().isUnprocessableEntity());

        var pair = collisionService.pair("VEH-07", null);
        assertThat(pair.alertId()).isNotNull();
        List<CollisionStep> steps = pair.steps();
        assertThat(steps).filteredOn(s -> "detect".equals(s.id())).allMatch(s -> "success".equals(s.state()));
        assertThat(steps).filteredOn(s -> List.of("alarm", "driver").contains(s.id()))
                .hasSize(2).allMatch(s -> "waiting".equals(s.state()));
        assertThat(steps).noneMatch(s -> s.detail().contains("已推送") || s.detail().contains("已触发"));
    }

    @ParameterizedTest(name = "{0} {1}")
    @DisplayName("边缘维护动作：403，节点状态与运维日志都不变")
    @CsvSource(delimiter = '|', value = {
            "/api/v1/ops/edge-nodes/EDGE-02/maintain | {\"action\":\"resyncTime\"}",
            "/api/v1/ops/edge-nodes/EDGE-02/maintain | {\"action\":\"redeliverRule\"}",
            "/api/v1/ops/edge-nodes/EDGE-02/maintain | {\"action\":\"reconnect\"}",
            "/api/v1/edge/reconcile/time?nodeId=EDGE-02 | {}",
            "/api/v1/edge/reconcile/rules?nodeId=EDGE-02 | {\"action\":\"redeliver\"}"
    })
    void edgeMaintenanceIsRejectedWithoutTrace(String path, String body) throws Exception {
        var nodeBefore = edgeOps.listNodes().stream().filter(n -> "EDGE-02".equals(n.id)).findFirst().orElseThrow();
        int logsBefore = edgeOps.events(200, null, null, null, null, null).size();

        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("DEMO_FEATURE_DISABLED"));

        assertThat(edgeOps.listNodes()).filteredOn(n -> "EDGE-02".equals(n.id)).singleElement()
                // 心跳与运行时长每次读取都会变，只比较维护动作会改写的字段
                .usingRecursiveComparison()
                .comparingOnlyFields("status", "clockOffsetMs", "activeRuleVersion", "expectedRuleVersion",
                        "activeFenceVersion", "recoveryPhase", "lastError")
                .isEqualTo(nodeBefore);
        assertThat(edgeOps.events(200, null, null, null, null, null)).hasSize(logsBefore);
    }
}
