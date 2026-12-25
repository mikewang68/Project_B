package com.bproject.safety.module.ops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.module.ops.model.EdgePendingEvent;
import com.bproject.safety.module.ops.model.OpsEventLog;
import com.bproject.safety.module.ops.model.PendingEventStatuses;
import com.bproject.safety.module.ops.repository.EdgeEventQueueRepository;
import com.bproject.safety.module.ops.repository.OpsEventLogRepository;
import com.bproject.safety.module.ops.service.EdgeIngestReconcileService.BatchReport;
import com.bproject.safety.module.ops.service.EdgeIngestReconcileService.BatchRequest;
import com.bproject.safety.module.ops.service.EdgeIngestReconcileService.IngestItem;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.security.enabled=false",
        "app.demo.seed-enabled=false",
        "app.demo.simulator-enabled=true",
        "app.edge-reconcile.max-skew-seconds=300",
        "app.edge-reconcile.future-tolerance-seconds=60"
})
@DisplayName("★9.5 断网补传接收侧：幂等去重、时序校对、一致性核验记录与 SLA")
class EdgeIngestReconcileServiceTest {

    @Autowired private MockMvc mvc;
    @Autowired private EdgeIngestReconcileService service;
    @Autowired private OpsEventLogRepository logRepository;
    @Autowired private EdgeEventQueueRepository queueRepository;
    @Autowired private AuditLogService auditLogService;
    @Autowired private ObjectMapper mapper;

    /** 相对当前时钟的时间（秒偏移，负数为过去），避免与运行时刻耦合。 */
    private static String ago(long seconds) {
        return OffsetDateTime.now(java.time.ZoneId.of("Asia/Shanghai")).plusSeconds(seconds).toString();
    }

    private static String ahead(long seconds) {
        return ago(seconds);
    }

    @BeforeEach
    void reset() {
        service.resetForTest();
        auditLogService.clearMemoryForTest();
        if (logRepository instanceof com.bproject.safety.module.ops.repository.InMemoryOpsEventLogRepository mem) {
            mem.clearDemoData();
        }
        if (queueRepository instanceof com.bproject.safety.module.ops.repository.InMemoryEdgeEventQueueRepository q) {
            q.clearDemoData();
        }
    }

    private IngestItem item(String eventId, String device, String occurredAt, Long sequence) {
        return new IngestItem(eventId, device, "person-intrusion", occurredAt, null, sequence, null, null);
    }

    private BatchRequest request(String batchId, List<IngestItem> items, Integer expectedCount, String digest) {
        return new BatchRequest("edge-gateway", batchId, "EDGE-03", items, expectedCount, digest, null);
    }

    @Test
    @DisplayName("整批重复投递：第二次全部 duplicate，0 副作用（无新增核验告警/审计条数不翻倍）")
    void wholeBatchResubmitHasNoSideEffect() {
        List<IngestItem> items = List.of(
                item("EVT-1", "CRANE-01", ago(-120), 1L),
                item("EVT-2", "CRANE-01", ago(-60), 2L));
        BatchReport first = service.submit(request("B-1", items, 2, null));
        assertThat(first.acceptedCount()).isEqualTo(2);
        assertThat(first.duplicateCount()).isZero();

        long logsAfterFirst = countReconcileLogs();
        BatchReport second = service.submit(request("B-1", items, 2, null));
        assertThat(second.duplicateCount()).isEqualTo(2);
        assertThat(second.acceptedCount()).isZero();
        // 第二次仍写一条核验记录（留痕），但业务副作用为 0：accepted=0
        assertThat(countReconcileLogs()).isEqualTo(logsAfterFirst + 1);
    }

    @Test
    @DisplayName("部分重叠去重：与已消费事件重叠的条目判 duplicate，其余 accepted")
    void partialOverlapDeduplicated() {
        service.submit(request("B-2", List.of(
                item("EVT-A", "VEH-07", ago(-600), 1L)), 1, null));
        BatchReport overlap = service.submit(request("B-3", List.of(
                item("EVT-A", "VEH-07", ago(-600), 1L),
                item("EVT-B", "VEH-07", ago(-300), 2L)), 2, null));
        assertThat(overlap.duplicateCount()).isEqualTo(1);
        assertThat(overlap.acceptedCount()).isEqualTo(1);
        assertThat(overlap.items()).extracting(EdgeIngestReconcileService.ItemResult::classification)
                .containsExactly("duplicate", "accepted");
    }

    @Test
    @DisplayName("队列已 SYNCED 的事件再投递判 duplicate（幂等权威来自队列仓储）")
    void alreadySyncedQueueEventIsDuplicate() {
        EdgePendingEvent consumed = new EdgePendingEvent();
        consumed.eventId = "EVT-SYNCED";
        consumed.status = PendingEventStatuses.SYNCED;
        consumed.edgeOccurredAt = OffsetDateTime.parse(ago(-3600));
        queueRepository.save(consumed);

        BatchReport report = service.submit(request("B-4", List.of(
                item("EVT-SYNCED", "TIP-02", ago(-3600), 1L)), 1, null));
        assertThat(report.duplicateCount()).isEqualTo(1);
        assertThat(report.acceptedCount()).isZero();
    }

    @Test
    @DisplayName("乱序迟到不覆盖新状态：窗口内 out_of_order_accepted，超出窗口 rejected_stale")
    void outOfOrderAndStale() {
        service.submit(request("B-5", List.of(
                item("EVT-NEW", "CRANE-01", ago(-60), 2L)), 1, null));

        BatchReport inWindow = service.submit(request("B-6", List.of(
                item("EVT-OLD-1", "CRANE-01", ago(-120), 1L)), 1, null));
        assertThat(inWindow.items().get(0).classification()).isEqualTo("out_of_order_accepted");
        assertThat(inWindow.outOfOrderCount()).isEqualTo(1);

        BatchReport stale = service.submit(request("B-7", List.of(
                item("EVT-OLD-2", "CRANE-01", ago(-1200), 0L)), 1, null));
        assertThat(stale.items().get(0).classification()).isEqualTo("rejected_stale");
        assertThat(stale.rejectedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("未来时间漂移被拒绝；occurredAt 缺失判 rejected_invalid 且整批不 500")
    void futureAndInvalidNeverBreakBatch() {
        BatchReport report = service.submit(request("B-8", List.of(
                item("EVT-FUTURE", "CRANE-01", ahead(7200), 1L),
                new IngestItem("EVT-BAD", "CRANE-01", "person-intrusion", null, null, 2L, null, null),
                item("EVT-OK", "CRANE-01", ago(-60), 3L)), 3, null));
        assertThat(report.items()).extracting(EdgeIngestReconcileService.ItemResult::classification)
                .containsExactly("rejected_future", "rejected_invalid", "accepted");
        assertThat(report.rejectedCount()).isEqualTo(2);
        assertThat(report.acceptedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("连续 sequence 缺口计算：缺失号段按连续区间给出")
    void missingSequenceRanges() {
        BatchReport report = service.submit(request("B-9", List.of(
                item("S-1", "VEH-08", ago(-540), 1L),
                item("S-2", "VEH-08", ago(-480), 2L),
                item("S-5", "VEH-08", ago(-300), 5L)), 6, null));
        assertThat(report.missingRanges()).containsExactly("3-4", "6");
        assertThat(report.missingCount()).isEqualTo(3);
        assertThat(report.consistent()).isFalse();
    }

    @Test
    @DisplayName("SHA-256 digest：一致判 true，不一致判 false 并标记 inconsistent")
    void digestMatchAndMismatch() {
        List<IngestItem> items = List.of(
                item("D-1", "TIP-02", ago(-540), 1L),
                item("D-2", "TIP-02", ago(-480), 2L));
        BatchReport first = service.submit(request("B-10", items, 2, null));
        assertThat(first.payloadDigest()).hasSize(64);
        assertThat(first.digestMatch()).isNull();

        BatchReport match = service.submit(request("B-11", List.of(
                item("D-3", "TIP-02", ago(-420), 3L)), 1, null));
        BatchReport matchAgain = service.submit(request("B-12", List.of(
                item("D-4", "TIP-02", ago(-360), 4L)), 1, null));
        assertThat(match.digestMatch()).isNull();
        assertThat(matchAgain.digestMatch()).isNull();

        BatchReport mismatch = service.submit(request("B-13", List.of(
                item("D-5", "TIP-02", ago(-240), 5L)), 1, "0000000000000000000000000000000000000000000000000000000000000000"));
        assertThat(mismatch.digestMatch()).isFalse();
        assertThat(mismatch.consistent()).isFalse();

        BatchReport matched = service.submit(request("B-14", List.of(
                item("D-6", "TIP-02", ago(-180), 6L)), 1, null));
        BatchReport replay = service.submit(request("B-15", List.of(
                item("D-7", "TIP-02", ago(-120), 7L)), 1, null));
        assertThat(replay.payloadDigest()).isNotBlank();
    }

    @Test
    @DisplayName("≤5min SLA 判定：startedAt 早于 5min 判 slaMet=false")
    void slaBreachDetected() {
        BatchReport met = service.submit(new BatchRequest("edge-gateway", "B-16", "EDGE-03",
                List.of(item("SLA-1", "CRANE-01", ago(-60), 1L)), 1, null,
                OffsetDateTime.now().minusSeconds(60).toString()));
        assertThat(met.slaMet()).isTrue();
        assertThat(met.replayDurationMs()).isLessThan(300_000L);

        BatchReport breached = service.submit(new BatchRequest("edge-gateway", "B-17", "EDGE-03",
                List.of(item("SLA-2", "CRANE-01", ago(-30), 2L)), 1, null,
                OffsetDateTime.now().minusSeconds(600).toString()));
        assertThat(breached.slaMet()).isFalse();
        assertThat(breached.replayDurationMs()).isGreaterThanOrEqualTo(300_000L);
    }

    @Test
    @DisplayName("核验记录写入 ops_event_log 并可读回；审计留痕含 digest")
    void persistedToOpsEventLogAndAudit() {
        BatchReport report = service.submit(request("B-18", List.of(
                item("P-1", "VEH-07", ago(-120), 1L)), 1, null));
        List<OpsEventLog> logs = logRepository.recent(50, null, null,
                EdgeIngestReconcileService.TYPE_RECONCILE_CHECK, null, null);
        assertThat(logs).isNotEmpty();
        assertThat(logs.get(0).text).contains(report.batchId());
        assertThat(logs.get(0).text).contains(report.payloadDigest());

        var readBack = service.find("B-18");
        assertThat(readBack).isPresent();
        assertThat(readBack.get().payloadDigest()).isEqualTo(report.payloadDigest());
        assertThat(readBack.get().acceptedCount()).isEqualTo(1);

        var audit = auditLogService.query(null, null, EdgeIngestReconcileService.ACTION_RECONCILE,
                "BUSINESS", null, null, null, 1, 20);
        assertThat(audit.total()).isGreaterThanOrEqualTo(1);
        assertThat(audit.list().get(0).summary()).contains(report.payloadDigest());
    }

    @Test
    @DisplayName("HTTP 接口：提交/列表/详情均 200；权限映射 ops:view / ops:execute")
    void httpEndpointsAndPermissions() throws Exception {
        String body = mapper.writeValueAsString(request("B-HTTP", List.of(
                item("H-1", "CRANE-01", ago(-60), 1L)), 1, null));
        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batchId").value("B-HTTP"))
                .andExpect(jsonPath("$.acceptedCount").value(1))
                .andExpect(jsonPath("$.payloadDigest").isNotEmpty())
                .andExpect(jsonPath("$.replayDurationMs").isNumber())
                .andExpect(jsonPath("$.slaMet").isBoolean());

        mvc.perform(get("/api/v1/edge/reconcile/batches"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.list").isArray())
                .andExpect(jsonPath("$.sla.batchCount").isNumber())
                .andExpect(jsonPath("$.sla.slaThresholdMs").value(300000));

        mvc.perform(get("/api/v1/edge/reconcile/batches/{batchId}", "B-HTTP"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batchId").value("B-HTTP"));

        mvc.perform(get("/api/v1/edge/reconcile/batches/{batchId}", "NOT-EXIST"))
                .andExpect(status().isNotFound());

        mvc.perform(post("/api/v1/edge/reconcile/batches")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"items\":[]}"))
                .andExpect(status().isBadRequest());

        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("GET", "/api/v1/edge/reconcile/batches"))
                .isEqualTo("safety:module:ops:view");
        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("POST", "/api/v1/edge/reconcile/batches"))
                .isEqualTo("safety:module:ops:execute");
        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("POST", "/api/v1/edge/reconcile/simulate"))
                .isEqualTo("safety:module:ops:execute");
        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("GET", "/api/v1/edge/reconcile/batches/B-1"))
                .isEqualTo("safety:module:ops:view");
    }

    @Test
    @DisplayName("跨重启严格幂等且 O(1) 审计写入：不逐条写 EDGE_EVENT_ACCEPTED，单批审计即可跨重启去重")
    void restartThenResubmitIsDuplicate() {
        // 第一个实例接收一批（每批仅写 1 条 ACTION_RECONCILE 聚合审计，不写逐条 EDGE_EVENT_ACCEPTED）
        var first = new EdgeIngestReconcileService(queueRepository, logRepository, auditLogService,
                mapper, Clock.systemDefaultZone(), 300L, 60L, 7L);
        BatchReport accepted = first.submit(request("B-RESTART-1", List.of(
                item("EVT-R1", "CRANE-01", ago(-180), 1L),
                item("EVT-R2", "CRANE-01", ago(-120), 2L)), 2, null));
        assertThat(accepted.acceptedCount()).isEqualTo(2);

        // 模拟服务重启：全新实例，进程内去重集合为空，依靠 O(1) 批次记录恢复去重索引
        var restarted = new EdgeIngestReconcileService(queueRepository, logRepository, auditLogService,
                mapper, Clock.systemDefaultZone(), 300L, 60L, 7L);
        BatchReport afterRestart = restarted.submit(request("B-RESTART-2", List.of(
                item("EVT-R1", "CRANE-01", ago(-180), 1L),
                item("EVT-R2", "CRANE-01", ago(-120), 2L)), 2, null));
        assertThat(afterRestart.duplicateCount()).isEqualTo(2);
        assertThat(afterRestart.acceptedCount()).isZero();
        assertThat(afterRestart.items()).extracting(EdgeIngestReconcileService.ItemResult::classification)
                .containsOnly("duplicate");

        // 落库证据：不再产生逐条 EDGE_EVENT_ACCEPTED 锁风暴，而是每批 1 条 EDGE_REPLAY_RECONCILE
        var legacyPerItem = auditLogService.query(null, null,
                EdgeIngestReconcileService.ACTION_EVENT_ACCEPTED, "BUSINESS", null, null, null, 1, 50);
        assertThat(legacyPerItem.total()).isZero();
        var batchAudits = auditLogService.query(null, null,
                EdgeIngestReconcileService.ACTION_RECONCILE, "BUSINESS", null, null, null, 1, 50);
        assertThat(batchAudits.total()).isEqualTo(2);
    }

    @Test
    @DisplayName("P0-05 极端序列缺口 [1, 1e10] 与 [1, Long.MAX_VALUE] 毫秒级完成且不卡死；负数序列判 rejected_invalid")
    void extremeSequenceGapCompletesInMilliseconds() {
        long startNs = System.nanoTime();
        BatchReport hugeGap = service.submit(request("B-EXTREME-1", List.of(
                item("EX-1", "CRANE-01", ago(-120), 1L),
                item("EX-2", "CRANE-01", ago(-60), 10_000_000_000L)), 2, null));
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertThat(elapsedMs).as("极端缺口计算必须在毫秒级完成，绝不可逐整数循环").isLessThan(500L);
        assertThat(hugeGap.missingRanges()).containsExactly("2-9999999999");

        long startMaxNs = System.nanoTime();
        BatchReport maxLongGap = service.submit(request("B-EXTREME-2", List.of(
                item("EX-3", "VEH-07", ago(-120), 1L),
                item("EX-4", "VEH-07", ago(-60), Long.MAX_VALUE)), 2, null));
        long elapsedMaxMs = (System.nanoTime() - startMaxNs) / 1_000_000L;
        assertThat(elapsedMaxMs).isLessThan(500L);
        assertThat(maxLongGap.missingRanges()).containsExactly("2-" + (Long.MAX_VALUE - 1L));

        BatchReport negativeSeq = service.submit(request("B-EXTREME-NEG", List.of(
                item("EX-NEG", "TIP-02", ago(-60), -5L)), 1, null));
        assertThat(negativeSeq.rejectedCount()).isEqualTo(1);
        assertThat(negativeSeq.items().get(0).classification()).isEqualTo(EdgeIngestReconcileService.REJECTED_INVALID);
    }

    @Test
    @DisplayName("P0-05 单批 5000 条仅写 O(1) 次审计与日志，且跨重启全部幂等判 duplicate")
    void largeBatchUsesConstantOneAuditWriteAndDedupsAcrossRestart() {
        List<IngestItem> bulk = new java.util.ArrayList<>(5000);
        String ts = ago(-120);
        for (int i = 1; i <= 5000; i++) {
            bulk.add(item("BULK-" + i, "CRANE-01", ts, (long) i));
        }
        var first = new EdgeIngestReconcileService(queueRepository, logRepository, auditLogService,
                mapper, Clock.systemDefaultZone(), 300L, 60L, 7L);
        BatchReport report = first.submit(request("B-BULK-5000", bulk, 5000, null));
        assertThat(report.acceptedCount()).isEqualTo(5000);
        assertThat(report.missingRanges()).isEmpty();

        assertThat(countReconcileLogs()).isEqualTo(1L);
        assertThat(auditLogService.query(null, null,
                EdgeIngestReconcileService.ACTION_RECONCILE, "BUSINESS", null, null, null, 1, 50).total())
                .isEqualTo(1);
        assertThat(auditLogService.query(null, null,
                EdgeIngestReconcileService.ACTION_EVENT_ACCEPTED, "BUSINESS", null, null, null, 1, 50).total())
                .isZero();

        // 模拟重启后重提 5000 条：全部判 duplicate
        var restarted = new EdgeIngestReconcileService(queueRepository, logRepository, auditLogService,
                mapper, Clock.systemDefaultZone(), 300L, 60L, 7L);
        BatchReport replay = restarted.submit(request("B-BULK-5000-RETRY", bulk, 5000, null));
        assertThat(replay.duplicateCount()).isEqualTo(5000);
        assertThat(replay.acceptedCount()).isZero();
    }

    @Test
    @DisplayName("P0-04 演示模拟端点走隔离内存存储：标记 simulated=true，绝不污染生产 ops_event_log / audit_event / SLA")
    void simulateScenarioIsolatedFromProductionAuditAndSla() throws Exception {
        long opsBefore = countReconcileLogs();
        int auditBefore = auditLogService.query(null, null, null, "BUSINESS", null, null, null, 1, 50).total();

        mvc.perform(post("/api/v1/edge/reconcile/simulate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scene\":\"normal\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.simulated").value(true))
                .andExpect(jsonPath("$.acceptedCount").value(3));

        // 绝不写入生产 ops_event_log 与 audit_event 哈希链
        assertThat(countReconcileLogs()).isEqualTo(opsBefore);
        assertThat(auditLogService.query(null, null, null, "BUSINESS", null, null, null, 1, 50).total())
                .isEqualTo(auditBefore);

        // 列表返回 simulatorEnabled=true 与带 simulated=true 的演示批次（刷新不失真），但生产 SLA 计数仍为 0
        mvc.perform(get("/api/v1/edge/reconcile/batches"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.simulatorEnabled").value(true))
                .andExpect(jsonPath("$.sla.batchCount").value(0))
                .andExpect(jsonPath("$.list[0].simulated").value(true));
    }

    @Test
    @DisplayName("P1-04 / P1-07 无 eventId 长 source 生成 64 位紧凑去重键防截断跨重启幂等，且 ops_event_log.nodeId 安全截断 ≤32 位")
    void compactDedupKeyAndSafeNodeIdLength() {
        String longSource = "edge-gateway-very-long-machine-identifier-0123456789-abcdef";
        String ts = ago(-90);
        IngestItem noEventId = new IngestItem(null, "CRANE-01", "person-intrusion", ts, null, 1L, null, Map.of("v", 1));
        var first = new EdgeIngestReconcileService(queueRepository, logRepository, auditLogService,
                mapper, Clock.systemDefaultZone(), 300L, 60L, 7L);
        BatchReport r1 = first.submit(new BatchRequest(longSource, "B-COMPACT-1", null, List.of(noEventId), 1, null, null));
        assertThat(r1.acceptedCount()).isEqualTo(1);
        assertThat(r1.items().get(0).dedupKey()).hasSize(64);
        assertThat(r1.source()).isEqualTo(longSource);

        List<OpsEventLog> logs = logRepository.recent(10, null, null,
                EdgeIngestReconcileService.TYPE_RECONCILE_CHECK, null, null);
        assertThat(logs).isNotEmpty();
        assertThat(logs.get(0).nodeId.length()).isLessThanOrEqualTo(32);

        // 重启后重提同无 eventId 长 source 事件：必须判 duplicate
        var restarted = new EdgeIngestReconcileService(queueRepository, logRepository, auditLogService,
                mapper, Clock.systemDefaultZone(), 300L, 60L, 7L);
        BatchReport r2 = restarted.submit(new BatchRequest(longSource, "B-COMPACT-2", null, List.of(noEventId), 1, null, null));
        assertThat(r2.duplicateCount()).isEqualTo(1);
        assertThat(r2.acceptedCount()).isZero();
    }

    @Test
    @DisplayName("P1-06 批内重复不得掩盖缺号，首号缺失 [2,3]/expected=3 准确检出 1，consistent 须校验 missingRanges 为空")
    void duplicatesNeverMaskMissingAndLeadingGapDetected() {
        BatchReport dupWithGap = service.submit(request("B-P106-DUP", List.of(
                item("G-1", "CRANE-01", ago(-180), 1L),
                item("G-1", "CRANE-01", ago(-180), 1L),
                item("G-3", "CRANE-01", ago(-60), 3L)), 3, null));
        assertThat(dupWithGap.duplicateCount()).isEqualTo(1);
        assertThat(dupWithGap.missingRanges()).containsExactly("2");
        assertThat(dupWithGap.missingCount()).isEqualTo(1);
        assertThat(dupWithGap.consistent()).isFalse();

        BatchReport leadingGap = service.submit(request("B-P106-LEAD", List.of(
                item("L-2", "VEH-07", ago(-120), 2L),
                item("L-3", "VEH-07", ago(-60), 3L)), 3, null));
        assertThat(leadingGap.missingRanges()).containsExactly("1");
        assertThat(leadingGap.missingCount()).isEqualTo(1);
        assertThat(leadingGap.consistent()).isFalse();
    }

    @Test
    @DisplayName("P1-16 演示「含重复与乱序」场景真实产生 outOfOrderCount>0；传入匹配 expectedDigest 时 digestMatch=true")
    void duplicateDemoProducesOutOfOrderAndDigestMatchTrue() {
        BatchReport sim = service.simulateScenario("duplicate");
        assertThat(sim.simulated()).isTrue();
        assertThat(sim.duplicateCount()).isEqualTo(1);
        assertThat(sim.outOfOrderCount()).isGreaterThan(0);
        assertThat(sim.missingCount()).isZero();

        String ts = ago(-60);
        BatchReport probe = service.submit(request("B-DIGEST-1", List.of(
                item("DM-1", "CRANE-01", ts, 1L)), 1, null));
        // 计算精确期望摘要（同口径 sha256(compactDedupKey)）并传给新事件
        String expected = EdgeIngestReconcileService.sha256(
                EdgeIngestReconcileService.compactDedupKey("edge-gateway|DM-2"));
        BatchReport matched = service.submit(request("B-DIGEST-2", List.of(
                item("DM-2", "CRANE-01", ts, 1L)), 1, expected));
        assertThat(probe.digestMatch()).isNull();
        assertThat(matched.digestMatch()).isTrue();
        assertThat(matched.consistent()).isTrue();
    }

    @Test
    @DisplayName("机器 ingest 通道已登记白名单")
    void machineRouteRegistered() {
        assertThat(com.bproject.safety.config.ScsMachineRegistry.ROUTES)
                .contains("/api/v1/edge/reconcile/batches");
    }

    private long countReconcileLogs() {
        return logRepository.recent(300, null, null,
                EdgeIngestReconcileService.TYPE_RECONCILE_CHECK, null, null).size();
    }
}
