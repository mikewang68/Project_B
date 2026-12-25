package com.bproject.safety.module.ops.service;

import com.bproject.iam.context.ScopeSql;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsDatabaseSchemas;
import com.bproject.safety.config.ScsRequestActor;
import com.bproject.safety.config.ScsScopedJdbcTemplate;
import com.bproject.safety.config.ScsScopedSql;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 审计与操作日志检索、导出与哈希链完整性核验（规格书 10.2 / ★2.5.2）。
 *
 * <p>双源合一：
 * 1. 业务操作防篡改审计：写入 {@code safety.audit_event}（仅追加 INSERT），链标识 {@code detail.audit_chain='SCS_BIZ_V1'}，
 *    与 {@code PsmsPilotStore} 写入的任务审计互不混链；
 * 2. 运维/设备事件：读取 {@code safety_legacy.ops_event_log}（严格过滤 {@code subsystem_code='SCS'} 并叠加当前用户项目/区域作用域）。</p>
 */
@Service
public class AuditLogService {

    private static final Logger log = LoggerFactory.getLogger(AuditLogService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter HASH_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX").withZone(ZoneId.of("UTC"));
    private static final int DEFAULT_MAX_EXPORT = 5_000;
    private static final int DEFAULT_MAX_CHAIN_ROWS = 50_000;
    private static final int DEFAULT_MAX_QUERY_ROWS = 10_000;
    private static final int DEFAULT_MAX_OPS_QUERY_ROWS = 5_000;
    private static final int DEFAULT_MAX_MEMORY_ROWS = 10_000;
    private static final String GENESIS_PREV_HASH = "GENESIS";
    static final String BIZ_CHAIN_TAG = "SCS_BIZ_V1";
    private static final String DB_ADVISORY_LOCK_SQL = "SELECT pg_catalog.pg_advisory_xact_lock(92620261225)";

    public record AuditRecord(
            String id,
            String origin,          // BUSINESS（业务审计） / OPS（运维事件）
            String time,            // ISO-8601（带偏移量）
            String actorType,       // USER / SERVICE / DEVICE / SYSTEM
            String actorId,         // 操作人 / 来源标识
            String actionCode,      // 动作码
            String deviceCode,      // 关联设备编号（可空）
            String entityType,
            String entityId,
            String traceId,
            String summary,         // 摘要
            String eventHash,       // 哈希链哈希（仅业务审计）
            String previousHash,
            String taskId) {}       // taskId：关联工单号（可空）

    public record AuditQueryResult(
            int total,
            int page,
            int pageSize,
            List<AuditRecord> list,
            Map<String, String> sourceStats) {}

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record IntegrityReport(
            boolean valid,
            int checkedCount,
            String firstBrokenId,
            String detail,
            String verifiedAt,
            boolean truncated,
            String taskId,
            Long elapsedMs) {
        public IntegrityReport(boolean valid, int checkedCount, String firstBrokenId, String detail, String verifiedAt) {
            this(valid, checkedCount, firstBrokenId, detail, verifiedAt, false, null, null);
        }

        public IntegrityReport(boolean valid, int checkedCount, String firstBrokenId, String detail,
                               String verifiedAt, boolean truncated) {
            this(valid, checkedCount, firstBrokenId, detail, verifiedAt, truncated, null, null);
        }
    }

    private record ChainTail(String eventHash, Timestamp occurredAt, long chainSeq) {}

    private record RawEventRow(String id, String tsIso, String actorType, String actorId, String actorRole,
                               String actionCode, String entityType, String entityId, String requestId,
                               String traceId, String detailJson, String prevHash, String eventHash) {}

    private final ObjectMapper mapper;
    private final NamedParameterJdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate scopedJdbc;
    private final boolean scopedJdbcWrapped;
    private final DataSource dataSource;
    private final boolean serverMode;
    private final int maxExport;
    private final int maxChainRows;
    private final int maxQueryRows;
    private final int maxOpsQueryRows;
    private final int maxMemoryRows;
    private final List<RawEventRow> memoryAudit = new CopyOnWriteArrayList<>();
    private final List<RawEventRow> memoryOps = new CopyOnWriteArrayList<>();
    /** 内存模式环形裁剪锚点：淘汰最旧记录后更新为被淘汰记录的 event_hash，避免 verifyIntegrity 误报断链。 */
    private volatile String memoryAnchorPrevHash = GENESIS_PREV_HASH;
    private volatile boolean memoryTruncated = false;

    @Autowired
    public AuditLogService(ObjectMapper mapper,
                           @Autowired(required = false) NamedParameterJdbcTemplate jdbc,
                           @Autowired(required = false) DataSource dataSource,
                           Environment environment,
                           @Value("${app.audit.max-export-rows:5000}") int maxExport,
                           @Value("${app.audit.max-chain-rows:50000}") int maxChainRows,
                           @Value("${app.audit.max-query-rows:10000}") int maxQueryRows,
                           @Value("${app.audit.max-ops-query-rows:5000}") int maxOpsQueryRows,
                           @Value("${app.audit.max-memory-rows:10000}") int maxMemoryRows) {
        this(mapper, jdbc, dataSource,
                environment != null && environment.acceptsProfiles(Profiles.of("server")),
                maxExport, maxChainRows, maxQueryRows, maxOpsQueryRows, maxMemoryRows);
    }

    /** 兼容既有单元测试直接构造（显式传入 profile 串）。 */
    public AuditLogService(ObjectMapper mapper,
                           NamedParameterJdbcTemplate jdbc,
                           DataSource dataSource,
                           String profiles) {
        this(mapper, jdbc, dataSource,
                profiles != null && java.util.Arrays.stream(profiles.split(","))
                        .anyMatch(p -> p.trim().equals("server")),
                DEFAULT_MAX_EXPORT, DEFAULT_MAX_CHAIN_ROWS, DEFAULT_MAX_QUERY_ROWS,
                DEFAULT_MAX_OPS_QUERY_ROWS, DEFAULT_MAX_MEMORY_ROWS);
    }

    private AuditLogService(ObjectMapper mapper,
                            NamedParameterJdbcTemplate jdbc,
                            DataSource dataSource,
                            boolean serverMode,
                            int maxExport,
                            int maxChainRows,
                            int maxQueryRows,
                            int maxOpsQueryRows,
                            int maxMemoryRows) {
        this.mapper = mapper;
        this.jdbc = jdbc;
        if (jdbc != null && jdbc.getJdbcTemplate() != null) {
            this.scopedJdbc = new ScsScopedJdbcTemplate(jdbc);
            this.scopedJdbcWrapped = true;
        } else {
            this.scopedJdbc = jdbc;
            this.scopedJdbcWrapped = false;
        }
        this.dataSource = dataSource;
        this.serverMode = serverMode;
        this.maxExport = Math.max(100, maxExport);
        this.maxChainRows = Math.max(100, maxChainRows);
        this.maxQueryRows = Math.max(100, maxQueryRows);
        this.maxOpsQueryRows = Math.max(100, maxOpsQueryRows);
        this.maxMemoryRows = Math.max(10, maxMemoryRows);
    }

    /** 追加一条防篡改业务审计（供拦截器与导出留痕调用，失败只记日志不阻断业务）。 */
    public void appendBusinessAudit(String actorType, String actorId, String actorRole, String actionCode,
                                    String entityType, String entityId, String deviceCode,
                                    String requestId, String traceId, Map<String, Object> extraDetail) {
        try {
            Instant now = Instant.now();
            String occurredIso = formatHashTime(now);
            ObjectNode detail = mapper.createObjectNode();
            detail.put("audit_chain", BIZ_CHAIN_TAG);
            detail.put("audit_time", occurredIso);
            String scopedProject = resolveWriteProject();
            String scopedRegion = resolveWriteRegion();
            if (scopedProject != null) detail.put("project_id", scopedProject);
            if (scopedRegion != null) detail.put("region_id", scopedRegion);
            detail.put("subsystem_code", "SCS");
            if (extraDetail != null) {
                extraDetail.forEach((k, v) -> {
                    if (v != null && !"audit_chain".equals(k) && !"audit_time".equals(k)) detail.putPOJO(k, v);
                });
            }
            if (deviceCode != null && !deviceCode.isBlank()) detail.put("device_code", deviceCode);
            String canonicalDetail = mapper.writeValueAsString(canonicalizeNode(detail));
            String id = UUID.randomUUID().toString();

            String safeActorType = normalizeActorType(actorType);
            String safeActorId = clip(actorId == null || actorId.isBlank() ? "unknown" : actorId, 128);
            String safeActorRole = clip(actorRole, 40);
            String safeAction = clip(actionCode == null || actionCode.isBlank() ? "ACTION" : actionCode, 96);
            String safeEntityType = clip(entityType == null || entityType.isBlank() ? "API_RESOURCE" : entityType, 40);
            String safeEntityId = clip(entityId == null || entityId.isBlank() ? "unknown" : entityId, 128);

            if (serverMode && jdbc != null && dataSource != null) {
                insertChainRowToDb(id, Timestamp.from(now), safeActorType, safeActorId, safeActorRole, safeAction,
                        safeEntityType, safeEntityId, clip(requestId, 128), clip(traceId, 128), canonicalDetail);
            } else {
                synchronized (this) {
                    String prevHash = memoryAudit.isEmpty()
                            ? memoryAnchorPrevHash
                            : memoryAudit.get(memoryAudit.size() - 1).eventHash();
                    String hash = computeHash(prevHash, safeActorType, safeActorId, safeAction, safeEntityType, safeEntityId, occurredIso, canonicalDetail);
                    memoryAudit.add(new RawEventRow(id, occurredIso, safeActorType, safeActorId, safeActorRole, safeAction,
                            safeEntityType, safeEntityId, clip(requestId, 128), clip(traceId, 128), canonicalDetail, prevHash, hash));
                    while (memoryAudit.size() > maxMemoryRows) {
                        RawEventRow evicted = memoryAudit.remove(0);
                        memoryAnchorPrevHash = evicted.eventHash();
                        memoryTruncated = true;
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("业务审计写入失败 action={} entity={}: {}", actionCode, entityId, ex.getMessage());
        }
    }

    /**
     * 在独立事务内获取 PG advisory xact lock 后读取链尾并 INSERT，保证多 Pod 并发写入时 previous_hash 不分叉。
     * site_id 置 NULL（线上 safety.site 未预置对应行时避免外键失败），项目/区域归属保存在 detail 中。
     */
    private void insertChainRowToDb(String id, Timestamp ts, String actorType, String actorId, String actorRole,
                                    String actionCode, String entityType, String entityId, String requestId,
                                    String traceId, String canonicalDetail) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            boolean auto = conn.getAutoCommit();
            try {
                conn.setAutoCommit(false);
                try (PreparedStatement lockPs = conn.prepareStatement(DB_ADVISORY_LOCK_SQL)) {
                    lockPs.execute();
                }
                // Read DB server clock AFTER acquiring the lock, and enforce strict monotonicity on microsecond ties
                ChainTail tail = latestChainTail(conn);
                Timestamp dbNow = ensureMonotonic(readDbNow(conn), tail.occurredAt());
                long nextSeq = tail.chainSeq() + 1L;
                String occurredIso = formatHashTime(dbNow.toInstant());
                ObjectNode patched = (ObjectNode) mapper.readTree(canonicalDetail);
                patched.put("audit_time", occurredIso);
                patched.put("chain_seq", nextSeq);
                canonicalDetail = mapper.writeValueAsString(canonicalizeNode(patched));
                ts = dbNow;
                String prevHash = tail.eventHash();
                String hash = computeHash(prevHash, actorType, actorId, actionCode, entityType, entityId,
                        occurredIso, canonicalDetail);
                String insertSql = "INSERT INTO " + ScsDatabaseSchemas.interlockTable("audit_event")
                        + " (audit_event_id, site_id, actor_type, actor_id, actor_role, action_code, entity_type, entity_id,"
                        + " request_id, trace_id, previous_hash, event_hash, detail, occurred_at)"
                        + " VALUES (CAST(? AS uuid), NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?)";
                try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                    int i = 1;
                    ps.setString(i++, id);
                    ps.setString(i++, actorType);
                    ps.setString(i++, actorId);
                    ps.setString(i++, actorRole);
                    ps.setString(i++, actionCode);
                    ps.setString(i++, entityType);
                    ps.setString(i++, entityId);
                    ps.setString(i++, requestId);
                    ps.setString(i++, traceId);
                    ps.setString(i++, prevHash);
                    ps.setString(i++, hash);
                    ps.setString(i++, canonicalDetail);
                    ps.setTimestamp(i, ts);
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(auto);
            }
        }
    }

    private Timestamp readDbNow(Connection conn) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("SELECT clock_timestamp()"); var rs = ps.executeQuery()) {
            if (rs.next()) return rs.getTimestamp(1);
        }
        return new Timestamp(System.currentTimeMillis());
    }

    private ChainTail latestChainTail(Connection conn) throws Exception {
        String sql = "SELECT event_hash, occurred_at, detail ->> 'chain_seq' AS chain_seq FROM "
                + ScsDatabaseSchemas.interlockTable("audit_event")
                + " WHERE detail ->> 'audit_chain' = ?"
                + " ORDER BY occurred_at DESC, COALESCE(NULLIF(detail ->> 'chain_seq', ''), '0')::bigint DESC, audit_event_id DESC LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, BIZ_CHAIN_TAG);
            try (var rs = ps.executeQuery()) {
                if (rs.next() && rs.getString(1) != null) {
                    Timestamp prevTs = null;
                    try { prevTs = rs.getTimestamp(2); } catch (Exception ignored) {}
                    long prevSeq = 0L;
                    try {
                        String rawSeq = rs.getString(3);
                        if (rawSeq != null && !rawSeq.isBlank()) prevSeq = Long.parseLong(rawSeq.trim());
                    } catch (Exception ignored) {}
                    return new ChainTail(rs.getString(1), prevTs, prevSeq);
                }
            }
        }
        return new ChainTail(GENESIS_PREV_HASH, null, 0L);
    }

    private static Timestamp ensureMonotonic(Timestamp candidate, Timestamp previous) {
        if (previous == null || candidate == null) return candidate;
        if (candidate.after(previous)) return candidate;
        long sec = previous.getTime() / 1000L;
        int nanos = previous.getNanos() + 1_000; // +1 microsecond tie-breaker
        if (nanos >= 1_000_000_000) {
            sec += 1L;
            nanos -= 1_000_000_000;
        }
        Timestamp bumped = new Timestamp(sec * 1000L);
        bumped.setNanos(nanos);
        return bumped;
    }

    public AuditQueryResult query(String actor, String device, String action, String origin,
                                  String from, String to, Integer page, Integer pageSize) {
        return query(actor, device, action, origin, null, from, to, page, pageSize);
    }

    /** 带工单号（TaskID）过滤的检索；taskId 为空时与旧签名行为完全一致。 */
    public AuditQueryResult query(String actor, String device, String action, String origin, String taskId,
                                  String from, String to, Integer page, Integer pageSize) {
        OffsetDateTime fromAt = parseIso(from);
        OffsetDateTime toAt = parseIso(to);
        if (fromAt != null && toAt != null && fromAt.isAfter(toAt)) {
            throw ApiException.badRequest("开始时间 from 不能晚于结束时间 to");
        }
        List<AuditRecord> all = collectFiltered(actor, device, action, origin, taskId, fromAt, toAt);
        all.sort(Comparator.comparing(AuditLogService::recordInstant).reversed());
        int p = page == null || page < 1 ? 1 : page;
        int ps = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 200);
        int fromIdx = Math.min((p - 1) * ps, all.size());
        int toIdx = Math.min(fromIdx + ps, all.size());
        long biz = all.stream().filter(r -> "BUSINESS".equals(r.origin())).count();
        long ops = all.stream().filter(r -> "OPS".equals(r.origin())).count();
        Map<String, String> stats = new LinkedHashMap<>();
        stats.put("business", String.valueOf(biz));
        stats.put("ops", String.valueOf(ops));
        return new AuditQueryResult(all.size(), p, ps, all.subList(fromIdx, toIdx), stats);
    }

    /** CSV 导出：UTF-8 BOM + 防公式注入 + 上限 5000 条，并写一条 AUDIT_LOG_EXPORT 自审计记录。 */
    public byte[] exportCsv(String actor, String device, String action, String origin, String from, String to) {
        return exportCsv(actor, device, action, origin, null, from, to);
    }

    /** 带工单号（TaskID）过滤的 CSV 导出；taskId 为空时与旧签名行为完全一致。 */
    public byte[] exportCsv(String actor, String device, String action, String origin, String taskId,
                            String from, String to) {
        OffsetDateTime fromAt = parseIso(from);
        OffsetDateTime toAt = parseIso(to);
        if (fromAt != null && toAt != null && fromAt.isAfter(toAt)) {
            throw ApiException.badRequest("开始时间 from 不能晚于结束时间 to");
        }
        List<AuditRecord> rows = collectFiltered(actor, device, action, origin, taskId, fromAt, toAt);
        rows.sort(Comparator.comparing(AuditLogService::recordInstant).reversed());
        if (rows.size() > maxExport) {
            throw ApiException.unprocessable("导出记录超过 " + maxExport + " 条，请缩小时间或设备范围");
        }
        String operator = ScsRequestActor.subject().orElseGet(() -> ScsRequestActor.displayName().orElse("system"));
        String actorRole = resolveActorRole();
        String traceId = MDC.get("traceId");
        appendBusinessAudit("USER", operator, actorRole,
                "AUDIT_LOG_EXPORT", "AUDIT_LOG", "EXPORT", device,
                UUID.randomUUID().toString().substring(0, 8), traceId,
                Map.of("row_count", rows.size(), "filter_device", device == null ? "" : device,
                        "filter_actor", actor == null ? "" : actor, "filter_action", action == null ? "" : action,
                        "filter_task", taskId == null ? "" : taskId));

        StringBuilder csv = new StringBuilder("\uFEFF");
        appendCsvRow(csv, "序号", "时间", "来源", "操作人类型", "操作人/主体", "操作/事件类型", "设备编号",
                "对象类型", "对象标识", "工单号", "TraceID", "内容摘要", "哈希链摘要");
        int idx = 1;
        for (AuditRecord r : rows) {
            appendCsvRow(csv, idx++, r.time(), "BUSINESS".equals(r.origin()) ? "业务操作审计" : "运维事件",
                    r.actorType(), r.actorId(), r.actionCode(), r.deviceCode() == null ? "" : r.deviceCode(),
                    r.entityType(), r.entityId(), r.taskId(), r.traceId(), r.summary(), r.eventHash());
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 哈希链完整性核验：按链顺序重算 event_hash 并核对 previous_hash 连续性；触及上限时显式返回 truncated=true。 */
    public IntegrityReport verifyIntegrity() {
        return verifyIntegrity(null);
    }

    /**
     * 哈希链完整性核验（支持可选 taskId 按工单/单据号即时重算核验）。
     * <ul>
     *   <li>未传 {@code taskId}：对全链前 {@code maxChainRows} 条顺序核验 {@code previous_hash} 连续性与 {@code event_hash} 摘要；</li>
     *   <li>传入 {@code taskId}：在当前多租户授权作用域内按整号匹配该单据关联审计记录，逐条重算 SHA-256 哈希摘要并核验前驱锚点存在性，返回匹配条数、完整性状态与毫秒级耗时 {@code elapsedMs}。</li>
     * </ul>
     */
    public IntegrityReport verifyIntegrity(String taskId) {
        long startNs = System.nanoTime();
        String normalizedTask = (taskId == null || taskId.isBlank()) ? null : taskId.trim();
        if (normalizedTask != null) {
            if (normalizedTask.length() > 128 || !normalizedTask.matches("[A-Za-z0-9_.:/-]+")) {
                throw ApiException.badRequest("单据/工单号 taskId 格式不合法: " + taskId);
            }
            return verifyTaskIntegrity(normalizedTask, startNs);
        }

        var ctx = ScsCentralScope.current();
        if (ctx != null && ctx.scopeMode() == ScopeSql.Mode.DENY) {
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            return new IntegrityReport(true, 0, null, "当前作用域无授权审计记录", nowIso(), false, null, elapsedMs);
        }

        List<RawEventRow> chain = new ArrayList<>();
        boolean truncated = false;
        String expectedPrev = GENESIS_PREV_HASH;
        if (serverMode && jdbc != null) {
            try {
                List<RawEventRow> fetched = jdbc.query(
                        "SELECT audit_event_id::text AS id, occurred_at, actor_type, actor_id, action_code, entity_type, entity_id,"
                                + " detail::text AS detail_text, previous_hash, event_hash FROM "
                                + ScsDatabaseSchemas.interlockTable("audit_event")
                                + " WHERE detail ->> 'audit_chain' = :chain"
                                + " ORDER BY occurred_at ASC, COALESCE(NULLIF(detail ->> 'chain_seq', ''), '0')::bigint ASC, audit_event_id ASC"
                                + " LIMIT :maxRows",
                        new MapSqlParameterSource().addValue("chain", BIZ_CHAIN_TAG).addValue("maxRows", maxChainRows + 1),
                        (rs, i) -> {
                            Timestamp ts = rs.getTimestamp("occurred_at");
                            String detailText = rs.getString("detail_text");
                            String iso = extractDetailTime(detailText).orElseGet(() -> ts == null ? "" : formatHashTime(ts.toInstant()));
                            return new RawEventRow(rs.getString("id"), iso, rs.getString("actor_type"), rs.getString("actor_id"),
                                    null, rs.getString("action_code"), rs.getString("entity_type"), rs.getString("entity_id"),
                                    null, null, detailText, rs.getString("previous_hash"), rs.getString("event_hash"));
                        });
                if (fetched.size() > maxChainRows) {
                    truncated = true;
                    chain.addAll(fetched.subList(0, maxChainRows));
                } else {
                    chain.addAll(fetched);
                }
            } catch (Exception ex) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                return new IntegrityReport(false, 0, null, "审计表读取失败: " + ex.getMessage(), nowIso(), false, null, elapsedMs);
            }
        } else {
            synchronized (this) {
                expectedPrev = memoryAnchorPrevHash;
                truncated = memoryTruncated;
                chain.addAll(memoryAudit);
            }
        }

        String firstBroken = null;
        String brokenReason = null;
        int checked = 0;
        for (RawEventRow r : chain) {
            String canonicalDetail = canonicalizeJson(r.detailJson());
            String expectedHash = computeHash(r.prevHash(), r.actorType(), r.actorId(), r.actionCode(), r.entityType(),
                    r.entityId(), r.tsIso(), canonicalDetail);
            boolean linkOk = expectedPrev.equals(r.prevHash());
            boolean hashOk = expectedHash.equals(r.eventHash());
            checked++;
            if ((!linkOk || !hashOk) && firstBroken == null) {
                firstBroken = r.id();
                brokenReason = !linkOk ? "previous_hash 链断裂" : "event_hash 内容摘要不一致（记录可能被篡改）";
            }
            expectedPrev = r.eventHash();
        }
        String okDetail = truncated
                ? "已核验窗口内 " + checked + " 条审计记录均完整，但总记录数超出单次核验上限（结果已截断，未覆盖全链）"
                : "审计哈希链完整，未发现篡改或断链";
        long elapsedMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        return new IntegrityReport(firstBroken == null, checked, firstBroken,
                firstBroken == null ? okDetail : brokenReason, nowIso(), truncated, null, elapsedMs);
    }

    private IntegrityReport verifyTaskIntegrity(String normalizedTask, long startNs) {
        var ctx = ScsCentralScope.current();
        if (ctx != null && (ctx.scopeMode() == ScopeSql.Mode.DENY
                || (!ctx.global() && (ctx.activeScope() == null || ctx.activeScope().isEmpty())))) {
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            return new IntegrityReport(true, 0, null,
                    "当前授权范围内未检索到单据 " + normalizedTask + " 的上链审计记录",
                    nowIso(), false, normalizedTask, elapsedMs);
        }

        java.util.regex.Pattern exactTask = exactTaskPattern(normalizedTask);
        List<RawEventRow> matched = new ArrayList<>();
        Set<String> validAnchors = new java.util.HashSet<>();
        validAnchors.add(GENESIS_PREV_HASH);
        boolean truncated = false;

        if (serverMode && jdbc != null) {
            try {
                MapSqlParameterSource params = new MapSqlParameterSource()
                        .addValue("chain", BIZ_CHAIN_TAG, Types.VARCHAR)
                        .addValue("taskLike", likeParam(normalizedTask), Types.VARCHAR)
                        .addValue("maxRows", maxQueryRows + 1, Types.INTEGER);
                StringBuilder sql = new StringBuilder(
                        "SELECT audit_event_id::text AS id, occurred_at, actor_type, actor_id, action_code, entity_type,"
                                + " entity_id, request_id, trace_id, detail::text AS detail_text, previous_hash, event_hash FROM "
                                + ScsDatabaseSchemas.interlockTable("audit_event")
                                + " WHERE detail ->> 'audit_chain' = :chain"
                                + " AND (entity_id ILIKE CAST(:taskLike AS varchar)"
                                + " OR COALESCE(request_id, '') ILIKE CAST(:taskLike AS varchar)"
                                + " OR detail::text ILIKE CAST(:taskLike AS varchar))");
                appendScopeSqlPushdown(sql, params, ctx);
                sql.append(" ORDER BY occurred_at ASC, COALESCE(NULLIF(detail ->> 'chain_seq', ''), '0')::bigint ASC, audit_event_id ASC"
                        + " LIMIT :maxRows");
                List<RawEventRow> fetched = jdbc.query(sql.toString(), params, (rs, i) -> {
                    Timestamp ts = rs.getTimestamp("occurred_at");
                    String detailText = rs.getString("detail_text");
                    String iso = extractDetailTime(detailText).orElseGet(() -> ts == null ? "" : formatHashTime(ts.toInstant()));
                    return new RawEventRow(rs.getString("id"), iso, rs.getString("actor_type"), rs.getString("actor_id"),
                            null, rs.getString("action_code"), rs.getString("entity_type"), rs.getString("entity_id"),
                            rs.getString("request_id"), rs.getString("trace_id"), detailText,
                            rs.getString("previous_hash"), rs.getString("event_hash"));
                });
                if (fetched.size() > maxQueryRows) {
                    truncated = true;
                    fetched = fetched.subList(0, maxQueryRows);
                }
                for (RawEventRow r : fetched) {
                    AuditRecord rec = toRecord(r, "BUSINESS");
                    if (inCurrentScope(r.detailJson())
                            && matchesExactTask(rec, r.requestId(), exactTask)) {
                        matched.add(r);
                    }
                }
                Set<String> prevToLookup = new java.util.LinkedHashSet<>();
                for (RawEventRow r : matched) {
                    if (r.prevHash() != null && !r.prevHash().isBlank() && !GENESIS_PREV_HASH.equals(r.prevHash())) {
                        prevToLookup.add(r.prevHash());
                    }
                }
                if (!prevToLookup.isEmpty()) {
                    List<String> foundAnchors = jdbc.queryForList(
                            "SELECT event_hash FROM " + ScsDatabaseSchemas.interlockTable("audit_event")
                                    + " WHERE detail ->> 'audit_chain' = :chain AND event_hash IN (:hashes)",
                            new MapSqlParameterSource()
                                    .addValue("chain", BIZ_CHAIN_TAG)
                                    .addValue("hashes", prevToLookup),
                            String.class);
                    validAnchors.addAll(foundAnchors);
                }
            } catch (Exception ex) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                return new IntegrityReport(false, 0, null, "审计表读取失败: " + ex.getMessage(),
                        nowIso(), false, normalizedTask, elapsedMs);
            }
        } else {
            List<RawEventRow> snapshot;
            synchronized (this) {
                validAnchors.add(memoryAnchorPrevHash);
                truncated = memoryTruncated;
                snapshot = new ArrayList<>(memoryAudit);
            }
            for (RawEventRow r : snapshot) {
                AuditRecord rec = toRecord(r, "BUSINESS");
                if (inCurrentScope(r.detailJson())
                        && matchesExactTask(rec, r.requestId(), exactTask)) {
                    matched.add(r);
                }
                if (r.eventHash() != null && !r.eventHash().isBlank()) {
                    validAnchors.add(r.eventHash());
                }
            }
        }

        String firstBroken = null;
        String brokenReason = null;
        int checked = 0;
        for (RawEventRow r : matched) {
            String canonicalDetail = canonicalizeJson(r.detailJson());
            String expectedHash = computeHash(r.prevHash(), r.actorType(), r.actorId(), r.actionCode(), r.entityType(),
                    r.entityId(), r.tsIso(), canonicalDetail);
            boolean linkOk = r.prevHash() != null && validAnchors.contains(r.prevHash());
            boolean hashOk = expectedHash.equals(r.eventHash());
            checked++;
            if ((!linkOk || !hashOk) && firstBroken == null) {
                firstBroken = r.id();
                brokenReason = !linkOk ? "previous_hash 前驱锚点缺失或断链" : "event_hash 内容摘要不一致（记录可能被篡改）";
            }
        }
        long elapsedMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        String okDetail;
        if (checked == 0) {
            okDetail = truncated
                    ? "当前授权范围内单次核验窗口（结果已截断）未检索到单据 " + normalizedTask + " 的上链审计记录"
                    : "当前授权范围内未检索到单据 " + normalizedTask + " 的上链审计记录";
        } else {
            okDetail = "单据 " + normalizedTask + " 共 " + checked + " 条审计记录哈希重算与前驱锚点核验通过"
                    + (truncated ? "（单次核验窗口结果已截断，仅覆盖窗口内记录）" : "");
        }
        return new IntegrityReport(firstBroken == null, checked, firstBroken,
                firstBroken == null ? okDetail : brokenReason, nowIso(), truncated, normalizedTask, elapsedMs);
    }

    /**
     * 读取最近批次级去重键（供 EdgeIngestReconcileService 重启恢复幂等索引，单次查询 O(1)）。
     * 优先读取批次审计 detail.acceptedDedupKeys，同时向后兼容历史单条去重审计 detail.dedupKey。
     */
    public java.util.Set<String> loadRecentDedupKeys(String batchActionCode, String legacyItemActionCode,
                                                     String fromIso, int maxBatches) {
        var ctx = ScsCentralScope.current();
        if (ctx != null && ctx.scopeMode() == ScopeSql.Mode.DENY) {
            return java.util.Set.of();
        }
        OffsetDateTime fromAt = parseIso(fromIso);
        int limit = Math.max(1, Math.min(maxBatches, 500));
        List<RawEventRow> rows = new ArrayList<>();
        if (serverMode && jdbc != null) {
            try {
                MapSqlParameterSource params = new MapSqlParameterSource()
                        .addValue("chain", BIZ_CHAIN_TAG, Types.VARCHAR)
                        .addValue("batchAction", batchActionCode, Types.VARCHAR)
                        .addValue("legacyAction", legacyItemActionCode, Types.VARCHAR)
                        .addValue("fromAt", fromAt == null ? null : Timestamp.from(fromAt.toInstant()), Types.TIMESTAMP)
                        .addValue("maxRows", limit, Types.INTEGER);
                StringBuilder sql = new StringBuilder(
                        "SELECT audit_event_id::text AS id, occurred_at, actor_type, actor_id, action_code, entity_type,"
                                + " entity_id, request_id, trace_id, detail::text AS detail_text, previous_hash, event_hash FROM "
                                + ScsDatabaseSchemas.interlockTable("audit_event")
                                + " WHERE detail ->> 'audit_chain' = :chain"
                                + " AND (action_code = :batchAction OR action_code = :legacyAction)"
                                + " AND (CAST(:fromAt AS timestamp with time zone) IS NULL OR occurred_at >= :fromAt)");
                appendScopeSqlPushdown(sql, params, ctx);
                sql.append(" ORDER BY occurred_at DESC LIMIT :maxRows");
                rows = jdbc.query(sql.toString(), params, (rs, i) -> {
                    Timestamp ts = rs.getTimestamp("occurred_at");
                    String detailText = rs.getString("detail_text");
                    String iso = extractDetailTime(detailText).orElseGet(() -> ts == null ? "" : formatHashTime(ts.toInstant()));
                    return new RawEventRow(rs.getString("id"), iso, rs.getString("actor_type"), rs.getString("actor_id"),
                            null, rs.getString("action_code"), rs.getString("entity_type"), rs.getString("entity_id"),
                            rs.getString("request_id"), rs.getString("trace_id"), detailText,
                            rs.getString("previous_hash"), rs.getString("event_hash"));
                });
            } catch (Exception ex) {
                log.warn("加载批次去重键失败: {}", ex.getMessage());
                throw new IllegalStateException("加载批次去重键失败: " + ex.getMessage(), ex);
            }
        } else {
            synchronized (this) {
                for (int i = memoryAudit.size() - 1; i >= 0 && rows.size() < limit; i--) {
                    RawEventRow r = memoryAudit.get(i);
                    if ((batchActionCode.equals(r.actionCode()) || legacyItemActionCode.equals(r.actionCode()))
                            && inCurrentScope(r.detailJson())) {
                        rows.add(r);
                    }
                }
            }
        }
        java.util.Set<String> keys = new java.util.LinkedHashSet<>();
        for (RawEventRow r : rows) {
            if (!inCurrentScope(r.detailJson())) continue;
            if (fromAt != null) {
                try {
                    if (OffsetDateTime.parse(r.tsIso()).isBefore(fromAt)) continue;
                } catch (Exception ignored) {
                }
            }
            try {
                JsonNode node = r.detailJson() == null ? null : mapper.readTree(r.detailJson());
                if (node != null) {
                    JsonNode arr = node.path("acceptedDedupKeys");
                    if (arr.isArray()) {
                        for (JsonNode item : arr) {
                            if (item.isTextual() && !item.asText().isBlank()) {
                                keys.add(item.asText().trim());
                            }
                        }
                    }
                    JsonNode single = node.get("dedupKey");
                    if (single != null && single.isTextual() && !single.asText().isBlank()) {
                        keys.add(single.asText().trim());
                    }
                }
            } catch (Exception ignored) {
            }
            if (legacyItemActionCode.equals(r.actionCode()) && r.entityId() != null && !r.entityId().isBlank()) {
                keys.add(r.entityId().trim());
            }
        }
        return keys;
    }

    /** 仅供测试模拟篡改审计内容使用（package-private）。 */
    public void corruptMemoryEntryActionForTest(int index, String tamperedAction) {
        RawEventRow r = memoryAudit.get(index);
        memoryAudit.set(index, new RawEventRow(r.id(), r.tsIso(), r.actorType(), r.actorId(), r.actorRole(),
                tamperedAction, r.entityType(), r.entityId(), r.requestId(), r.traceId(), r.detailJson(), r.prevHash(), r.eventHash()));
    }

    /** 内部使用：测试重置内存数据与锚点。 */
    public void clearMemoryForTest() {
        synchronized (this) {
            memoryAudit.clear();
            memoryOps.clear();
            memoryAnchorPrevHash = GENESIS_PREV_HASH;
            memoryTruncated = false;
        }
    }

    /** 内部使用：仅供单测注入 OPS 内存行以验证跨时区混排。 */
    public void appendMemoryOpsForTest(String id, String tsIso, String deviceCode, String actionCode, String summary) {
        ObjectNode detail = mapper.createObjectNode();
        detail.put("summary", summary == null ? "" : summary);
        if (deviceCode != null) detail.put("device_code", deviceCode);
        String p = resolveWriteProject();
        String r = resolveWriteRegion();
        if (p != null) detail.put("project_id", p);
        if (r != null) detail.put("region_id", r);
        try {
            memoryOps.add(new RawEventRow(id, tsIso, "DEVICE", deviceCode == null ? "edge-node" : deviceCode,
                    "DEVICE", actionCode, "OPS_EVENT", deviceCode == null ? "ops" : deviceCode,
                    null, null, mapper.writeValueAsString(detail), null, null));
        } catch (Exception ignored) {
        }
    }

    private List<AuditRecord> collectFiltered(String actor, String device, String action, String origin,
                                              String taskId, OffsetDateTime fromAt, OffsetDateTime toAt) {
        List<AuditRecord> result = new ArrayList<>();
        boolean includeBiz = origin == null || origin.isBlank() || "all".equalsIgnoreCase(origin) || "BUSINESS".equalsIgnoreCase(origin);
        boolean includeOps = origin == null || origin.isBlank() || "all".equalsIgnoreCase(origin) || "OPS".equalsIgnoreCase(origin);

        if (includeBiz) {
            List<RawEventRow> bizRows = new ArrayList<>();
            if (serverMode && jdbc != null) {
                var ctx = ScsCentralScope.current();
                if (ctx == null || ctx.scopeMode() != ScopeSql.Mode.DENY) {
                    try {
                        MapSqlParameterSource params = new MapSqlParameterSource()
                                .addValue("chain", BIZ_CHAIN_TAG, Types.VARCHAR)
                                .addValue("fromAt", fromAt == null ? null : Timestamp.from(fromAt.toInstant()), Types.TIMESTAMP)
                                .addValue("toAt", toAt == null ? null : Timestamp.from(toAt.toInstant()), Types.TIMESTAMP)
                                .addValue("actor", likeParam(actor), Types.VARCHAR)
                                .addValue("action", likeParam(action), Types.VARCHAR)
                                .addValue("device", likeParam(device), Types.VARCHAR)
                                .addValue("taskId", likeParam(taskId), Types.VARCHAR)
                                .addValue("maxRows", maxQueryRows, Types.INTEGER);
                        StringBuilder sql = new StringBuilder(
                                "SELECT audit_event_id::text AS id, occurred_at, actor_type, actor_id, action_code, entity_type,"
                                        + " entity_id, request_id, trace_id, detail::text AS detail_text, previous_hash, event_hash FROM "
                                        + ScsDatabaseSchemas.interlockTable("audit_event")
                                        + " WHERE detail ->> 'audit_chain' = :chain"
                                        + " AND (CAST(:fromAt AS timestamp with time zone) IS NULL OR occurred_at >= :fromAt)"
                                        + " AND (CAST(:toAt AS timestamp with time zone) IS NULL OR occurred_at <= :toAt)"
                                        + " AND (CAST(:actor AS varchar) IS NULL OR actor_id ILIKE CAST(:actor AS varchar))"
                                        + " AND (CAST(:action AS varchar) IS NULL OR action_code ILIKE CAST(:action AS varchar))"
                                        + " AND (CAST(:device AS varchar) IS NULL OR entity_id ILIKE CAST(:device AS varchar) OR detail::text ILIKE CAST(:device AS varchar) OR COALESCE(request_id, '') ILIKE CAST(:device AS varchar))"
                                        + " AND (CAST(:taskId AS varchar) IS NULL OR entity_id ILIKE CAST(:taskId AS varchar) OR detail::text ILIKE CAST(:taskId AS varchar))");
                        appendScopeSqlPushdown(sql, params, ctx);
                        sql.append(" ORDER BY occurred_at DESC LIMIT :maxRows");
                        bizRows = jdbc.query(sql.toString(), params, (rs, i) -> {
                            Timestamp ts = rs.getTimestamp("occurred_at");
                            String detailText = rs.getString("detail_text");
                            String iso = extractDetailTime(detailText).orElseGet(() -> ts == null ? "" : formatHashTime(ts.toInstant()));
                            return new RawEventRow(rs.getString("id"), iso, rs.getString("actor_type"), rs.getString("actor_id"),
                                    null, rs.getString("action_code"), rs.getString("entity_type"), rs.getString("entity_id"),
                                    rs.getString("request_id"), rs.getString("trace_id"), detailText,
                                    rs.getString("previous_hash"), rs.getString("event_hash"));
                        });
                    } catch (Exception ex) {
                        log.warn("读取业务审计表失败: {}", ex.getMessage());
                    }
                }
            } else {
                bizRows.addAll(memoryAudit);
            }
            for (RawEventRow r : bizRows) {
                AuditRecord rec = toRecord(r, "BUSINESS");
                if (passesFilter(rec, actor, device, action, taskId, fromAt, toAt) && inCurrentScope(r.detailJson())) {
                    result.add(rec);
                }
            }
        }

        if (includeOps) {
            List<AuditRecord> opsRows = new ArrayList<>();
            if (serverMode && scopedJdbc != null) {
                try {
                    MapSqlParameterSource params = new MapSqlParameterSource()
                            .addValue("fromAt", fromAt == null ? null : Timestamp.from(fromAt.toInstant()), Types.TIMESTAMP)
                            .addValue("toAt", toAt == null ? null : Timestamp.from(toAt.toInstant()), Types.TIMESTAMP)
                            .addValue("device", likeParam(device), Types.VARCHAR)
                            .addValue("action", likeParam(action), Types.VARCHAR)
                            .addValue("actor", likeParam(actor), Types.VARCHAR)
                            .addValue("taskId", likeParam(taskId), Types.VARCHAR)
                            .addValue("maxOpsRows", maxOpsQueryRows, Types.INTEGER);
                    // 经由 ScsScopedJdbcTemplate 自动应用 ScsCentralScope 多元组 SQL 隔离，绝不硬编码特定项目/区域
                    String rawSql = "SELECT id::text AS id, edge_node_code, log_level, event_type, message, trace_id, occurred_at FROM "
                            + ScsDatabaseSchemas.legacyTable("ops_event_log")
                            + " WHERE (subsystem_code = 'SCS' OR subsystem_code IS NULL)"
                            + " AND (CAST(:fromAt AS timestamp with time zone) IS NULL OR occurred_at >= :fromAt)"
                            + " AND (CAST(:toAt AS timestamp with time zone) IS NULL OR occurred_at <= :toAt)"
                            + " AND (CAST(:device AS varchar) IS NULL OR edge_node_code ILIKE CAST(:device AS varchar) OR message ILIKE CAST(:device AS varchar))"
                            + " AND (CAST(:action AS varchar) IS NULL OR event_type ILIKE CAST(:action AS varchar))"
                            + " AND (CAST(:actor AS varchar) IS NULL OR edge_node_code ILIKE CAST(:actor AS varchar) OR message ILIKE CAST(:actor AS varchar))"
                            + " AND (CAST(:taskId AS varchar) IS NULL OR message ILIKE CAST(:taskId AS varchar))"
                            + " ORDER BY occurred_at DESC LIMIT :maxOpsRows";
                    String sql = scopedJdbcWrapped
                            ? rawSql
                            : ScsScopedSql.apply(ScsDatabaseSchemas.qualifyLegacySql(rawSql), ScsCentralScope.current());
                    opsRows = scopedJdbc.query(sql, params, (rs, i) -> {
                        Timestamp ts = rs.getTimestamp("occurred_at");
                        String iso = ts == null ? "" : ts.toInstant().atZone(ZONE).toOffsetDateTime().toString();
                        String node = rs.getString("edge_node_code");
                        return new AuditRecord("ops-" + rs.getString("id"), "OPS", iso, "DEVICE",
                                node == null ? "edge-node" : node, rs.getString("event_type"), node,
                                "OPS_EVENT", node == null ? "ops" : node, rs.getString("trace_id"), rs.getString("message"), null, null,
                                extractTaskId(rs.getString("message")));
                    });
                } catch (Exception ex) {
                    log.warn("读取运维事件表失败: {}", ex.getMessage());
                }
            } else {
                for (RawEventRow r : memoryOps) {
                    if (inCurrentScope(r.detailJson())) opsRows.add(toRecord(r, "OPS"));
                }
            }
            for (AuditRecord r : opsRows) {
                if (passesFilter(r, actor, device, action, taskId, fromAt, toAt)) result.add(r);
            }
        }
        return result;
    }

    private AuditRecord toRecord(RawEventRow r, String origin) {
        String summary = "";
        String device = null;
        try {
            if (r.detailJson() != null) {
                JsonNode node = mapper.readTree(r.detailJson());
                if (node.hasNonNull("summary")) summary = node.get("summary").asText();
                else if (node.hasNonNull("detail")) summary = node.get("detail").asText();
                if (node.hasNonNull("device_code")) device = node.get("device_code").asText();
            }
        } catch (Exception ignored) {
        }
        if (summary.isBlank()) summary = r.actionCode() + " " + r.entityId();
        String taskId = extractTaskId(r.detailJson(), r.entityId());
        return new AuditRecord(r.id(), origin, r.tsIso(), r.actorType(), r.actorId(), r.actionCode(),
                device, r.entityType(), r.entityId(), r.traceId(), summary, r.eventHash(), r.prevHash(), taskId);
    }

    /** 单号整号匹配：前后不得再连着字母数字（含以 - 或 _ 连接的后缀），防止 GY000001 串到 GY0000010 / GY000001-2。 */
    private static java.util.regex.Pattern exactTaskPattern(String taskId) {
        return java.util.regex.Pattern.compile(
                "(?<![A-Za-z0-9])(?<![A-Za-z0-9][-_])" + java.util.regex.Pattern.quote(taskId) + "(?![-_]?[A-Za-z0-9])",
                java.util.regex.Pattern.CASE_INSENSITIVE);
    }

    private static boolean matchesExactTask(AuditRecord r, String requestId, java.util.regex.Pattern exactTask) {
        for (String text : new String[]{r.taskId(), r.entityId(), r.summary(), requestId}) {
            if (text != null && exactTask.matcher(text).find()) return true;
        }
        return false;
    }

    private static boolean passesFilter(AuditRecord r, String actor, String device, String action,
                                        String taskId, OffsetDateTime fromAt, OffsetDateTime toAt) {
        Instant ts = parseInstantOrNull(r.time());
        if (fromAt != null && ts != null && ts.isBefore(fromAt.toInstant())) return false;
        if (toAt != null && ts != null && ts.isAfter(toAt.toInstant())) return false;
        if (actor != null && !actor.isBlank() && !containsIgnoreCase(r.actorId(), actor)
                && !containsIgnoreCase(r.summary(), actor)) return false;
        if (action != null && !action.isBlank() && !containsIgnoreCase(r.actionCode(), action)) return false;
        if (device != null && !device.isBlank() && !containsIgnoreCase(r.deviceCode(), device)
                && !containsIgnoreCase(r.entityId(), device) && !containsIgnoreCase(r.summary(), device)) return false;
        if (taskId != null && !taskId.isBlank() && !containsIgnoreCase(r.taskId(), taskId)
                && !containsIgnoreCase(r.entityId(), taskId) && !containsIgnoreCase(r.summary(), taskId)) return false;
        return true;
    }

    /** 从审计明细 JSON 或对象标识中解析工单号（TaskID）；解析不到返回 null。 */
    private static String extractTaskId(String detailJson, String entityId) {
        java.util.Optional<String> fromJson = com.bproject.safety.module.alert.model.TaskIdResolver
                .parseFromJsonText(detailJson);
        if (fromJson.isPresent()) return fromJson.get();
        java.util.Optional<String> fromEntity = com.bproject.safety.module.alert.model.TaskIdResolver
                .parse(entityId);
        return fromEntity.orElse(null);
    }

    private static String extractTaskId(String message) {
        return com.bproject.safety.module.alert.model.TaskIdResolver.parse(message).orElse(null);
    }

    private boolean inCurrentScope(String detailJson) {
        var ctx = ScsCentralScope.current();
        if (ctx == null || ctx.global()) return true;
        try {
            JsonNode node = detailJson == null ? null : mapper.readTree(detailJson);
            String rowProject = node != null && node.hasNonNull("project_id") ? node.get("project_id").asText() : null;
            String rowRegion = node != null && node.hasNonNull("region_id") ? node.get("region_id").asText() : null;
            if (ctx.scopeMode() != ScopeSql.Mode.SCOPED || ctx.activeScope() == null || ctx.activeScope().isEmpty()) {
                return false;
            }
            if (rowProject == null || rowProject.isBlank()) {
                return false;
            }
            if (rowRegion != null && !rowRegion.isBlank()) {
                for (var t : ctx.activeScope()) {
                    if (t.projectId().equals(rowProject) && t.regionId().equals(rowRegion)) {
                        return true;
                    }
                }
                return false;
            }
            // 项目级记录（多区域操作未绑定单一 region_id）：仅允许该项目的多区域持有者或项目管理员查看，单区域账号不可越权跨区查看
            java.util.Set<String> regionsInProject = new java.util.HashSet<>();
            for (var t : ctx.activeScope()) {
                if (t.projectId().equals(rowProject)) {
                    regionsInProject.add(t.regionId());
                }
            }
            return !regionsInProject.isEmpty()
                    && (regionsInProject.size() > 1 || "L2_PROJECT_ADMIN".equals(ctx.adminLevel()));
        } catch (Exception ex) {
            return false;
        }
    }

    private String canonicalizeJson(String json) {
        if (json == null || json.isBlank()) return "{}";
        try {
            return mapper.writeValueAsString(canonicalizeNode(mapper.readTree(json)));
        } catch (Exception ex) {
            return json;
        }
    }

    /** 递归排序 ObjectNode 字段名（Jackson 的 ORDER_MAP_ENTRIES_BY_KEYS 对 JsonNode 不生效，必须显式排序）。 */
    private JsonNode canonicalizeNode(JsonNode node) {
        if (node == null) return mapper.createObjectNode();
        if (node.isObject()) {
            ObjectNode sorted = mapper.createObjectNode();
            java.util.List<String> keys = new ArrayList<>();
            node.fieldNames().forEachRemaining(keys::add);
            java.util.Collections.sort(keys);
            for (String k : keys) {
                sorted.set(k, canonicalizeNode(node.get(k)));
            }
            return sorted;
        }
        if (node.isArray()) {
            var arr = mapper.createArrayNode();
            for (JsonNode item : node) arr.add(canonicalizeNode(item));
            return arr;
        }
        return node;
    }

    private java.util.Optional<String> extractDetailTime(String detailJson) {
        try {
            if (detailJson != null) {
                JsonNode n = mapper.readTree(detailJson);
                if (n.hasNonNull("audit_time")) return java.util.Optional.of(n.get("audit_time").asText());
            }
        } catch (Exception ignored) {
        }
        return java.util.Optional.empty();
    }

    private static String normalizeActorType(String s) {
        if (s == null) return "SYSTEM";
        String u = s.trim().toUpperCase();
        return switch (u) {
            case "USER", "SERVICE", "DEVICE", "SYSTEM" -> u;
            default -> "USER";
        };
    }

    static String formatHashTime(Instant instant) {
        return HASH_TS.format(instant);
    }

    static String computeHash(String prevHash, String actorType, String actorId, String actionCode,
                              String entityType, String entityId, String occurredIso, String canonicalDetailJson) {
        try {
            String canonical = String.join("\n",
                    str(prevHash), str(actorType), str(actorId), str(actionCode),
                    str(entityType), str(entityId), str(occurredIso), str(canonicalDetailJson));
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String str(String s) { return s == null ? "" : s; }
    private static String clip(String s, int n) { return s == null ? null : (s.length() <= n ? s : s.substring(0, n)); }
    private static String likeParam(String s) { return (s == null || s.isBlank()) ? null : "%" + s.trim() + "%"; }
    private static OffsetDateTime parseIso(String s) {
        if (s == null || s.isBlank()) return null;
        try { return OffsetDateTime.parse(s.trim()); }
        catch (Exception ex) { throw ApiException.badRequest("时间格式需为 ISO-8601（如 2026-12-25T00:00:00+08:00）: " + s); }
    }
    private static boolean containsIgnoreCase(String haystack, String needle) {
        return haystack != null && haystack.toLowerCase().contains(needle.trim().toLowerCase());
    }

    /**
     * 解析业务审计写入的项目归属：严格取当前登录态/机器来源上下文；
     * 多范围、GLOBAL 或 L1 跨项目操作不强盖具体项目标签（返回 null），绝不硬编码特定项目。
     */
    private static String resolveWriteProject() {
        var ctx = ScsCentralScope.current();
        if (ctx == null || ctx.global() || ctx.activeScope() == null || ctx.activeScope().isEmpty()) {
            return null;
        }
        if (ctx.activeScope().size() == 1) {
            String pid = ctx.activeScope().get(0).projectId();
            return (pid == null || pid.isBlank()) ? null : pid;
        }
        // 多范围账号仅在全部元组同属同一项目时保留 project_id；跨项目则不盖单一项目标签
        java.util.Set<String> projects = new java.util.HashSet<>();
        for (var t : ctx.activeScope()) {
            if (t.projectId() != null && !t.projectId().isBlank()) projects.add(t.projectId());
        }
        return projects.size() == 1 ? projects.iterator().next() : null;
    }

    /**
     * 解析业务审计写入的区域归属：仅在单一确定区域作用域下记录 region_id，
     * 多区域或全局操作返回 null，绝不硬编码兜底区域。
     */
    private static String resolveWriteRegion() {
        var ctx = ScsCentralScope.current();
        if (ctx == null || ctx.global() || ctx.activeScope() == null || ctx.activeScope().size() != 1) {
            return null;
        }
        String rid = ctx.activeScope().get(0).regionId();
        return (rid == null || rid.isBlank()) ? null : rid;
    }

    private static Instant recordInstant(AuditRecord r) {
        Instant parsed = r == null ? null : parseInstantOrNull(r.time());
        return parsed == null ? Instant.EPOCH : parsed;
    }

    private static Instant parseInstantOrNull(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try { return OffsetDateTime.parse(iso.trim()).toInstant(); }
        catch (Exception ignored) { return null; }
    }

    /** 将租户作用域下推到 audit_event SQL WHERE，避免全局 LIMIT 挤丢目标租户审计记录。 */
    private static void appendScopeSqlPushdown(StringBuilder sql, MapSqlParameterSource params,
                                               com.bproject.iam.context.UserContext ctx) {
        if (ctx == null || ctx.global()) return;
        if (ctx.scopeMode() != ScopeSql.Mode.SCOPED || ctx.activeScope() == null || ctx.activeScope().isEmpty()) {
            sql.append(" AND 1 = 0");
            return;
        }
        List<String> branches = new ArrayList<>();
        Map<String, Integer> regionsPerProject = new LinkedHashMap<>();
        int idx = 0;
        for (var t : ctx.activeScope()) {
            String pParam = "sp_" + idx;
            String rParam = "sr_" + idx;
            params.addValue(pParam, t.projectId(), Types.VARCHAR);
            params.addValue(rParam, t.regionId(), Types.VARCHAR);
            branches.add("(detail ->> 'project_id' = :" + pParam + " AND detail ->> 'region_id' = :" + rParam + ")");
            regionsPerProject.merge(t.projectId(), 1, Integer::sum);
            idx++;
        }
        int projIdx = 0;
        for (var entry : regionsPerProject.entrySet()) {
            if (entry.getValue() > 1 || "L2_PROJECT_ADMIN".equals(ctx.adminLevel())) {
                String pParam = "sp_proj_" + projIdx++;
                params.addValue(pParam, entry.getKey(), Types.VARCHAR);
                branches.add("(detail ->> 'project_id' = :" + pParam + " AND COALESCE(detail ->> 'region_id', '') = '')");
            }
        }
        sql.append(" AND (").append(String.join(" OR ", branches)).append(")");
    }

    /** 解析导出自审计的真实角色（来自当前认证主体而非写死 "OPERATOR"）。 */
    private static String resolveActorRole() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpServletRequest req = attrs.getRequest();
            Object actorObj = req.getAttribute("SCS_ACTOR");
            if (actorObj instanceof com.bproject.safety.config.ScsLocalPolicy.Actor actor) {
                if (actor.readOnly()) return "READONLY";
                if (actor.admin() || actor.roles().contains("ADMIN")) return "ADMIN";
                return actor.roles().stream().findFirst().orElse("USER");
            }
            Object rolesObj = req.getAttribute(com.bproject.safety.config.SecurityInterceptor.ATTR_USER_ROLES);
            if (rolesObj instanceof Set<?> roles && !roles.isEmpty()) {
                Object first = roles.iterator().next();
                if (first != null && !String.valueOf(first).isBlank()) return clip(String.valueOf(first), 40);
            }
        }
        var ctx = ScsCentralScope.current();
        if (ctx != null) {
            if (ctx.readOnly()) return "READONLY";
            if (ctx.adminLevel() != null && !ctx.adminLevel().isBlank()) return clip(ctx.adminLevel(), 40);
        }
        return "USER";
    }

    private static String nowIso() {
        return OffsetDateTime.now(ZONE).toString();
    }

    private static void appendCsvRow(StringBuilder csv, Object... cells) {
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) csv.append(',');
            String text = cells[i] == null ? "" : cells[i].toString();
            if (text.stripLeading().matches("(?s)^[=+@-].*") || text.startsWith("\t") || text.startsWith("\r")) {
                text = "'" + text;
            }
            csv.append('"').append(text.replace("\"", "\"\"")).append('"');
        }
        csv.append("\r\n");
    }
}
