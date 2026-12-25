package com.bproject.safety.module.interlock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.alert.seed.AlertDemoSeeder;
import com.bproject.safety.module.ops.model.OpsEventLog;
import com.bproject.safety.module.ops.repository.OpsEventLogRepository;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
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
import org.springframework.test.web.servlet.MvcResult;

/** 六层安全联锁节点在线监视集成测试（规格书 5.2 / 5.6 / ★1.3.1 边界）。 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.demo.seed-enabled=true",
        "app.demo.simulator-enabled=true",
        "app.security.enabled=false"
})
@DisplayName("六层安全联锁节点在线监视")
class SixLayerInterlockMonitorTest {

    @Autowired private MockMvc mvc;
    @Autowired private SixLayerMonitorService service;
    @Autowired private AlertRepository alertRepository;
    @Autowired private OpsEventLogRepository opsLogRepository;
    @Autowired private Clock clock;

    @BeforeEach
    void reset() {
        InMemoryAlertRepository alerts = (InMemoryAlertRepository) alertRepository;
        alerts.clearDemoData();
        AlertDemoSeeder.buildSeeds(clock).forEach(alertRepository::save);
        // 清理本测试类的监视缓存
        java.util.Map<?, ?> entries = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(service, "entries");
        if (entries != null) entries.clear();
        Object rawEvents = org.springframework.test.util.ReflectionTestUtils.getField(service, "events");
        if (rawEvents instanceof java.util.Collection<?> col) {
            @SuppressWarnings("unchecked")
            java.util.Collection<Object> clearable = (java.util.Collection<Object>) col;
            clearable.clear();
        }
    }

    @Test
    @DisplayName("未接入时六层完整可见且节点标记离线/未接入，绝不把无上报显示为正常")
    void unreportedNodesShownOfflineNotNormal() throws Exception {
        mvc.perform(get("/api/v1/interlock-nodes/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.layers.length()").value(6))
                .andExpect(jsonPath("$.layers[0].layerCode").value("L1_PRECONDITION"))
                .andExpect(jsonPath("$.layers[4].layerCode").value("L5_WIND"))
                .andExpect(jsonPath("$.layers[5].layerCode").value("L6_MAINTENANCE"))
                .andExpect(jsonPath("$.normal").value(0))
                .andExpect(jsonPath("$.offline").value(org.hamcrest.Matchers.greaterThan(0)));
    }

    @Test
    @DisplayName("机器凭据上报正常与保护动作状态：ACTIVE/TRIPPED 正常显示且不建异常告警")
    void machineIngestActiveAndTripped() throws Exception {
        service.apply(List.of(
                new SixLayerMonitorService.NodeReport(null, "CRANE-01", "L1", "ACTIVE", null, "锁销已锁止", "unit-test", null),
                new SixLayerMonitorService.NodeReport(null, "CRANE-01", "L5_WIND", "TRIPPED", null, "风速超限，本地 PLC 已执行保护", "unit-test", null)
        ), "unit-test");

        mvc.perform(get("/api/v1/interlock-nodes").param("deviceCode", "CRANE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list[?(@.layerCode=='L1_PRECONDITION')].state").value(org.hamcrest.Matchers.contains("ACTIVE")))
                .andExpect(jsonPath("$.list[?(@.layerCode=='L5_WIND')].state").value(org.hamcrest.Matchers.contains("TRIPPED")));

        assertThat(alertRepository.findOpenByDedupKey("COLLISION:CRANE-01:INTERLOCK:L5_WIND")).isEmpty();
    }

    @Test
    @DisplayName("联锁被屏蔽立即建紧急告警且去重复用，恢复后状态正常但原告警不自动关闭")
    void shieldedCreatesUrgentAlertAndNotAutoClosedOnRecover() throws Exception {
        service.apply(List.of(new SixLayerMonitorService.NodeReport(
                null, "CRANE-01", "L5", "SHIELDED", null, "联锁被屏蔽测试", "unit-test", null)), "unit-test");

        String dedup = "COLLISION:CRANE-01:INTERLOCK:L5_WIND";
        var first = alertRepository.findOpenByDedupKey(dedup);
        assertThat(first).isPresent();
        assertThat(first.get().riskCode).isEqualTo("URGENT");
        assertThat(first.get().statusCode).isEqualTo(AlertStatuses.PENDING_CONFIRM);

        // 重复异常上报不新建第二条告警
        service.apply(List.of(new SixLayerMonitorService.NodeReport(
                null, "CRANE-01", "L5", "SHIELDED", null, "仍然被屏蔽", "unit-test", null)), "unit-test");
        long countSameDedup = alertRepository.findAll().stream().filter(a -> dedup.equals(a.dedupKey)).count();
        assertThat(countSameDedup).isEqualTo(1L);

        mvc.perform(get("/api/v1/interlock-nodes").param("layer", "L5").param("state", "shielded"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list.length()").value(1))
                .andExpect(jsonPath("$.list[0].shielded").value(true));

        // 恢复：节点状态恢复 ACTIVE，但原告警仍处于待确认（人工闭环）
        service.apply(List.of(new SixLayerMonitorService.NodeReport(
                null, "CRANE-01", "L5", "ACTIVE", null, "已恢复", "unit-test", null)), "unit-test");
        var afterRecover = alertRepository.findById(first.get().id);
        assertThat(afterRecover).isPresent();
        assertThat(afterRecover.get().statusCode).isEqualTo(AlertStatuses.PENDING_CONFIRM);

        // 台账留痕已写入
        assertThat(service.recentEvents(50).stream().anyMatch(e -> "ACTIVE".equals(e.toState()))).isTrue();
        List<OpsEventLog> logs = opsLogRepository.recent(50, null, null, null, null, null).stream()
                .filter(l -> l.type != null && l.type.startsWith("INTERLOCK_NODE_")).toList();
        assertThat(logs).isNotEmpty();
    }

    @Test
    @DisplayName("心跳超时后节点自动判定 OFFLINE 并触发告警，恢复上报后自动重新上线")
    void heartbeatTimeoutMarksOffline() throws Exception {
        service.apply(List.of(new SixLayerMonitorService.NodeReport(
                null, "TIP-02", "L3", "ACTIVE", null, "工位空闲", "unit-test", null)), "unit-test");

        // 通过反射把 Entry 的 lastSeenAtMs 调成 60 秒前，并触发 watchdog 扫描
        java.util.Map<Object, Object> entries = (java.util.Map<Object, Object>) org.springframework.test.util.ReflectionTestUtils.getField(service, "entries");
        Object key = entries.keySet().stream().filter(k -> k.toString().contains("TIP-02")).findFirst().orElseThrow();
        Object entry = entries.get(key);
        Object old = org.springframework.test.util.ReflectionTestUtils.getField(service, "lastWatchdogScanAt");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "lastWatchdogScanAt", -10_000L);

        // 直接构造 lastSeenAtMs 较旧的 Entry 放入 map
        java.lang.reflect.Constructor<?> ctor = entry.getClass().getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        Object[] args = new Object[ctor.getParameterCount()];
        Object[] currentVals = {
                getComponent(entry, 0), getComponent(entry, 1), getComponent(entry, 2), "ACTIVE",
                false, "test", "unit-test", getComponent(entry, 7), getComponent(entry, 8),
                System.currentTimeMillis() - 120_000L, null, null
        };
        System.arraycopy(currentVals, 0, args, 0, Math.min(args.length, currentVals.length));
        entries.put(key, ctor.newInstance(args));

        service.scheduledWatchdog();
        assertThat(alertRepository.findOpenByDedupKey("COLLISION:TIP-02:INTERLOCK:L3_PROCESS")).isPresent();
        assertThat(service.list("L3", "OFFLINE", "TIP-02")).hasSize(1);
        // P1-08：心跳超时必须记录真实 ACTIVE -> OFFLINE 迁移并写入 ops_event_log
        assertThat(service.recentEvents(20)).anySatisfy(ev -> {
            assertThat(ev.nodeCode()).contains("TIP-02");
            assertThat(ev.fromState()).isEqualTo("ACTIVE");
            assertThat(ev.toState()).isEqualTo("OFFLINE");
        });
        List<OpsEventLog> timeoutOpsLogs = opsLogRepository.recent(50, null, null, "INTERLOCK_NODE_ABNORMAL", null, null);
        assertThat(timeoutOpsLogs).anyMatch(l -> l.text != null && l.text.contains("TIP-02") && l.text.contains("离线"));
    }

    private static Object getComponent(Object rec, int idx) throws Exception {
        String[] names = {"nodeCode", "deviceCode", "layerCode", "reportedState", "shieldedFlag", "detail", "source", "lastReportAt", "lastChangeAt", "lastSeenAtMs", "offlineSince", "alertId"};
        return rec.getClass().getMethod(names[idx]).invoke(rec);
    }

    @Test
    @DisplayName("模拟端点支持五种场景，机器 ingest 接口支持 X-API-Key 通道")
    void simulateEndpointAndIngestEndpoint() throws Exception {
        mvc.perform(post("/api/v1/interlock-nodes/simulate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceCode\":\"CRANE-01\",\"layer\":\"L6_MAINTENANCE\",\"scenario\":\"shielded\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shielded").value(true));

        MvcResult res = mvc.perform(post("/api/v1/ingest/interlock-node")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"plc-gw\",\"nodes\":[{\"deviceCode\":\"TIP-02\",\"layer\":\"L1_PRECONDITION\",\"state\":\"ACTIVE\",\"detail\":\"正常\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(1))
                .andReturn();
        assertThat(res.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("SCS 仅监视与记录");
    }

    @Test
    @DisplayName("只读角色访问受权限管控（ScsRoutePermissions 与 ScsCentralScope 映射）")
    void permissionsMappedToOpsCatalog() {
        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("GET", "/api/v1/interlock-nodes/overview"))
                .isEqualTo("safety:module:ops:view");
        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("POST", "/api/v1/interlock-nodes/simulate"))
                .isEqualTo("safety:module:ops:execute");
        assertThat(com.bproject.safety.config.ScsMachineRegistry.ROUTES).contains("/api/v1/ingest/interlock-node");
    }

    @Test
    @DisplayName("命名机器来源只能推送其授权 COLLISION 白名单内的设备联锁状态")
    void namedMachineSourceRestrictedToOwnedDevice() {
        var machine = org.mockito.Mockito.mock(com.bproject.safety.config.ScsMachineRegistry.Binding.class);
        org.mockito.Mockito.when(machine.owns(com.bproject.safety.config.ScsCentralScope.Root.COLLISION, "VEH-07"))
                .thenReturn(true);
        org.mockito.Mockito.when(machine.owns(com.bproject.safety.config.ScsCentralScope.Root.COLLISION, "CRANE-01"))
                .thenReturn(false);
        org.mockito.Mockito.when(machine.id()).thenReturn("named-src-test");

        try (org.mockito.MockedStatic<com.bproject.safety.config.ScsMachineRegistry> ms =
                     org.mockito.Mockito.mockStatic(com.bproject.safety.config.ScsMachineRegistry.class)) {
            ms.when(com.bproject.safety.config.ScsMachineRegistry::current).thenReturn(machine);
            var res = service.apply(List.of(
                    new SixLayerMonitorService.NodeReport(null, "VEH-07", "L4", "FAULT", null, "车辆间距异常", "named-src-test", null),
                    new SixLayerMonitorService.NodeReport(null, "CRANE-01", "L4", "FAULT", null, "越权设备", "named-src-test", null)
            ), "named-src-test");
            assertThat(res.applied()).isEqualTo(1);
            assertThat(res.ignored()).containsExactly("CRANE-01");
        }
    }

    @Test
    @DisplayName("P1-09 / P1-10 / P1-11：state=abnormal 大小写筛选命中、WS 策略注册 interlock.nodes.changed、ops-logs 不被无关日志挤空、非法 layer 返回 400")
    void filterAbnormalWsPolicyOpsLogsAndInvalidLayer() throws Exception {
        service.apply(List.of(
                new SixLayerMonitorService.NodeReport(null, "CRANE-01", "L1", "ACTIVE", false, "正常", "unit-test", null),
                new SixLayerMonitorService.NodeReport(null, "CRANE-01", "L5", "SHIELDED", true, "被屏蔽", "unit-test", null),
                new SixLayerMonitorService.NodeReport(null, "TIP-02", "L2", "FAULT", false, "信号故障", "unit-test", null)
        ), "unit-test");

        // P1-09：大小写不敏感命中 abnormal / ABNORMAL，排除 ACTIVE
        var abLower = service.list(null, "abnormal", null);
        var abUpper = service.list(null, "ABNORMAL", null);
        assertThat(abLower).isNotEmpty().hasSameSizeAs(abUpper);
        assertThat(abLower).noneMatch(n -> "ACTIVE".equals(n.state()) || "TRIPPED".equals(n.state()));
        assertThat(abLower).anyMatch(n -> "CRANE-01".equals(n.deviceCode()) && n.shielded());
        assertThat(abLower).anyMatch(n -> "TIP-02".equals(n.deviceCode()) && "FAULT".equals(n.state()));

        // P1-10：WS 策略注册 interlock.nodes.changed
        var views = com.bproject.safety.common.realtime.ScopedLiveEventPolicy.views("interlock.nodes.changed");
        assertThat(views).hasSize(1);
        assertThat(views.get(0).menu()).isEqualTo("SCS:operations");
        assertThat(views.get(0).nativePermission()).isEqualTo("safety:module:ops:view");
        var wsAuth = new com.bproject.safety.common.realtime.LiveSessionAuthorization(null, null, true);
        var opsActor = new com.bproject.safety.config.ScsLocalPolicy.Actor("u1", "op",
                java.util.Set.of("OPERATOR"), java.util.Set.of("safety:module:ops:view"), false, false, null);
        var noOpsActor = new com.bproject.safety.config.ScsLocalPolicy.Actor("u2", "guest",
                java.util.Set.of("OPERATOR"), java.util.Set.of("safety:home:map:view"), false, false, null);
        assertThat(wsAuth.permits(opsActor, "interlock.nodes.changed")).isTrue();
        assertThat(wsAuth.permits(noOpsActor, "interlock.nodes.changed")).isFalse();

        // P1-11：追加 60 条无关运维日志后，ops-logs 仍准确返回联锁事件而非被挤空
        java.time.OffsetDateTime now = java.time.OffsetDateTime.now();
        for (int i = 0; i < 60; i++) {
            opsLogRepository.append(new OpsEventLog("NOISE-" + i, now.plusSeconds(i), "12:00:00",
                    "EDGE-03", "info", "EDGE_HEARTBEAT", "heartbeat noise " + i));
        }
        mvc.perform(get("/api/v1/interlock-nodes/ops-logs").param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)));

        // P1-11：1 字符非法 layer 返回 400（不得 500 StringIndexOutOfBoundsException）
        mvc.perform(post("/api/v1/interlock-nodes/simulate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceCode\":\"CRANE-01\",\"layer\":\"X\",\"scenario\":\"shielded\"}"))
                .andExpect(status().isBadRequest());
    }
}
