package com.bproject.safety.module.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.ops.repository.EdgeEventQueueRepository;
import com.bproject.safety.module.ops.repository.InMemoryEdgeEventQueueRepository;
import com.bproject.safety.module.ops.repository.InMemoryOpsEventLogRepository;
import com.bproject.safety.module.ops.repository.OpsEventLogRepository;
import com.bproject.safety.module.ops.service.AuditLogService;
import com.bproject.safety.module.ops.service.EdgeIngestReconcileService;
import com.bproject.safety.module.personnel.service.UwbStationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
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

/**
 * ★9.6 五类断链/异常场景自动化验收测试（真实打 SCS 自己的 HTTP 接口）。
 *
 * <p>责任边界：4h 业务缓存主体在底座边缘网关（董博涵侧），SCS 负责云端接收幂等去重、
 * 时序校对与一致性核验记录。本测试只覆盖 SCS 接收侧与本机模拟行为，不替代边缘网关实测。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.security.enabled=false",
        "app.demo.seed-enabled=false",
        "app.demo.simulator-enabled=true",
        "app.edge-reconcile.max-skew-seconds=300",
        "app.edge-reconcile.future-tolerance-seconds=60",
        "app.edge-reconcile.dedup-retention-days=7"
})
@DisplayName("★9.6 五类断链/异常场景验收")
class EdgeFiveScenarioAcceptanceTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private EdgeIngestReconcileService reconcileService;
    @Autowired private AuditLogService auditLogService;
    @Autowired private OpsEventLogRepository logRepository;
    @Autowired private EdgeEventQueueRepository queueRepository;
    @Autowired private AlertRepository alertRepository;
    @Autowired private UwbStationService uwbStationService;
    @Autowired private CollisionRepository collisionRepository;

    private static String ago(long seconds) {
        return OffsetDateTime.now(ZoneId.of("Asia/Shanghai")).plusSeconds(seconds).toString();
    }

    @BeforeEach
    void reset() {
        reconcileService.resetForTest();
        auditLogService.clearMemoryForTest();
        if (logRepository instanceof InMemoryOpsEventLogRepository mem) {
            mem.clearDemoData();
        }
        if (queueRepository instanceof InMemoryEdgeEventQueueRepository q) {
            q.clearDemoData();
        }
        if (collisionRepository instanceof InMemoryCollisionRepository c) {
            c.resetDemoData();
        }
    }

    private long alertCount() {
        return alertRepository.count();
    }

    // ==================== ① 正常通信 ====================

    @Test
    @DisplayName("① 正常通信：多设备正常上报 → 数据可读、无重复告警、字段完整")
    void scenario1NormalCommunication() throws Exception {
        long alertsBefore = alertCount();

        mvc.perform(post("/api/v1/ingest/device-state")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"edge-gateway\",\"devices\":["
                                + "{\"code\":\"CRANE-01\",\"status\":\"作业中\",\"speed\":2.5,\"direction\":\"东→西\",\"communication\":\"正常\"},"
                                + "{\"code\":\"TIP-02\",\"status\":\"待机\",\"speed\":0,\"direction\":\"静止\",\"communication\":\"正常\"},"
                                + "{\"code\":\"VEH-07\",\"status\":\"运行中\",\"speed\":1.6,\"direction\":\"东→西\",\"communication\":\"正常\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(3))
                .andExpect(jsonPath("$.ignored").isEmpty())
                .andExpect(jsonPath("$.source").value("edge-gateway"));

        mvc.perform(get("/api/v1/collision/devices"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list").isArray())
                .andExpect(jsonPath("$.list[0].id").isNotEmpty())
                .andExpect(jsonPath("$.list[0].status").isNotEmpty());

        mvc.perform(get("/api/v1/collision/devices/{id}", "CRANE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("CRANE-01"))
                .andExpect(jsonPath("$.status").value("作业中"))
                .andExpect(jsonPath("$.speed").value(2.5));

        assertThat(alertCount()).isEqualTo(alertsBefore);

        mvc.perform(post("/api/v1/ingest/device-state")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"edge-gateway\",\"devices\":["
                                + "{\"code\":\"CRANE-01\",\"status\":\"作业中\",\"speed\":2.5,\"direction\":\"东→西\",\"communication\":\"正常\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(1));
        assertThat(alertCount()).isEqualTo(alertsBefore);
    }

    // ==================== ② 单设备断链 ====================

    @Test
    @DisplayName("② 单设备断链：断链设备如实判离线，其余设备完全不受影响（★9.3.2 独立会话故障隔离）")
    void scenario2SingleDeviceDisconnected() throws Exception {
        mvc.perform(post("/api/v1/ingest/uwb-station")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"uwb-bridge\",\"stations\":["
                                + "{\"stationId\":\"BS-01\",\"online\":true,\"clockSynced\":true,\"snrDb\":30,\"powerOk\":true,\"tagCount\":3},"
                                + "{\"stationId\":\"BS-02\",\"online\":true,\"clockSynced\":true,\"snrDb\":32,\"powerOk\":true,\"tagCount\":2},"
                                + "{\"stationId\":\"BS-03\",\"online\":true,\"clockSynced\":true,\"snrDb\":28,\"powerOk\":true,\"tagCount\":1}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(3));

        mvc.perform(get("/api/v1/personnel/uwb-stations"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stations").isArray())
                .andExpect(jsonPath("$.summary.total").value(3))
                .andExpect(jsonPath("$.summary.online").value(3));

        // BS-02 断链：只让 BS-01 / BS-03 继续上报
        mvc.perform(post("/api/v1/ingest/uwb-station")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"uwb-bridge\",\"stations\":["
                                + "{\"stationId\":\"BS-01\",\"online\":true,\"clockSynced\":true,\"snrDb\":31,\"powerOk\":true,\"tagCount\":3},"
                                + "{\"stationId\":\"BS-03\",\"online\":true,\"clockSynced\":true,\"snrDb\":29,\"powerOk\":true,\"tagCount\":1}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(2));

        // 其余在线设备完全不受影响
        var stations = uwbStationService.list();
        assertThat(stations).hasSize(3);
        assertThat(stations.stream().filter(s -> s.stationId().equals("BS-01")).findFirst().orElseThrow().online()).isTrue();
        assertThat(stations.stream().filter(s -> s.stationId().equals("BS-03")).findFirst().orElseThrow().online()).isTrue();

        // 断链设备绝不显示正常：上报 online=false 时如实反映
        mvc.perform(post("/api/v1/ingest/uwb-station")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"uwb-bridge\",\"stations\":["
                                + "{\"stationId\":\"BS-02\",\"online\":false,\"clockSynced\":false,\"snrDb\":0,\"powerOk\":false,\"tagCount\":0}]}"))
                .andExpect(status().isOk());

        var offline = uwbStationService.list().stream()
                .filter(s -> s.stationId().equals("BS-02")).findFirst().orElseThrow();
        assertThat(offline.online()).isFalse();
        assertThat(uwbStationService.list().stream().filter(UwbStationService.StationView::online).count()).isEqualTo(2);
    }

    // ==================== ③ 网络闪断 ====================

    @Test
    @DisplayName("③ 网络闪断：短断即恢复不误扩散；迟到/乱序帧被时序校对归类；历史告警不自动关单（★1.3.3）")
    void scenario3BriefFlap() throws Exception {
        mvc.perform(post("/api/v1/ingest/device-state")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"edge-gateway\",\"devices\":["
                                + "{\"code\":\"CRANE-01\",\"status\":\"作业中\",\"speed\":2.0,\"direction\":\"东→西\",\"communication\":\"正常\"}]}"))
                .andExpect(status().isOk());

        // 短断即恢复：恢复后立即上报新状态
        mvc.perform(post("/api/v1/ingest/device-state")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"edge-gateway\",\"devices\":["
                                + "{\"code\":\"CRANE-01\",\"status\":\"作业中\",\"speed\":2.4,\"direction\":\"东→西\",\"communication\":\"正常\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(1));
        mvc.perform(get("/api/v1/collision/devices/{id}", "CRANE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.speed").value(2.4));

        // 迟到/乱序帧被时序校对正确归类（窗口内 out_of_order_accepted，不覆盖新状态）
        var report = reconcileService.submit(new EdgeIngestReconcileService.BatchRequest(
                "edge-gateway", "FLAP-1", "EDGE-03", List.of(
                new EdgeIngestReconcileService.IngestItem("FLAP-NEW", "CRANE-01", "person-intrusion",
                        ago(-60), null, 2L, null, null),
                new EdgeIngestReconcileService.IngestItem("FLAP-LATE", "CRANE-01", "person-intrusion",
                        ago(-120), null, 1L, null, null)), 2, null, null));
        assertThat(report.items()).extracting(EdgeIngestReconcileService.ItemResult::classification)
                .containsExactly("accepted", "out_of_order_accepted");
        assertThat(report.outOfOrderCount()).isEqualTo(1);

        // ★1.3.3：历史告警保持人工确认闭环，补传核验不自动关单
        long alertsBefore = alertCount();
        reconcileService.submit(new EdgeIngestReconcileService.BatchRequest(
                "edge-gateway", "FLAP-2", "EDGE-03", List.of(
                new EdgeIngestReconcileService.IngestItem("FLAP-3", "CRANE-01", "person-intrusion",
                        ago(-30), null, 3L, null, null)), 1, null, null));
        assertThat(alertCount()).isEqualTo(alertsBefore);
    }

    // ==================== ④ 完全断网恢复补传 ====================

    @Test
    @DisplayName("④ 完全断网恢复补传：幂等去重、缺失号段准确、SHA-256 摘要、生成核验记录且耗时 ≤5min")
    void scenario4FullOutageReplay() throws Exception {
        var items = List.of(
                new EdgeIngestReconcileService.IngestItem("OUT-1", "CRANE-01", "person-intrusion",
                        ago(-300), ago(-10), 1L, "OUTAGE-B1", Map.of("fence", "FENCE-001")),
                new EdgeIngestReconcileService.IngestItem("OUT-2", "CRANE-01", "person-intrusion",
                        ago(-240), ago(-10), 2L, "OUTAGE-B1", Map.of("fence", "FENCE-001")),
                new EdgeIngestReconcileService.IngestItem("OUT-5", "VEH-07", "collision-risk",
                        ago(-60), ago(-10), 5L, "OUTAGE-B1", Map.of("distance", 3.6)));

        String body = mapper.writeValueAsString(new EdgeIngestReconcileService.BatchRequest(
                "edge-gateway", "OUTAGE-B1", "EDGE-03", items, 5, null, ago(-1)));

        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batchId").value("OUTAGE-B1"))
                .andExpect(jsonPath("$.expectedCount").value(5))
                .andExpect(jsonPath("$.receivedCount").value(3))
                .andExpect(jsonPath("$.acceptedCount").value(3))
                .andExpect(jsonPath("$.duplicateCount").value(0))
                .andExpect(jsonPath("$.missingCount").value(2))
                .andExpect(jsonPath("$.missingRanges[0]").value("3-4"))
                .andExpect(jsonPath("$.payloadDigest").isNotEmpty())
                .andExpect(jsonPath("$.replayDurationMs").isNumber())
                .andExpect(jsonPath("$.slaMet").value(true));

        // 同一批次重复投递：全部 duplicate，0 副作用
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicateCount").value(3))
                .andExpect(jsonPath("$.acceptedCount").value(0));

        // 生成一致性核验记录并可读回
        mvc.perform(get("/api/v1/edge/reconcile/batches/{batchId}", "OUTAGE-B1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batchId").value("OUTAGE-B1"))
                .andExpect(jsonPath("$.consistent").isBoolean());

        var report = reconcileService.find("OUTAGE-B1").orElseThrow();
        assertThat(report.replayDurationMs()).isLessThanOrEqualTo(300_000L);
        assertThat(report.slaMet()).isTrue();
        assertThat(report.payloadDigest()).hasSize(64);
    }

    // ==================== ⑤ 异常报文 ====================

    @Test
    @DisplayName("⑤ 异常报文：畸形 JSON / 缺必填 / 非法坐标 / 未来时间 / 非法类型 → 4xx 或按条拒绝，绝不整批 500、不写脏告警")
    void scenario5MalformedPayloads() throws Exception {
        long alertsBefore = alertCount();

        // 畸形 JSON → 400
        mvc.perform(post("/api/v1/ingest/device-state")
                        .contentType(MediaType.APPLICATION_JSON).content("{not-json"))
                .andExpect(status().isBadRequest());

        // 缺必填字段（无 code）→ 按条忽略，不 500
        mvc.perform(post("/api/v1/ingest/device-state")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"edge-gateway\",\"devices\":[{\"status\":\"作业中\",\"speed\":1.0}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(0))
                .andExpect(jsonPath("$.ignored[0]").value("<empty>"));

        // 未知设备编码 → 忽略，不新建设备
        mvc.perform(post("/api/v1/ingest/device-state")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"edge-gateway\",\"devices\":[{\"code\":\"NOT-EXIST-999\",\"status\":\"作业中\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(0))
                .andExpect(jsonPath("$.ignored[0]").value("NOT-EXIST-999"));

        // 非法坐标：越界百分比被服务端 clamp 到 0~100 边界，不写脏值、不 500
        mvc.perform(post("/api/v1/ingest/device-state")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"edge-gateway\",\"devices\":["
                                + "{\"code\":\"CRANE-01\",\"status\":\"作业中\",\"x\":99999,\"y\":-50}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(1));
        mvc.perform(get("/api/v1/collision/devices/{id}", "CRANE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.x").value(100.0))
                .andExpect(jsonPath("$.y").value(0.0));

        // 非法类型（speed 为字符串）→ 400
        mvc.perform(post("/api/v1/ingest/device-state")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"edge-gateway\",\"devices\":[{\"code\":\"CRANE-01\",\"speed\":\"fast\"}]}"))
                .andExpect(status().isBadRequest());

        // 未来时间漂移 + 缺 occurredAt + 非法时间 → 按条拒绝，整批仍 200
        String mixed = mapper.writeValueAsString(new EdgeIngestReconcileService.BatchRequest(
                "edge-gateway", "BAD-B1", "EDGE-03", List.of(
                new EdgeIngestReconcileService.IngestItem("BAD-FUTURE", "CRANE-01", "person-intrusion",
                        ago(7200), null, 1L, null, null),
                new EdgeIngestReconcileService.IngestItem("BAD-NO-TIME", "CRANE-01", "person-intrusion",
                        null, null, 2L, null, null),
                new EdgeIngestReconcileService.IngestItem("BAD-TIME-FMT", "CRANE-01", "person-intrusion",
                        "not-a-time", null, 3L, null, null),
                new EdgeIngestReconcileService.IngestItem("GOOD-1", "CRANE-01", "person-intrusion",
                        ago(-60), null, 4L, null, null)), 4, null, null));
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .contentType(MediaType.APPLICATION_JSON).content(mixed))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rejectedCount").value(3))
                .andExpect(jsonPath("$.acceptedCount").value(1))
                .andExpect(jsonPath("$.items[0].classification").value("rejected_future"))
                .andExpect(jsonPath("$.items[1].classification").value("rejected_invalid"))
                .andExpect(jsonPath("$.items[2].classification").value("rejected_invalid"))
                .andExpect(jsonPath("$.items[3].classification").value("accepted"));

        // 空批次 → 400
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"items\":[]}"))
                .andExpect(status().isBadRequest());

        // 有效状态未被污染
        mvc.perform(get("/api/v1/collision/devices/{id}", "CRANE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("CRANE-01"));

        // 异常报文不写脏告警
        assertThat(alertCount()).isEqualTo(alertsBefore);
    }
}
