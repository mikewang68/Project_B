package com.bproject.safety.module.ops.service;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.module.ops.model.EdgePendingEvent;
import com.bproject.safety.module.ops.model.OpsEventLog;
import com.bproject.safety.module.ops.model.PendingEventStatuses;
import com.bproject.safety.module.ops.repository.EdgeEventQueueRepository;
import com.bproject.safety.module.ops.repository.InMemoryOpsEventLogRepository;
import com.bproject.safety.module.ops.repository.OpsEventLogRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * ★9.5 断网补传接收侧：幂等去重、时序校对与一致性核验记录。
 *
 * <p>责任边界（偏离底稿已定）：4h 业务缓存主体在底座边缘网关（董博涵侧）；
 * 本服务只承担云端接收侧的幂等去重、时序校对、补传时延统计与一致性核验记录。
 * 严格只读边界：不产生任何控制指令（★1.3.1），本服务只做校验、去重、留痕与查询。</p>
 *
 * <p>持久化复用既有存储，绝不新建表：核验记录写入 {@link OpsEventLogRepository}
 * （ops_event_log，type=EDGE_RECONCILE_CHECK，text 存完整指标 JSON），
 * 并写一条防篡改审计记录（action=EDGE_REPLAY_RECONCILE）。</p>
 *
 * <p>幂等保证：重复投递只计入 duplicate，**不重复触发告警、不重复产生任何业务副作用**。
 * 单条坏数据只影响该条（rejected_invalid），绝不让整批 500。
 * 去重键统一经 SHA-256 归一化为固定 64 位十六进制串，避免超长键落库截断；进程内去重表与设备基线均带容量上限与按天淘汰，
 * 单机重启由 ops_event_log / audit_event 批次记录恢复（多副本部署建议按 nodeId 粘性路由或接入共享缓存）。</p>
 */
@Service
public class EdgeIngestReconcileService {

    private static final Logger log = LoggerFactory.getLogger(EdgeIngestReconcileService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");

    /** 核验记录在 ops_event_log 中的稳定事件类型。 */
    public static final String TYPE_RECONCILE_CHECK = "EDGE_RECONCILE_CHECK";
    /** 历史单条事件接收留痕动作码（保留常量仅作跨重启读回向后兼容；新版本改为单批 O(1) 聚合落库）。 */
    public static final String ACTION_EVENT_ACCEPTED = "EDGE_EVENT_ACCEPTED";
    /** 审计动作码（每批 O(1) 写入一条含批次去重索引的防篡改审计记录）。 */
    public static final String ACTION_RECONCILE = "EDGE_REPLAY_RECONCILE";
    /** 补传完成默认 SLA：≤5min（可通过 app.edge-reconcile.sla-ms 覆盖）。 */
    public static final long SLA_MS = 300_000L;
    private static final int DEFAULT_MAX_MEMORY_REPORTS = 200;
    private static final int DEFAULT_MAX_MEMORY_DEDUP_KEYS = 100_000;
    private static final int DEFAULT_MAX_TRACKED_DEVICES = 10_000;
    private static final int DEFAULT_MAX_CACHED_ITEMS = 200;
    private static final int MAX_SIMULATED_REPORTS = 50;
    private static final int MAX_MISSING_RANGES = 10;

    public static final String ACCEPTED = "accepted";
    public static final String DUPLICATE = "duplicate";
    public static final String OUT_OF_ORDER_ACCEPTED = "out_of_order_accepted";
    public static final String REJECTED_STALE = "rejected_stale";
    public static final String REJECTED_FUTURE = "rejected_future";
    public static final String REJECTED_INVALID = "rejected_invalid";

    private final EdgeEventQueueRepository queueRepository;
    private final OpsEventLogRepository logRepository;
    private final AuditLogService auditLogService;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final long maxSkewSeconds;
    private final long futureToleranceSeconds;
    /** 跨重启去重键保留天数（app.edge-reconcile.dedup-retention-days，默认 7）。 */
    private final long dedupRetentionDays;
    /** 补传完成 SLA 阈值毫秒（app.edge-reconcile.sla-ms，默认 300000）。 */
    private final long slaMs;
    /** 进程内有界容量配置，消除长期运行 OOM 风险。 */
    private final int maxMemoryReports;
    private final int maxMemoryDedupKeys;
    private final int maxTrackedDevices;
    private final int maxCachedItemsPerReport;
    /** 内存临界区锁（仅保护内存索引更新，绝不在锁内执行数据库写入）。 */
    private final Object stateLock = new Object();
    /** 已成功完成历史去重键加载的作用域集合（加载成功才标记，瞬时异常自动重试）。 */
    private final Set<String> loadedScopes = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final String UNSCOPED_NS = "UNSCOPED";
    private static final String GLOBAL_NS = "GLOBAL";
    private static final String DENY_NS = "DENY";

    private record ScopedBatchReport(String scopeNs, BatchReport report) {}

    /** 每设备最近已接收的 occurredAt（按作用域隔离，带上限淘汰）。 */
    private final Map<String, OffsetDateTime> latestByDevice = new ConcurrentHashMap<>();
    /** 批次核验记录内存索引（按租户作用域隔离 + 有界，大批量 items 裁剪防 OOM）。 */
    private final Map<String, ScopedBatchReport> reports = new ConcurrentHashMap<>();
    /** 已接收的去重键及其接收时间戳（按作用域隔离 + 按保留天数过期淘汰 + 容量上限保护）。 */
    private final Map<String, Long> acceptedKeys = new ConcurrentHashMap<>();
    /** 演示模拟独立内存存储（按租户作用域隔离）：绝不写入生产 ops_event_log 与防篡改 audit_event 哈希链。 */
    private final Map<String, ScopedBatchReport> simulatedReports = new ConcurrentHashMap<>();
    private final Map<String, Long> simulatedAcceptedKeys = new ConcurrentHashMap<>();
    private final Map<String, OffsetDateTime> simulatedLatestByDevice = new ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate attributionJdbc;

    @org.springframework.beans.factory.annotation.Autowired
    public EdgeIngestReconcileService(EdgeEventQueueRepository queueRepository,
                                      OpsEventLogRepository logRepository,
                                      AuditLogService auditLogService,
                                      ObjectMapper mapper,
                                      Clock clock,
                                      @Value("${app.edge-reconcile.max-skew-seconds:300}") long maxSkewSeconds,
                                      @Value("${app.edge-reconcile.future-tolerance-seconds:60}") long futureToleranceSeconds,
                                      @Value("${app.edge-reconcile.dedup-retention-days:7}") long dedupRetentionDays,
                                      @Value("${app.edge-reconcile.sla-ms:300000}") long slaMs,
                                      @Value("${app.edge-reconcile.max-memory-reports:200}") int maxMemoryReports,
                                      @Value("${app.edge-reconcile.max-memory-dedup-keys:100000}") int maxMemoryDedupKeys,
                                      @Value("${app.edge-reconcile.max-tracked-devices:10000}") int maxTrackedDevices,
                                      @Value("${app.edge-reconcile.max-cached-items:200}") int maxCachedItemsPerReport) {
        this.queueRepository = queueRepository;
        this.logRepository = logRepository;
        this.auditLogService = auditLogService;
        this.mapper = mapper;
        this.clock = clock;
        this.maxSkewSeconds = Math.max(0L, maxSkewSeconds);
        this.futureToleranceSeconds = Math.max(0L, futureToleranceSeconds);
        this.dedupRetentionDays = Math.max(1L, dedupRetentionDays);
        this.slaMs = Math.max(1_000L, slaMs);
        this.maxMemoryReports = Math.max(10, maxMemoryReports);
        this.maxMemoryDedupKeys = Math.max(100, maxMemoryDedupKeys);
        this.maxTrackedDevices = Math.max(50, maxTrackedDevices);
        this.maxCachedItemsPerReport = Math.max(10, maxCachedItemsPerReport);
    }

    /** 兼容历史测试的 8 参构造。 */
    public EdgeIngestReconcileService(EdgeEventQueueRepository queueRepository,
                                      OpsEventLogRepository logRepository,
                                      AuditLogService auditLogService,
                                      ObjectMapper mapper,
                                      Clock clock,
                                      long maxSkewSeconds,
                                      long futureToleranceSeconds,
                                      long dedupRetentionDays) {
        this(queueRepository, logRepository, auditLogService, mapper, clock, maxSkewSeconds,
                futureToleranceSeconds, dedupRetentionDays, SLA_MS, DEFAULT_MAX_MEMORY_REPORTS,
                DEFAULT_MAX_MEMORY_DEDUP_KEYS, DEFAULT_MAX_TRACKED_DEVICES, DEFAULT_MAX_CACHED_ITEMS);
    }

    /** 兼容历史测试的 7 参构造（保留天数取默认 7 天）。 */
    public EdgeIngestReconcileService(EdgeEventQueueRepository queueRepository,
                                      OpsEventLogRepository logRepository,
                                      AuditLogService auditLogService,
                                      ObjectMapper mapper,
                                      Clock clock,
                                      long maxSkewSeconds,
                                      long futureToleranceSeconds) {
        this(queueRepository, logRepository, auditLogService, mapper, clock, maxSkewSeconds,
                futureToleranceSeconds, 7L);
    }

    /** 补传批次内的单条事件。occurredAt 必填（ISO-8601），其余可选。 */
    public record IngestItem(String eventId, String deviceCode, String type, String occurredAt,
                             String receivedAt, Long sequence, String batchId, Object payload) {}

    /** 批次提交请求。expectedCount / expectedDigest 由调用方提供用于一致性比对（均可空）。 */
    public record BatchRequest(String source, String batchId, String nodeId, List<IngestItem> items,
                               Integer expectedCount, String expectedDigest, String startedAt) {}

    /** 单条处理结果。 */
    public record ItemResult(String eventId, String deviceCode, String classification, String reason,
                             Long lagMs, Long sequence, String dedupKey) {}

    /** 批次核验记录（一致性校验记录；simulated=true 表示受 DemoFeatureGuard 保护的隔离演示数据）。 */
    public record BatchReport(String batchId, String source, int expectedCount, int receivedCount,
                              int acceptedCount, int duplicateCount, int outOfOrderCount, int rejectedCount,
                              int missingCount, List<String> missingRanges, String payloadDigest,
                              String expectedDigest, Boolean digestMatch, boolean consistent,
                              String startedAt, String completedAt, long replayDurationMs, boolean slaMet,
                              List<ItemResult> items, List<String> warnings, boolean simulated) {
        public BatchReport(String batchId, String source, int expectedCount, int receivedCount,
                           int acceptedCount, int duplicateCount, int outOfOrderCount, int rejectedCount,
                           int missingCount, List<String> missingRanges, String payloadDigest,
                           String expectedDigest, Boolean digestMatch, boolean consistent,
                           String startedAt, String completedAt, long replayDurationMs, boolean slaMet,
                           List<ItemResult> items, List<String> warnings) {
            this(batchId, source, expectedCount, receivedCount, acceptedCount, duplicateCount,
                    outOfOrderCount, rejectedCount, missingCount, missingRanges, payloadDigest,
                    expectedDigest, digestMatch, consistent, startedAt, completedAt, replayDurationMs,
                    slaMet, items, warnings, false);
        }
    }

    /**
     * 提交一批补传事件：逐条幂等去重 + 时序校对 + 生成一致性核验记录。
     * 单条坏数据只标记 rejected_invalid，绝不让整批抛异常；每批仅执行 O(1) 次落库写入（1 条 ops_event_log + 1 条 audit_event）。
     */
    public BatchReport submit(BatchRequest request) {
        requireWriteAllowed();
        if (request == null || request.items() == null || request.items().isEmpty()) {
            throw ApiException.badRequest("补传批次不能为空");
        }
        if (request.items().size() > 5000) {
            throw ApiException.badRequest("单批补传事件超过 5000 条上限，请分批提交");
        }
        String source = blankToDefault(request.source(), "edge-gateway");
        String batchId = blankToDefault(request.batchId(), "BATCH-" + UUID.randomUUID());
        ScopeTriple inferredWriteScope = inferWriteTupleIfUnscoped(request);
        String scopeNs = inferredWriteScope != null ? tupleKey(inferredWriteScope) : currentScopeNamespace();
        List<String> warnings = new ArrayList<>();
        if (inferredWriteScope != null) {
            ScsCentralScope.callInBackgroundScope(inferredWriteScope, () -> {
                ensureDedupKeysLoaded(scopeNs, warnings);
                return null;
            });
        } else {
            ensureDedupKeysLoaded(scopeNs, warnings);
        }

        List<String> newlyAcceptedKeys = new ArrayList<>();
        BatchReport report;
        synchronized (stateLock) {
            pruneMemoryCachesLocked(acceptedKeys, latestByDevice, clock.millis());
            report = evaluateBatch(request, source, batchId, scopeNs, acceptedKeys, latestByDevice,
                    true, false, warnings, newlyAcceptedKeys);
            putBounded(reports, scopedReportKey(scopeNs, batchId),
                    new ScopedBatchReport(scopeNs, trimReportForMemory(report)), maxMemoryReports);
        }
        // 数据库持久化放在内存锁外执行，且每批严格 O(1) 次写入（绝不逐条写 N 次 audit_event）
        if (inferredWriteScope != null) {
            final BatchReport finalReport = report;
            ScsCentralScope.callInBackgroundScope(inferredWriteScope, () -> {
                persist(finalReport, request.nodeId(), newlyAcceptedKeys);
                return null;
            });
        } else {
            persist(report, request.nodeId(), newlyAcceptedKeys);
        }
        return report;
    }

    /**
     * 受 DemoFeatureGuard 保护的隔离演示场景：绝不写入生产 ops_event_log 与防篡改 audit_event 哈希链，
     * 亦不污染生产 SLA 统计与生产去重集合；返回报告显式标记 simulated=true 且按当前租户作用域隔离。
     */
    public BatchReport simulateScenario(String rawScene) {
        requireWriteAllowed();
        String scene = rawScene == null ? "normal" : rawScene.trim().toLowerCase(java.util.Locale.ROOT);
        String batchId = "DEMO-" + scene.toUpperCase(java.util.Locale.ROOT) + "-" + System.currentTimeMillis();
        ScopeTriple l1Selected = resolveGlobalContextSelectedTuple(ScsCentralScope.current());
        String scopeNs = l1Selected != null ? tupleKey(l1Selected) : currentScopeNamespace();
        OffsetDateTime base = now();
        BatchRequest request = switch (scene) {
            case "normal" -> new BatchRequest("demo-edge-gateway", batchId, "DEMO-EDGE", List.of(
                    new IngestItem(batchId + "-1", "DEMO-DEV-01", "person-intrusion", base.minusSeconds(180).toString(), null, 1L, batchId, null),
                    new IngestItem(batchId + "-2", "DEMO-DEV-01", "person-intrusion", base.minusSeconds(120).toString(), null, 2L, batchId, null),
                    new IngestItem(batchId + "-3", "DEMO-DEV-02", "collision-risk", base.minusSeconds(60).toString(), null, 3L, batchId, null)
            ), 3, null, null);
            case "duplicate" -> new BatchRequest("demo-edge-gateway", batchId, "DEMO-EDGE", List.of(
                    new IngestItem(batchId + "-1", "DEMO-DEV-03", "person-intrusion", base.minusSeconds(150).toString(), null, 1L, batchId, null),
                    new IngestItem(batchId + "-1", "DEMO-DEV-03", "person-intrusion", base.minusSeconds(150).toString(), null, 1L, batchId, null),
                    new IngestItem(batchId + "-2", "DEMO-DEV-03", "person-intrusion", base.minusSeconds(210).toString(), null, 2L, batchId, null),
                    new IngestItem(batchId + "-3", "DEMO-DEV-03", "person-intrusion", base.minusSeconds(90).toString(), null, 3L, batchId, null)
            ), 3, null, null);
            case "missing" -> new BatchRequest("demo-edge-gateway", batchId, "DEMO-EDGE", List.of(
                    new IngestItem(batchId + "-1", "DEMO-DEV-01", "person-intrusion", base.minusSeconds(300).toString(), null, 1L, batchId, null),
                    new IngestItem(batchId + "-2", "DEMO-DEV-01", "person-intrusion", base.minusSeconds(240).toString(), null, 2L, batchId, null),
                    new IngestItem(batchId + "-5", "DEMO-DEV-01", "person-intrusion", base.minusSeconds(60).toString(), null, 5L, batchId, null)
            ), 5, null, base.minusSeconds(600).toString());
            default -> throw ApiException.badRequest("不支持的补传演示场景（仅支持 normal / duplicate / missing）: " + rawScene);
        };
        List<String> warnings = new ArrayList<>();
        List<String> newlyAcceptedKeys = new ArrayList<>();
        BatchReport report;
        synchronized (stateLock) {
            pruneMemoryCachesLocked(simulatedAcceptedKeys, simulatedLatestByDevice, clock.millis());
            report = evaluateBatch(request, request.source(), batchId, "DEMO::" + scopeNs, simulatedAcceptedKeys,
                    simulatedLatestByDevice, false, true, warnings, newlyAcceptedKeys);
            putBounded(simulatedReports, scopedReportKey(scopeNs, batchId),
                    new ScopedBatchReport(scopeNs, trimReportForMemory(report)), MAX_SIMULATED_REPORTS);
        }
        return report;
    }

    private BatchReport evaluateBatch(BatchRequest request, String source, String batchId, String scopeNs,
                                      Map<String, Long> dedupStore, Map<String, OffsetDateTime> deviceBaselineStore,
                                      boolean checkQueueRepository, boolean simulated,
                                      List<String> warnings, List<String> newlyAcceptedKeys) {
        OffsetDateTime startedAt = parseQuiet(request.startedAt());
        OffsetDateTime now = now();
        if (startedAt == null) startedAt = now;
        long nowMs = now.toInstant().toEpochMilli();
        List<ItemResult> results = new ArrayList<>(request.items().size());
        Set<String> seenInBatch = new LinkedHashSet<>();
        List<String> digestTokens = new ArrayList<>();
        int accepted = 0;
        int duplicate = 0;
        int outOfOrder = 0;
        int rejected = 0;
        int inBatchDuplicate = 0;
        TreeSet<Long> sequences = new TreeSet<>();

        for (IngestItem item : request.items()) {
            ItemResult result = classify(source, scopeNs, item, now, nowMs, seenInBatch, dedupStore,
                    deviceBaselineStore, checkQueueRepository, newlyAcceptedKeys);
            results.add(result);
            if (result.sequence() != null && result.sequence() >= 0L) sequences.add(result.sequence());
            switch (result.classification()) {
                case ACCEPTED -> {
                    accepted++;
                    digestTokens.add(dedupToken(result.dedupKey(), result.eventId()));
                }
                case DUPLICATE -> {
                    duplicate++;
                    if ("同批次内重复投递".equals(result.reason())) {
                        inBatchDuplicate++;
                    }
                }
                case OUT_OF_ORDER_ACCEPTED -> {
                    outOfOrder++;
                    digestTokens.add(dedupToken(result.dedupKey(), result.eventId()));
                }
                default -> rejected++;
            }
        }

        int received = request.items().size();
        int uniqueDelivered = Math.max(0, received - inBatchDuplicate);
        int expected = request.expectedCount() == null ? uniqueDelivered : Math.max(0, request.expectedCount());
        List<String> missingRanges = computeMissingRanges(sequences, expected);
        int missingByCount = Math.max(0, expected - uniqueDelivered);
        int missingByRanges = countMissingInRanges(missingRanges, Math.max(expected, 1));
        int missingCount = Math.max(missingByCount, missingByRanges);
        String digest = sha256(String.join("\n", digestTokens.stream().sorted().toList()));
        String expectedDigest = request.expectedDigest();
        Boolean digestMatch = expectedDigest == null || expectedDigest.isBlank()
                ? null : digest.equalsIgnoreCase(expectedDigest.trim());
        boolean consistent = missingCount == 0 && missingRanges.isEmpty() && rejected == 0
                && !Boolean.FALSE.equals(digestMatch);
        OffsetDateTime completedAt = now();
        long durationMs = Math.max(0L, Duration.between(startedAt, completedAt).toMillis());
        boolean slaMet = durationMs <= slaMs;

        return new BatchReport(batchId, source, expected, received, accepted, duplicate,
                outOfOrder, rejected, missingCount, missingRanges, digest, expectedDigest, digestMatch,
                consistent, startedAt.toString(), completedAt.toString(), durationMs, slaMet,
                List.copyOf(results), List.copyOf(warnings), simulated);
    }

    /** 单条分类：幂等去重 → 有效性 → 未来漂移 → 乱序/迟到（纯内存计算，不触发逐条写库）。 */
    private ItemResult classify(String source, String scopeNs, IngestItem item, OffsetDateTime now, long nowMs,
                                Set<String> seenInBatch, Map<String, Long> dedupStore,
                                Map<String, OffsetDateTime> deviceBaselineStore,
                                boolean checkQueueRepository, List<String> newlyAcceptedKeys) {
        if (item == null) {
            return new ItemResult(null, null, REJECTED_INVALID, "条目为空", null, null, null);
        }
        String eventId = trimToNull(item.eventId());
        String device = trimToNull(item.deviceCode());
        if (item.sequence() != null && item.sequence() < 0L) {
            return new ItemResult(eventId, device, REJECTED_INVALID,
                    "sequence 不能为负数", null, item.sequence(), null);
        }
        OffsetDateTime occurredAt = parseQuiet(item.occurredAt());
        if (occurredAt == null) {
            return new ItemResult(eventId, device, REJECTED_INVALID,
                    "occurredAt 必填且需为 ISO-8601", null, item.sequence(), null);
        }
        if (device == null && eventId == null) {
            return new ItemResult(eventId, device, REJECTED_INVALID,
                    "deviceCode 与 eventId 不能同时为空", null, item.sequence(), null);
        }
        String rawDedupKey = eventId != null
                ? source + "|" + eventId
                : source + "|sha256:" + contentHash(item);
        // 固定 64 位紧凑哈希去重键，杜绝 source|sha256 超 128 字符落库截断导致重启去重失效
        String dedupKey = compactDedupKey(rawDedupKey);
        String scopedDedupKey = scopeNs + "::" + dedupKey;
        if (!seenInBatch.add(dedupKey)) {
            return new ItemResult(eventId, device, DUPLICATE, "同批次内重复投递", null, item.sequence(), dedupKey);
        }
        // 幂等去重：队列仓储已消费，或本服务此前批次已接收 → duplicate，不产生任何副作用
        if (dedupStore.containsKey(scopedDedupKey)
                || (checkQueueRepository && eventId != null && alreadyConsumed(eventId, rawDedupKey, dedupKey))) {
            return new ItemResult(eventId, device, DUPLICATE, "云端已接收过该事件（幂等去重）",
                    null, item.sequence(), dedupKey);
        }
        if (occurredAt.isAfter(now.plusSeconds(futureToleranceSeconds))) {
            return new ItemResult(eventId, device, REJECTED_FUTURE,
                    "occurredAt 超出现在时间 +" + futureToleranceSeconds + "s，判定为未来时间漂移",
                    null, item.sequence(), dedupKey);
        }
        Long lagMs = null;
        OffsetDateTime receivedAt = parseQuiet(item.receivedAt());
        if (receivedAt != null) {
            lagMs = Duration.between(occurredAt, receivedAt).toMillis();
        }
        String deviceKey = scopeNs + "::" + (device == null ? source : device);
        OffsetDateTime latest = deviceBaselineStore.get(deviceKey);
        if (latest != null && occurredAt.isBefore(latest)) {
            long skew = Duration.between(occurredAt, latest).getSeconds();
            if (skew > maxSkewSeconds) {
                return new ItemResult(eventId, device, REJECTED_STALE,
                        "早于同设备最近已接收时间 " + skew + "s，超出乱序窗口 " + maxSkewSeconds + "s",
                        lagMs, item.sequence(), dedupKey);
            }
            // 乱序但在窗口内：仅留痕，不覆盖新状态
            dedupStore.put(scopedDedupKey, nowMs);
            newlyAcceptedKeys.add(dedupKey);
            return new ItemResult(eventId, device, OUT_OF_ORDER_ACCEPTED,
                    "乱序迟到 " + skew + "s（窗口内），仅留痕不覆盖新状态", lagMs, item.sequence(), dedupKey);
        }
        deviceBaselineStore.put(deviceKey, occurredAt);
        dedupStore.put(scopedDedupKey, nowMs);
        newlyAcceptedKeys.add(dedupKey);
        return new ItemResult(eventId, device, ACCEPTED, null, lagMs, item.sequence(), dedupKey);
    }

    /**
     * 首批次时从既有 ops_event_log 与 safety.audit_event 批次摘要加载最近 dedup-retention-days 天的已接收去重键；
     * 仅加载成功后才标记该作用域已加载，瞬时异常自动重试。
     */
    private void ensureDedupKeysLoaded(String scopeNs, List<String> warnings) {
        if (loadedScopes.contains(scopeNs)) return;
        String from = now().minusDays(dedupRetentionDays).toString();
        long loadedAtMs = clock.millis();
        int loaded = 0;
        boolean ok = true;
        var ctx = ScsCentralScope.current();
        if (isDenied(ctx)) return;
        try {
            // 1. 从 ops_event_log 的批次核验记录恢复去重键（单次 SQL，自带 ScsScopedJdbcTemplate 作用域隔离；
            //    非 server 内存仓储无租户列，受限租户跳过以避免跨租户串载）
            if (!(logRepository instanceof InMemoryOpsEventLogRepository && ctx != null && !ctx.global())) {
                for (OpsEventLog entry : logRepository.recent(300, null, null, TYPE_RECONCILE_CHECK, from, null)) {
                    try {
                        BatchReport report = mapper.readValue(entry.text, BatchReport.class);
                        if (report == null || report.simulated() || report.items() == null) continue;
                        long entryTsMs = entry.ts != null ? entry.ts.toInstant().toEpochMilli() : loadedAtMs;
                        for (ItemResult item : report.items()) {
                            if (item != null && item.dedupKey() != null && !item.dedupKey().isBlank()
                                    && (ACCEPTED.equals(item.classification()) || OUT_OF_ORDER_ACCEPTED.equals(item.classification()))) {
                                String normalized = normalizeLoadedDedupKey(item.dedupKey());
                                if (acceptedKeys.putIfAbsent(scopeNs + "::" + normalized, entryTsMs) == null) loaded++;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (RuntimeException ex) {
            ok = false;
            if (warnings != null && warnings.size() < 50) {
                warnings.add("从 ops_event_log 加载历史去重键失败：" + ex.getMessage());
            }
            log.warn("从 ops_event_log 加载历史去重键失败: {}", ex.getMessage());
        }
        try {
            // 2. 从 audit_event 的批次级去重索引恢复去重键（单次查询 O(1)，兼容历史原始键与紧凑哈希键）
            for (String key : auditLogService.loadRecentDedupKeys(ACTION_RECONCILE, ACTION_EVENT_ACCEPTED, from, 200)) {
                String normalized = normalizeLoadedDedupKey(key);
                if (acceptedKeys.putIfAbsent(scopeNs + "::" + normalized, loadedAtMs) == null) loaded++;
            }
        } catch (RuntimeException ex) {
            ok = false;
            if (warnings != null && warnings.size() < 50) {
                warnings.add("从 audit_event 加载历史去重键失败，本次按进程内去重处理：" + ex.getMessage());
            }
            log.warn("历史去重键加载失败: {}", ex.getMessage());
        }
        if (ok) {
            loadedScopes.add(scopeNs);
        }
        if (loaded > 0) {
            log.info("已恢复 {} 条历史去重键（scope={}，保留 {} 天）", loaded, scopeNs, dedupRetentionDays);
        }
    }

    private boolean alreadyConsumed(String eventId, String rawDedupKey, String compactKey) {
        try {
            var existing = queueRepository.findByEventId(eventId).orElse(null);
            if (existing != null && (PendingEventStatuses.SYNCED.equals(existing.status)
                    || PendingEventStatuses.DUPLICATE.equals(existing.status))) {
                return true;
            }
            var byRaw = queueRepository.findByIdempotencyKey(rawDedupKey).orElse(null);
            if (byRaw != null && (PendingEventStatuses.SYNCED.equals(byRaw.status)
                    || PendingEventStatuses.DUPLICATE.equals(byRaw.status))) {
                return true;
            }
            var byCompact = queueRepository.findByIdempotencyKey(compactKey).orElse(null);
            return byCompact != null && (PendingEventStatuses.SYNCED.equals(byCompact.status)
                    || PendingEventStatuses.DUPLICATE.equals(byCompact.status));
        } catch (RuntimeException ex) {
            log.warn("补传幂等查询失败，按未消费处理 eventId={}: {}", eventId, ex.getMessage());
            return false;
        }
    }

    /**
     * 按排序去重 sequence 的相邻差值推算缺失号段（O(N) 区间扫描，无逐整数循环，防极端大序号 CPU DoS；最多返回前 10 段）。
     * 当 1-based 序列存在首号缺失（如收到 [2, 3] 且 expectedCount=3）时，正确检出首段 "1"。
     */
    static List<String> computeMissingRanges(TreeSet<Long> sequences, int expectedCount) {
        List<String> ranges = new ArrayList<>();
        if (sequences == null || sequences.isEmpty()) {
            return ranges;
        }
        long first = sequences.first();
        if (expectedCount > 0 && first > 1L && first <= (long) expectedCount) {
            ranges.add(formatRange(1L, first - 1L));
            if (ranges.size() >= MAX_MISSING_RANGES) {
                return ranges;
            }
        }
        Long prev = null;
        for (Long curr : sequences) {
            if (curr == null) continue;
            if (prev != null && curr > prev) {
                // 溢出安全差值判定：prev < curr - 1L 等价于 curr - prev > 1，且绝不发生 long 溢出
                if (prev < curr - 1L) {
                    ranges.add(formatRange(prev + 1L, curr - 1L));
                    if (ranges.size() >= MAX_MISSING_RANGES) {
                        return ranges;
                    }
                }
            }
            prev = curr;
        }
        if (prev != null && expectedCount > 0 && prev < (long) expectedCount && ranges.size() < MAX_MISSING_RANGES) {
            ranges.add(formatRange(prev + 1L, expectedCount));
        }
        return ranges;
    }

    static String compactDedupKey(String rawKey) {
        return sha256(rawKey);
    }

    private static String normalizeLoadedDedupKey(String key) {
        String trimmed = key.trim();
        // 已是 64 位小写 hex 紧凑哈希则直接复用，历史原始键（如 source|eventId）归一化为同口径紧凑哈希
        return trimmed.matches("[0-9a-f]{64}") ? trimmed : compactDedupKey(trimmed);
    }

    private static int countMissingInRanges(List<String> ranges, int cap) {
        if (ranges == null || ranges.isEmpty()) return 0;
        long total = 0L;
        for (String r : ranges) {
            if (r == null || r.isBlank()) continue;
            int dash = r.indexOf('-');
            try {
                if (dash < 0) {
                    total += 1L;
                } else {
                    long start = Long.parseLong(r.substring(0, dash));
                    long end = Long.parseLong(r.substring(dash + 1));
                    if (end >= start) {
                        long span = (end - start >= (long) cap) ? (long) cap : (end - start + 1L);
                        total += span;
                    }
                }
            } catch (NumberFormatException ignored) {
            }
            if (total >= cap) return cap;
        }
        return (int) Math.min(total, cap);
    }

    private void pruneMemoryCachesLocked(Map<String, Long> dedupStore,
                                         Map<String, OffsetDateTime> deviceStore,
                                         long nowMs) {
        long expireBeforeMs = nowMs - Duration.ofDays(dedupRetentionDays).toMillis();
        dedupStore.entrySet().removeIf(e -> e.getValue() == null || e.getValue() < expireBeforeMs);
        if (dedupStore.size() > maxMemoryDedupKeys) {
            int toRemove = dedupStore.size() - maxMemoryDedupKeys;
            dedupStore.entrySet().stream()
                    .sorted(Map.Entry.comparingByValue())
                    .limit(toRemove)
                    .map(Map.Entry::getKey)
                    .toList()
                    .forEach(dedupStore::remove);
        }
        if (deviceStore.size() > maxTrackedDevices) {
            int toRemove = deviceStore.size() - maxTrackedDevices;
            deviceStore.entrySet().stream()
                    .sorted(Map.Entry.comparingByValue())
                    .limit(toRemove)
                    .map(Map.Entry::getKey)
                    .toList()
                    .forEach(deviceStore::remove);
        }
    }

    private BatchReport trimReportForMemory(BatchReport report) {
        if (report == null || report.items() == null || report.items().size() <= maxCachedItemsPerReport) {
            return report;
        }
        return new BatchReport(report.batchId(), report.source(), report.expectedCount(), report.receivedCount(),
                report.acceptedCount(), report.duplicateCount(), report.outOfOrderCount(), report.rejectedCount(),
                report.missingCount(), report.missingRanges(), report.payloadDigest(), report.expectedDigest(),
                report.digestMatch(), report.consistent(), report.startedAt(), report.completedAt(),
                report.replayDurationMs(), report.slaMet(),
                List.copyOf(report.items().subList(0, maxCachedItemsPerReport)),
                report.warnings(), report.simulated());
    }

    private static String formatRange(long from, long to) {
        return from == to ? String.valueOf(from) : from + "-" + to;
    }

    private static String dedupToken(String dedupKey, String eventId) {
        return dedupKey != null ? dedupKey : String.valueOf(eventId);
    }

    /** 规范化内容 SHA-256（无 eventId 时的去重兜底）。 */
    private String contentHash(IngestItem item) {
        try {
            String canonical = String.join("|",
                    String.valueOf(item.deviceCode()), String.valueOf(item.type()),
                    String.valueOf(item.occurredAt()),
                    item.payload() == null ? "" : mapper.writeValueAsString(item.payload()));
            return sha256(canonical);
        } catch (Exception ex) {
            return sha256(String.valueOf(item.occurredAt()) + "|" + System.nanoTime());
        }
    }

    static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(String.valueOf(text).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /** 核验记录落库（ops_event_log 1 条）+ 批次级审计留痕（audit_event 1 条含去重索引），每批严格 O(1) 写入，绝不新建表。 */
    private void persist(BatchReport report, String nodeId, List<String> newlyAcceptedKeys) {
        String detailJson;
        try {
            detailJson = mapper.writeValueAsString(report);
        } catch (Exception ex) {
            detailJson = "{\"batchId\":\"" + report.batchId() + "\"}";
        }
        OffsetDateTime ts = now();
        String edgeNodeCode = clip(blankToDefault(nodeId, report.source()), 32);
        try {
            logRepository.append(new OpsEventLog("OPS-LOG-" + System.nanoTime(), ts, ts.format(HMS),
                    edgeNodeCode, report.consistent() ? "info" : "warning", TYPE_RECONCILE_CHECK, detailJson));
        } catch (RuntimeException ex) {
            log.warn("核验记录写入 ops_event_log 失败 batch={}: {}", report.batchId(), ex.getMessage());
        }
        try {
            Map<String, Object> auditDetail = new LinkedHashMap<>();
            auditDetail.put("expectedCount", report.expectedCount());
            auditDetail.put("receivedCount", report.receivedCount());
            auditDetail.put("acceptedCount", report.acceptedCount());
            auditDetail.put("duplicateCount", report.duplicateCount());
            auditDetail.put("outOfOrderCount", report.outOfOrderCount());
            auditDetail.put("rejectedCount", report.rejectedCount());
            auditDetail.put("missingCount", report.missingCount());
            auditDetail.put("payloadDigest", report.payloadDigest());
            auditDetail.put("digestMatch", String.valueOf(report.digestMatch()));
            auditDetail.put("consistent", report.consistent());
            auditDetail.put("replayDurationMs", report.replayDurationMs());
            auditDetail.put("slaMet", report.slaMet());
            if (newlyAcceptedKeys != null && !newlyAcceptedKeys.isEmpty()) {
                auditDetail.put("acceptedDedupKeys", List.copyOf(newlyAcceptedKeys));
            }
            auditDetail.put("summary", "补传核验 " + report.batchId() + " digest=" + report.payloadDigest());
            auditLogService.appendBusinessAudit("SERVICE", report.source(), "EDGE_GATEWAY", ACTION_RECONCILE,
                    "EDGE_REPLAY_BATCH", report.batchId(), null, report.batchId(), null, auditDetail);
        } catch (RuntimeException ex) {
            log.warn("核验记录写入审计失败 batch={}: {}", report.batchId(), ex.getMessage());
        }
    }

    /** 查询真实核验记录列表（优先从 ops_event_log 读回，内存回退；不含演示数据）。 */
    public List<BatchReport> list(Integer limit) {
        return list(limit, false);
    }

    /** 查询核验记录列表；仅在显式开启模拟器时合并隔离演示记录（演示记录带 simulated=true，且严格按租户作用域过滤）。 */
    public List<BatchReport> list(Integer limit, boolean includeSimulated) {
        var ctx = ScsCentralScope.current();
        if (isDenied(ctx)) {
            return List.of();
        }
        int max = limit == null || limit < 1 ? 20 : Math.min(limit, 200);
        List<BatchReport> fromLog = readBack(max, ctx);
        List<BatchReport> realList = !fromLog.isEmpty() ? fromLog
                : reports.values().stream()
                .filter(entry -> isScopeVisible(entry.scopeNs(), ctx))
                .map(ScopedBatchReport::report)
                .sorted((a, b) -> completedInstant(b).compareTo(completedInstant(a)))
                .limit(max).toList();
        if (!includeSimulated || simulatedReports.isEmpty()) {
            return realList;
        }
        List<BatchReport> simList = simulatedReports.values().stream()
                .filter(entry -> isScopeVisible(entry.scopeNs(), ctx))
                .map(ScopedBatchReport::report)
                .toList();
        if (simList.isEmpty()) {
            return realList;
        }
        List<BatchReport> merged = new ArrayList<>(realList.size() + simList.size());
        merged.addAll(realList);
        merged.addAll(simList);
        return merged.stream()
                .sorted((a, b) -> completedInstant(b).compareTo(completedInstant(a)))
                .limit(max).toList();
    }

    /** 查询单批核验记录（默认仅查真实批次）。 */
    public java.util.Optional<BatchReport> find(String batchId) {
        return find(batchId, false);
    }

    /** 查询单批核验记录；仅在显式开启模拟器时允许读取隔离演示批次，严格按租户作用域隔离。 */
    public java.util.Optional<BatchReport> find(String batchId, boolean includeSimulated) {
        var ctx = ScsCentralScope.current();
        if (batchId == null || batchId.isBlank() || isDenied(ctx)) return java.util.Optional.empty();
        var real = readBack(200, ctx).stream().filter(r -> batchId.equals(r.batchId())).findFirst()
                .or(() -> findInScopedMap(reports, batchId, ctx));
        if (real.isPresent() || !includeSimulated) return real;
        return findInScopedMap(simulatedReports, batchId, ctx);
    }

    private List<BatchReport> readBack(int max, UserContext ctx) {
        if (isDenied(ctx)) {
            return List.of();
        }
        // 非 server 内存日志仓储无租户列：受限租户跳过以避免跨租户泄露，由带 scopeNs 的内存索引承接
        if (logRepository instanceof InMemoryOpsEventLogRepository && ctx != null && !ctx.global()) {
            return List.of();
        }
        List<BatchReport> out = new ArrayList<>();
        try {
            for (OpsEventLog entry : logRepository.recent(max, null, null, TYPE_RECONCILE_CHECK, null, null)) {
                try {
                    BatchReport report = mapper.readValue(entry.text, BatchReport.class);
                    if (report != null && report.batchId() != null && !report.simulated()) out.add(report);
                } catch (Exception ignored) {
                    // 非本服务写入的同类型记录跳过
                }
            }
        } catch (RuntimeException ex) {
            log.warn("核验记录读回失败: {}", ex.getMessage());
        }
        return out;
    }

    /** SLA 汇总（严格只统计当前租户作用域内的真实补传批次，绝不被跨租户或演示数据污染）。 */
    public Map<String, Object> slaSummary() {
        List<BatchReport> all = list(200, false);
        long met = all.stream().filter(BatchReport::slaMet).count();
        long consistent = all.stream().filter(BatchReport::consistent).count();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("batchCount", all.size());
        summary.put("slaMetCount", met);
        summary.put("slaBreachedCount", all.size() - met);
        summary.put("consistentCount", consistent);
        summary.put("inconsistentCount", all.size() - consistent);
        summary.put("slaThresholdMs", slaMs);
        return summary;
    }

    private static boolean isDenied(UserContext ctx) {
        return ctx != null && ctx.scopeMode() == ScopeSql.Mode.DENY;
    }

    private static void requireWriteAllowed() {
        var ctx = ScsCentralScope.current();
        if (isDenied(ctx)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账号无授权范围，禁止写入补传核验记录");
        }
    }

    private static String currentScopeNamespace() {
        var ctx = ScsCentralScope.current();
        if (ctx == null) {
            return UNSCOPED_NS;
        }
        if (ctx.scopeMode() == ScopeSql.Mode.DENY) {
            return DENY_NS;
        }
        if (ctx.global()) {
            return GLOBAL_NS;
        }
        if (ctx.scopeMode() != ScopeSql.Mode.SCOPED || ctx.activeScope() == null || ctx.activeScope().isEmpty()) {
            return DENY_NS;
        }
        if (ctx.activeScope().size() == 1) {
            return tupleKey(ctx.activeScope().get(0));
        }
        return ctx.activeScope().stream()
                .map(EdgeIngestReconcileService::tupleKey)
                .sorted()
                .collect(java.util.stream.Collectors.joining(","));
    }

    private static String tupleKey(ScopeTriple t) {
        return t.projectId() + "|" + t.regionId() + "|" + t.subsystemCode();
    }

    private static String scopedReportKey(String scopeNs, String batchId) {
        return scopeNs + "::" + batchId;
    }

    private static boolean isScopeVisible(String entryScopeNs, UserContext ctx) {
        if (entryScopeNs == null || entryScopeNs.isBlank() || DENY_NS.equals(entryScopeNs)) {
            return false;
        }
        if (ctx == null) {
            return UNSCOPED_NS.equals(entryScopeNs) || GLOBAL_NS.equals(entryScopeNs);
        }
        if (ctx.scopeMode() == ScopeSql.Mode.DENY) {
            return false;
        }
        if (ctx.global()) {
            return true;
        }
        if (ctx.scopeMode() != ScopeSql.Mode.SCOPED || ctx.activeScope() == null || ctx.activeScope().isEmpty()) {
            return false;
        }
        if (UNSCOPED_NS.equals(entryScopeNs) || GLOBAL_NS.equals(entryScopeNs)) {
            return false;
        }
        Set<String> allowed = new LinkedHashSet<>();
        for (ScopeTriple t : ctx.activeScope()) {
            allowed.add(tupleKey(t));
        }
        String[] entryTuples = entryScopeNs.split(",");
        for (String et : entryTuples) {
            if (!allowed.contains(et)) {
                return false;
            }
        }
        return entryTuples.length > 0;
    }

    private static java.util.Optional<BatchReport> findInScopedMap(Map<String, ScopedBatchReport> map,
                                                                   String batchId, UserContext ctx) {
        for (ScopedBatchReport entry : map.values()) {
            if (batchId.equals(entry.report().batchId()) && isScopeVisible(entry.scopeNs(), ctx)) {
                return java.util.Optional.of(entry.report());
            }
        }
        return java.util.Optional.empty();
    }

    private static void putBounded(Map<String, ScopedBatchReport> map, String key, ScopedBatchReport value, int maxSize) {
        map.put(key, value);
        if (map.size() > maxSize) {
            String oldestKey = map.entrySet().stream()
                    .min((a, b) -> completedInstant(a.getValue().report())
                            .compareTo(completedInstant(b.getValue().report())))
                    .map(Map.Entry::getKey).orElse(null);
            if (oldestKey != null && !oldestKey.equals(key)) {
                map.remove(oldestKey);
            }
        }
    }

    private static java.time.Instant completedInstant(BatchReport r) {
        if (r == null || r.completedAt() == null || r.completedAt().isBlank()) {
            return java.time.Instant.EPOCH;
        }
        String raw = r.completedAt().trim();
        try {
            return OffsetDateTime.parse(raw).toInstant();
        } catch (RuntimeException ex) {
            try {
                return java.time.Instant.parse(raw);
            } catch (RuntimeException ignored) {
                return java.time.Instant.EPOCH;
            }
        }
    }

    /**
     * P2-01：当遗留 X-API-Key（无 X-SCS-Source-ID）或 L1_SUPER 全局账号提交批次时，
     * 优先从边缘节点/设备台账归属表反查唯一租户三元组（或 L1 当前选定项目/区域），防止落入 UNSCOPED/NULL；
     * 若单批跨越多个不同租户三元组则直接 403 拒绝。
     */
    private ScopeTriple inferWriteTupleIfUnscoped(BatchRequest request) {
        var ctx = ScsCentralScope.current();
        if (ctx == null) {
            // 遗留 X-API-Key 不绑定租户上下文，但请求带 SCS_LEGACY_MACHINE_INGRESS 标记；无该标记（内部调用/单测）直接跳过
            if (!ScsCentralScope.legacyMachineIngress()) {
                return null;
            }
        } else if (!ctx.global()) {
            // 已绑定租户请求：沿用既有作用域命名空间
            return null;
        }
        Set<ScopeTriple> found = new LinkedHashSet<>();
        if (attributionJdbc != null && request != null) {
            if (request.nodeId() != null && !request.nodeId().isBlank()) {
                collectAttributedScope(found, "edge_node", "node_code", List.of(request.nodeId().trim()));
            }
            if (found.isEmpty() && request.items() != null) {
                Set<String> devCodes = new LinkedHashSet<>();
                for (IngestItem it : request.items()) {
                    if (it != null && it.deviceCode() != null && !it.deviceCode().isBlank()) {
                        devCodes.add(it.deviceCode().trim());
                    }
                }
                if (!devCodes.isEmpty()) {
                    collectAttributedScope(found, "collision_device", "device_code", devCodes);
                }
            }
        }
        if (found.size() > 1) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "单批补传事件跨越多个租户归属范围，请使用绑定的 X-SCS-Source-ID 分租户上报");
        }
        if (found.size() == 1) {
            return found.iterator().next();
        }
        return resolveGlobalContextSelectedTuple(ctx);
    }

    private void collectAttributedScope(Set<ScopeTriple> out, String table, String keyCol, java.util.Collection<String> keys) {
        try {
            String sql = "SELECT DISTINCT project_id, region_id, subsystem_code FROM "
                    + com.bproject.safety.config.ScsDatabaseSchemas.legacyTable(table)
                    + " WHERE " + keyCol + " IN (:keys)";
            List<Map<String, Object>> rows = attributionJdbc.queryForList(sql, Map.of("keys", keys));
            for (Map<String, Object> row : rows) {
                Object p = row.get("project_id");
                Object r = row.get("region_id");
                Object s = row.get("subsystem_code");
                if (p instanceof String ps && r instanceof String rs && s instanceof String ss
                        && !ps.isBlank() && !rs.isBlank() && !ss.isBlank()
                        && !"LEGACY".equalsIgnoreCase(ps) && !"UNASSIGNED".equalsIgnoreCase(rs)) {
                    out.add(new ScopeTriple(ps.trim(), rs.trim(), ss.trim()));
                }
            }
        } catch (RuntimeException ignored) {
            // 本地无表或内存模式平滑跳过
        }
    }

    private static ScopeTriple resolveGlobalContextSelectedTuple(UserContext ctx) {
        if (ctx != null && ctx.global()
                && ctx.projectId() != null && !ctx.projectId().isBlank() && !"LEGACY".equalsIgnoreCase(ctx.projectId())
                && ctx.regionId() != null && !ctx.regionId().isBlank() && !"UNASSIGNED".equalsIgnoreCase(ctx.regionId())) {
            String sys = (ctx.subsystemCode() == null || ctx.subsystemCode().isBlank()) ? "SCS" : ctx.subsystemCode();
            return new ScopeTriple(ctx.projectId().trim(), ctx.regionId().trim(), sys.trim());
        }
        return null;
    }

    private static String clip(String s, int max) {
        if (s == null) return null;
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock.withZone(ZONE));
    }

    private static OffsetDateTime parseQuiet(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return OffsetDateTime.parse(value.trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    /** 仅供测试重置时序基线与内存索引。 */
    public void resetForTest() {
        synchronized (stateLock) {
            latestByDevice.clear();
            reports.clear();
            acceptedKeys.clear();
            loadedScopes.clear();
            simulatedReports.clear();
            simulatedAcceptedKeys.clear();
            simulatedLatestByDevice.clear();
        }
    }

    /** 同步既有队列事件的 occurredAt 基线（供启动后校准时序窗口，严格携带 scopeNs:: 前缀与 classify 对齐）。 */
    public void seedBaselineFromQueue() {
        String scopeNs = currentScopeNamespace();
        if (DENY_NS.equals(scopeNs)) {
            return;
        }
        seedBaselineFromQueue(scopeNs);
    }

    public void seedBaselineFromQueue(String scopeNs) {
        String ns = (scopeNs == null || scopeNs.isBlank()) ? UNSCOPED_NS : scopeNs.trim();
        if (DENY_NS.equals(ns)) {
            return;
        }
        for (EdgePendingEvent event : queueRepository.findAll()) {
            if (event.edgeOccurredAt == null || event.businessKey == null || event.businessKey.isBlank()) continue;
            String deviceKey = ns + "::" + event.businessKey.trim();
            latestByDevice.merge(deviceKey, event.edgeOccurredAt,
                    (a, b) -> a.isAfter(b) ? a : b);
        }
    }
}
