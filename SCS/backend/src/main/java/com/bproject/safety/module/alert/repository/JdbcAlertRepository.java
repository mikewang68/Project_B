package com.bproject.safety.module.alert.repository;

import com.bproject.safety.infrastructure.database.LegacySequenceSynchronizer;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertPageResult;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.AlertTimelineEventTypes;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.DeviceCodeNormalizer;
import com.bproject.safety.module.alert.model.LinkageStep;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.model.TimelineEvent;
import com.bproject.safety.module.alert.model.TreatmentRecord;
import com.bproject.safety.module.alert.model.AlertPhoto;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.postgresql.util.PGobject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 基于 openGauss (PostgreSQL 兼容模式) 的告警主聚合持久化仓储实现。
 * 覆盖告警主表 {@code safety.safety_alert} 及 5 个级联子表：
 * <ul>
 *   <li>{@code safety.safety_alert_timeline}（审计流、严格 append-only、sequence_no 保序）</li>
 *   <li>{@code safety.safety_alert_evidence}（单表 + JSONB Payload 多态结构化证据）</li>
 *   <li>{@code safety.safety_alert_treatment}（现场处置执行记录）</li>
 *   <li>{@code safety.safety_alert_linkage}（现场联动会话）</li>
 *   <li>{@code safety.safety_alert_linkage_step}（联动步骤明细）</li>
 * </ul>
 *
 * <p>严格遵守 DDL 权威约束（0 DDL 变更），支持 copy-on-read / copy-on-write 语义。</p>
 */
@Repository
@Profile("server")
public class JdbcAlertRepository implements AlertRepository {

    private static final Logger log = LoggerFactory.getLogger(JdbcAlertRepository.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final String BASE_SELECT_ROOT = """
            SELECT id, alert_no, title, source, event_type, risk_level_code, status_code,
                   previous_risk_level_code, upgraded_from_code, mobile_stage_code, priority,
                   area_code, area_name_snapshot, target_object_type, target_object_id, target_object_name_snapshot,
                   assignee_user_code, assignee_name_snapshot, confirm_user_code, confirm_user_name_snapshot,
                   review_user_code, review_user_name_snapshot, review_note,
                   decision_source_type, decision_source_code, decision_source_version,
                   rule_code, rule_version, linked_ai_event_id, origin,
                   edge_node_code, offline_event_id, rule_version_used, offline_occurred,
                   sync_delay_sec, synced_at, dedup_key, duration_sec, sla_limit_min,
                   sla_deadline, occurred_at, detected_at, server_received_at, confirmed_at,
                   accepted_at, arrived_at, closed_at, linkage_available, linkage_finished,
                   linkage_failed, takeover, lock_version, created_at, updated_at
            FROM safety.safety_alert
            """;

    public static final int IN_CLAUSE_BATCH_SIZE = 1000;

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final NamedParameterJdbcTemplate rawJdbcTemplate;
    private final ObjectMapper objectMapper;
    private final DemoMasterData masterData;
    private final Clock clock;
    private volatile Boolean pgAdvisoryLockSupported;

    public JdbcAlertRepository(NamedParameterJdbcTemplate jdbcTemplate,
                               ObjectMapper objectMapper,
                               DemoMasterData masterData,
                               Clock clock) {
        this.rawJdbcTemplate = jdbcTemplate;
        this.jdbcTemplate = new com.bproject.safety.config.ScsScopedJdbcTemplate(jdbcTemplate);
        this.objectMapper = objectMapper;
        this.masterData = masterData;
        this.clock = clock;
    }

    /**
     * 将业务 ID（如 ALM-20260904-001）转为确定性 UUID；若已是有效 UUID 字符串则直接解析。
     */
    public static UUID resolveUuid(String alertId) {
        if (alertId == null || alertId.isBlank()) {
            return UUID.randomUUID();
        }
        try {
            return UUID.fromString(alertId.trim());
        } catch (IllegalArgumentException e) {
            return UUID.nameUUIDFromBytes(alertId.trim().getBytes(StandardCharsets.UTF_8));
        }
    }

    @Override
    public List<DemoAlert> findAll() {
        String sql = BASE_SELECT_ROOT + " ORDER BY occurred_at DESC, id DESC";
        Map<UUID, DemoAlert> alertMap = new LinkedHashMap<>();
        jdbcTemplate.query(sql, Collections.emptyMap(), rs -> {
            UUID id = (UUID) rs.getObject("id");
            DemoAlert alert = mapAlertRoot(rs);
            alertMap.put(id, alert);
        });

        loadAggregateChildren(alertMap);
        return alertMap.values().stream().map(DemoAlert::copy).toList();
    }

    @Override
    public List<DemoAlert> filter(AlertQuery query) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        StringBuilder sql = new StringBuilder(BASE_SELECT_ROOT).append(" WHERE status_code <> 'CANCELLED' ");
        buildQueryConditions(query, sql, params);
        sql.append(" ORDER BY occurred_at DESC, id DESC");

        Map<UUID, DemoAlert> alertMap = new LinkedHashMap<>();
        jdbcTemplate.query(sql.toString(), params, rs -> {
            UUID id = (UUID) rs.getObject("id");
            DemoAlert alert = mapAlertRoot(rs);
            alertMap.put(id, alert);
        });

        loadAggregateChildren(alertMap);
        return alertMap.values().stream().map(DemoAlert::copy).toList();
    }

    @Override
    public AlertPageResult page(AlertQuery query) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        StringBuilder countSql = new StringBuilder("SELECT COUNT(*) FROM safety.safety_alert WHERE status_code <> 'CANCELLED' ");
        buildQueryConditions(query, countSql, params);

        Long totalObj = jdbcTemplate.queryForObject(countSql.toString(), params, Long.class);
        int total = totalObj != null ? totalObj.intValue() : 0;

        if (total == 0) {
            return new AlertPageResult(query.page(), query.pageSize(), 0, Collections.emptyList());
        }

        StringBuilder pageSql = new StringBuilder(BASE_SELECT_ROOT).append(" WHERE status_code <> 'CANCELLED' ");
        buildQueryConditions(query, pageSql, params);
        pageSql.append(" ORDER BY occurred_at DESC, id DESC LIMIT :limit OFFSET :offset");

        int offset = (query.page() - 1) * query.pageSize();
        params.addValue("limit", query.pageSize());
        params.addValue("offset", offset);

        Map<UUID, DemoAlert> alertMap = new LinkedHashMap<>();
        jdbcTemplate.query(pageSql.toString(), params, rs -> {
            UUID id = (UUID) rs.getObject("id");
            DemoAlert alert = mapAlertRoot(rs);
            alertMap.put(id, alert);
        });

        loadAggregateChildren(alertMap);
        List<DemoAlert> list = alertMap.values().stream().map(DemoAlert::copy).toList();
        return new AlertPageResult(query.page(), query.pageSize(), total, list);
    }

    @Override
    public Optional<DemoAlert> findById(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        UUID uuidCandidate = resolveUuid(id);
        String sql = BASE_SELECT_ROOT + " WHERE alert_no = :alertNo OR id = :uuid LIMIT 1";
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("alertNo", id.trim())
                .addValue("uuid", uuidCandidate);

        Map<UUID, DemoAlert> alertMap = new HashMap<>();
        jdbcTemplate.query(sql, params, rs -> {
            UUID rootId = (UUID) rs.getObject("id");
            alertMap.put(rootId, mapAlertRoot(rs));
        });

        if (alertMap.isEmpty()) {
            return Optional.empty();
        }

        loadAggregateChildren(alertMap);
        return alertMap.values().stream().findFirst().map(DemoAlert::copy);
    }

    /**
     * 先锁行再读：READ COMMITTED 下后续 SELECT 会看到前一事务已提交的状态。
     * 锁走未套范围过滤的物理表（范围子查询不能 FOR UPDATE）；是否可见仍由随后的 findById 判定。
     */
    @Override
    public Optional<DemoAlert> findByIdForUpdate(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            rawJdbcTemplate.query(
                    "SELECT id FROM " + com.bproject.safety.config.ScsDatabaseSchemas.legacyTable("safety_alert")
                            + " WHERE alert_no = :alertNo OR id = :uuid FOR UPDATE",
                    new MapSqlParameterSource()
                            .addValue("alertNo", id.trim())
                            .addValue("uuid", resolveUuid(id)),
                    rs -> { });
        }
        return findById(id);
    }

    @Override
    public boolean supportsRowLock() {
        return true;
    }

    @Override
    public int stampScope(String alertNo, com.bproject.iam.context.ScopeTriple scope) {
        if (alertNo == null || alertNo.isBlank() || scope == null) return 0;
        return rawJdbcTemplate.update(
                "UPDATE " + com.bproject.safety.config.ScsDatabaseSchemas.legacyTable("safety_alert")
                        + " SET project_id = :p, region_id = :r, subsystem_code = :s "
                        + "WHERE alert_no = :alertNo AND project_id IS NULL AND region_id IS NULL "
                        + "AND subsystem_code IS NULL",
                Map.of("p", scope.projectId(), "r", scope.regionId(),
                        "s", scope.subsystemCode(), "alertNo", alertNo));
    }

    @Override
    public Optional<String> findOpenLegacyCollisionAlertNo(String dedupKey) {
        if (dedupKey == null || dedupKey.isBlank()) return Optional.empty();
        var rows = rawJdbcTemplate.query(
                "SELECT alert_no FROM " + com.bproject.safety.config.ScsDatabaseSchemas.legacyTable("safety_alert") + " "
                        + "WHERE dedup_key = :dedupKey AND dedup_key LIKE 'COLLISION:%' "
                        + "AND status_code <> 'CLOSED' AND status_code <> 'CANCELLED' "
                        + "AND (project_id IS NULL OR project_id = 'LEGACY') "
                        + "AND (region_id IS NULL OR region_id = 'UNASSIGNED') "
                        + "AND subsystem_code IS NULL "
                        + "ORDER BY occurred_at DESC, id DESC LIMIT 1",
                Map.of("dedupKey", dedupKey.trim()),
                (rs, rowNum) -> rs.getString(1));
        return rows.stream().findFirst();
    }

    @Override
    public int claimLegacyCollisionAlert(String alertNo, com.bproject.iam.context.ScopeTriple scope) {
        if (alertNo == null || alertNo.isBlank() || scope == null) return 0;
        return rawJdbcTemplate.update(
                "UPDATE " + com.bproject.safety.config.ScsDatabaseSchemas.legacyTable("safety_alert")
                        + " SET project_id = :p, region_id = :r, subsystem_code = :s "
                        + "WHERE alert_no = :alertNo AND dedup_key LIKE 'COLLISION:%' "
                        + "AND status_code <> 'CLOSED' AND status_code <> 'CANCELLED' "
                        + "AND (project_id IS NULL OR project_id = 'LEGACY') "
                        + "AND (region_id IS NULL OR region_id = 'UNASSIGNED') "
                        + "AND subsystem_code IS NULL",
                Map.of("p", scope.projectId(), "r", scope.regionId(),
                        "s", scope.subsystemCode(), "alertNo", alertNo));
    }

    @Override
    public Optional<DemoAlert> findOpenByDedupKey(String dedupKey) {
        return findByDedupKey(dedupKey, true);
    }

    @Override
    public int countOpenByDedupKeys(java.util.Collection<String> dedupKeys) {
        if (dedupKeys == null || dedupKeys.isEmpty()) {
            return 0;
        }
        java.util.List<String> keys = dedupKeys.stream()
                .filter(k -> k != null && !k.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (keys.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (int start = 0; start < keys.size(); start += IN_CLAUSE_BATCH_SIZE) {
            java.util.List<String> chunk = keys.subList(start, Math.min(start + IN_CLAUSE_BATCH_SIZE, keys.size()));
            Long count = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM safety.safety_alert"
                            + " WHERE dedup_key IN (:keys)"
                            + " AND status_code <> 'CLOSED' AND status_code <> 'CANCELLED'",
                    Map.of("keys", chunk),
                    Long.class);
            if (count != null) {
                total += count.intValue();
            }
        }
        return total;
    }

    @Override
    public Optional<DemoAlert> findByDedupKey(String dedupKey) {
        return findByDedupKey(dedupKey, false);
    }

    private Optional<DemoAlert> findByDedupKey(String dedupKey, boolean openOnly) {
        if (dedupKey == null || dedupKey.isBlank()) {
            return Optional.empty();
        }
        String sql = BASE_SELECT_ROOT + " WHERE dedup_key = :dedupKey "
                + (openOnly ? "AND status_code <> 'CLOSED' AND status_code <> 'CANCELLED' " : "")
                + "ORDER BY occurred_at DESC, id DESC LIMIT 1";
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("dedupKey", dedupKey.trim());

        Map<UUID, DemoAlert> alertMap = new HashMap<>();
        jdbcTemplate.query(sql, params, rs -> {
            UUID rootId = (UUID) rs.getObject("id");
            alertMap.put(rootId, mapAlertRoot(rs));
        });

        if (alertMap.isEmpty()) {
            return Optional.empty();
        }

        loadAggregateChildren(alertMap);
        return alertMap.values().stream().findFirst().map(DemoAlert::copy);
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public DemoAlert save(DemoAlert alert) {
        Objects.requireNonNull(alert, "alert must not be null");
        DemoAlert toPersist = alert.copy();

        if (toPersist.id == null || toPersist.id.isBlank()) {
            toPersist.id = "ALM-" + LocalDate.now(clock).format(DateTimeFormatter.ofPattern("yyyyMMdd"))
                    + "-" + String.format("%03d", (int) (Math.random() * 900 + 100));
        }

        UUID rootUuid = resolveUuid(toPersist.id);
        String alertNo = toPersist.id;

        // 1. 保存 / 更新聚合根 safety_alert
        var centralStamp=com.bproject.safety.config.ScsCentralScope.beforeWrite(jdbcTemplate,com.bproject.safety.config.ScsCentralScope.Root.ALERT,alertNo);
        UUID persistedId = saveRootAlert(rootUuid, alertNo, toPersist);

        // 2. 追加审计时间线 safety_alert_timeline（严格 append-only）
        // 子表统一使用真实持久化 PK：外部工具（雷文侧演示数据等）可能以随机 uuid 直接插入，
        // 此时 alert_no 的确定性 uuid 与行 PK 不一致，继续用 rootUuid 会触发 timeline 外键违反
        appendTimelineEvents(persistedId, toPersist);

        // 3. 保存结构化证据 safety_alert_evidence
        saveEvidence(persistedId, toPersist);

        // 4. 保存现场处置记录 safety_alert_treatment
        saveTreatment(persistedId, toPersist);

        // 5. 保存现场联动 safety_alert_linkage 及步骤 safety_alert_linkage_step
        saveLinkage(persistedId, toPersist);

        com.bproject.safety.config.ScsCentralScope.afterWrite(jdbcTemplate,centralStamp);
        return toPersist.copy();
    }

    @Override
    public long count() {
        Long val = jdbcTemplate.queryForObject("SELECT count(*) FROM safety.safety_alert", Collections.emptyMap(), Long.class);
        return val != null ? val : 0L;
    }

    /** Step 8 / P0-4：态势计数口径下推为存储侧 GROUP BY，替代大屏/统计每次刷新的全量聚合加载。 */
    @Override
    public Map<String, Long> countByStatus() {
        return countGrouping("SELECT status_code, count(*) FROM safety.safety_alert"
                + " WHERE status_code <> 'CANCELLED' GROUP BY status_code");
    }

    @Override
    public Map<String, Long> countOpenByRisk() {
        return countGrouping(
                "SELECT risk_level_code, count(*) FROM safety.safety_alert"
                        + " WHERE status_code <> 'CLOSED' AND status_code <> 'CANCELLED'"
                        + " GROUP BY risk_level_code");
    }

    @Override
    public Map<String, Long> countByEventType() {
        // eventType 为空回退标题，与 riskDistribution 内存口径一致
        return countGrouping(
                "SELECT COALESCE(event_type, title) AS bucket, count(*) FROM safety.safety_alert"
                        + " WHERE status_code <> 'CANCELLED'"
                        + " GROUP BY COALESCE(event_type, title)");
    }

    // ---------- 复查②：态势趋势桶聚合（替代固定 Demo 曲线） ----------

    @Override
    public java.util.List<com.bproject.safety.module.alert.repository.AlertTrendBucket> trendByHour(int hours) {
        String sql = """
                SELECT to_char(occurred_at AT TIME ZONE 'Asia/Shanghai', 'HH24') || ':00' AS label,
                       count(*) AS total,
                       COALESCE(SUM(CASE WHEN risk_level_code IN ('SEVERE', 'URGENT') THEN 1 ELSE 0 END), 0) AS high
                FROM safety.safety_alert
                WHERE occurred_at >= :since AND status_code <> 'CANCELLED'
                GROUP BY 1
                ORDER BY 1
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("since", Timestamp.from(java.time.OffsetDateTime.now(clock).minusHours(hours).toInstant()));
        return jdbcTemplate.query(sql, params, (rs, rowNum) ->
                new com.bproject.safety.module.alert.repository.AlertTrendBucket(
                        rs.getString("label"), rs.getLong("total"), rs.getLong("high")));
    }

    @Override
    public java.util.List<com.bproject.safety.module.alert.repository.AlertTrendBucket> trendByDay(int days) {
        String sql = """
                SELECT to_char(occurred_at AT TIME ZONE 'Asia/Shanghai', 'MM/DD') AS label,
                       count(*) AS total,
                       COALESCE(SUM(CASE WHEN risk_level_code IN ('SEVERE', 'URGENT') THEN 1 ELSE 0 END), 0) AS high
                FROM safety.safety_alert
                WHERE occurred_at >= :since AND status_code <> 'CANCELLED'
                GROUP BY 1
                ORDER BY min(occurred_at)
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("since", Timestamp.from(java.time.OffsetDateTime.now(clock).minusDays(days).toInstant()));
        return jdbcTemplate.query(sql, params, (rs, rowNum) ->
                new com.bproject.safety.module.alert.repository.AlertTrendBucket(
                        rs.getString("label"), rs.getLong("total"), rs.getLong("high")));
    }

    private Map<String, Long> countGrouping(String sql) {
        Map<String, Long> out = new LinkedHashMap<>();
        jdbcTemplate.query(sql, Collections.emptyMap(), rs -> {
            out.put(rs.getString(1), rs.getLong(2));
        });
        return out;
    }

    // ---------- 作用域聚合摘要（压测打磨：替代全窗口整表加载 + Java 聚合） ----------

    @Override
    public AlertScopeSummary summarize(AlertQuery query) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        StringBuilder where = new StringBuilder(" WHERE status_code <> 'CANCELLED' ");
        buildQueryConditions(query, where, params);

        // Q1 标量：总量 + 未关闭严重/紧急（供顶部 metrics 组合）
        Map<String, Object> scalar = jdbcTemplate.queryForMap(
                "SELECT count(*) AS total,"
                        + " COALESCE(SUM(CASE WHEN risk_level_code = 'SEVERE' AND status_code <> 'CLOSED' THEN 1 ELSE 0 END), 0) AS severe_open,"
                        + " COALESCE(SUM(CASE WHEN risk_level_code = 'URGENT' AND status_code <> 'CLOSED' THEN 1 ELSE 0 END), 0) AS urgent_open"
                        + " FROM safety.safety_alert" + where, params);
        long total = ((Number) scalar.get("total")).longValue();
        long severeOpen = ((Number) scalar.get("severe_open")).longValue();
        long urgentOpen = ((Number) scalar.get("urgent_open")).longValue();

        // Q2~Q6 分组：状态 / 风险 / 区域（全量+高风险）/ 目标 / 事件类型（全量+高风险）
        Map<String, Long> byStatus = groupScope(where, params, "status_code");
        Map<String, Long> byRisk = groupScope(where, params, "risk_level_code");
        Map<String, Long> byArea = groupScopeCoalesce(where, params, "area_name_snapshot", null);
        Map<String, Long> byAreaHigh = groupScopeCoalesce(where, params, "area_name_snapshot",
                "risk_level_code IN ('SEVERE','URGENT')");
        Map<String, Long> byTarget = groupScopeCoalesce(where, params, "target_object_name_snapshot", null);
        Map<String, Long> byEventType = groupScopeCoalesce(where, params, null, null);
        Map<String, Long> byEventTypeHigh = groupScopeCoalesce(where, params, null,
                "risk_level_code IN ('SEVERE','URGENT')");

        // Q7 平均响应/关闭时长：CTE 限定作用域后与时间线首次节点做 join（秒）
        // 复查-4.1：与内存 secondsToFirst 口径严格一致——先按 >=occurred_at 过滤时间线节点，
        // 再逐告警取首个事件（旧写法先全局 min 再过滤，会把含早期节点的告警整体剔除）
        String avgSql = """
                WITH scope AS (SELECT id, occurred_at FROM safety.safety_alert%W),
                hits AS (
                  SELECT s.id AS alert_id, s.occurred_at, min(tl.occurred_at) AS first_at
                  FROM scope s
                  JOIN safety.safety_alert_timeline tl
                    ON tl.alert_id = s.id AND tl.event_type = :aggEventType
                   AND tl.occurred_at >= s.occurred_at
                  GROUP BY s.id, s.occurred_at)
                SELECT avg(extract(epoch FROM (first_at - occurred_at))) AS avg_seconds FROM hits
                """.replace("%W", where.toString());
        MapSqlParameterSource confirmParams = new MapSqlParameterSource(params.getValues())
                .addValue("aggEventType", com.bproject.safety.module.alert.model.AlertTimelineEventTypes.CONFIRMED);
        Long avgConfirm = queryAvgSeconds(avgSql, confirmParams);
        MapSqlParameterSource closeParams = new MapSqlParameterSource(params.getValues())
                .addValue("aggEventType", com.bproject.safety.module.alert.model.AlertTimelineEventTypes.CLOSED);
        Long avgClose = queryAvgSeconds(avgSql, closeParams);

        return new AlertScopeSummary(total, severeOpen, urgentOpen,
                byStatus, byRisk, byArea, byAreaHigh, byTarget, byEventType, byEventTypeHigh,
                avgConfirm, avgClose);
    }

    private Long queryAvgSeconds(String sql, MapSqlParameterSource params) {
        java.math.BigDecimal val = jdbcTemplate.queryForObject(sql, params, java.math.BigDecimal.class);
        if (val == null) {
            return null;
        }
        double d = val.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return null;
        }
        return Math.round(d);
    }

    private Map<String, Long> groupScope(StringBuilder where, MapSqlParameterSource params, String column) {
        Map<String, Long> out = new LinkedHashMap<>();
        jdbcTemplate.query("SELECT " + column + ", count(*) FROM safety.safety_alert" + where
                + " GROUP BY " + column, params, rs -> {
            out.put(rs.getString(1), rs.getLong(2));
        });
        return out;
    }

    /** COALESCE 分组（eventType 为空回退 title；键空值兜底为空串，与内存 nz() 口径一致）。 */
    private Map<String, Long> groupScopeCoalesce(StringBuilder where, MapSqlParameterSource params,
                                                 String column, String extraWhere) {
        String expr;
        if (column != null) {
            expr = "COALESCE(" + column + ", '')";
        } else {
            expr = "COALESCE(event_type, title, '')";
        }
        Map<String, Long> out = new LinkedHashMap<>();
        String extra = extraWhere == null ? "" : " AND " + extraWhere;
        jdbcTemplate.query("SELECT " + expr + " AS bucket, count(*) FROM safety.safety_alert" + where
                + extra + " GROUP BY " + expr, params, rs -> {
            out.put(rs.getString(1), rs.getLong(2));
        });
        return out;
    }

    @Override
    public List<DemoAlert> filterRecent(AlertQuery query, int limit) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        StringBuilder sql = new StringBuilder(BASE_SELECT_ROOT).append(" WHERE status_code <> 'CANCELLED' ");
        buildQueryConditions(query, sql, params);
        sql.append(" ORDER BY occurred_at DESC, id DESC LIMIT :recentLimit");
        params.addValue("recentLimit", Math.max(1, limit));
        Map<UUID, DemoAlert> alertMap = new LinkedHashMap<>();
        jdbcTemplate.query(sql.toString(), params, rs -> {
            UUID id = (UUID) rs.getObject("id");
            alertMap.put(id, mapAlertRoot(rs));
        });
        loadAggregateChildren(alertMap);
        return alertMap.values().stream().map(DemoAlert::copy).toList();
    }

    @Override
    public List<DemoAlert> findRecentByObjectTerms(java.util.Collection<String> terms, int limit) {
        List<String> needles = AlertRepository.objectTerms(terms);
        if (needles.isEmpty()) {
            return List.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("limit", Math.max(1, limit));
        List<String> matches = new ArrayList<>();
        for (int i = 0; i < needles.size(); i++) {
            String name = "term" + i;
            params.addValue(name, "%" + escapeLike(needles.get(i)) + "%");
            for (String column : List.of("target_object_name_snapshot", "target_object_id", "dedup_key")) {
                matches.add(column + " ILIKE :" + name + " ESCAPE '!'");
            }
        }
        return queryAggregates(BASE_SELECT_ROOT + " WHERE status_code <> 'CANCELLED' AND ("
                + String.join(" OR ", matches) + ") ORDER BY occurred_at DESC, id DESC LIMIT :limit", params);
    }

    @Override
    public List<DemoAlert> findInspectionCandidates(String sourceEventId) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        StringBuilder sql = new StringBuilder(BASE_SELECT_ROOT).append("""
                 WHERE status_code <> 'CANCELLED'
                   AND (rule_code = 'MOBILE_HAZARD' OR source IN ('现场上报', '安全巡检')
                        OR dedup_key LIKE 'MOBILE!_HAZARD:%' ESCAPE '!')
                """);
        if (sourceEventId != null && !sourceEventId.isBlank()) {
            sql.append(" AND (dedup_key = :eventId OR dedup_key LIKE :eventIdSuffix ESCAPE '!') ");
            params.addValue("eventId", sourceEventId.trim());
            params.addValue("eventIdSuffix", "%:" + escapeLike(sourceEventId.trim()));
        }
        return queryAggregates(sql.append(" ORDER BY occurred_at DESC, id DESC").toString(), params);
    }

    /** 查主表并按批装配子表。 */
    private List<DemoAlert> queryAggregates(String sql, MapSqlParameterSource params) {
        Map<UUID, DemoAlert> alertMap = new LinkedHashMap<>();
        jdbcTemplate.query(sql, params, rs -> {
            UUID id = (UUID) rs.getObject("id");
            alertMap.put(id, mapAlertRoot(rs));
        });
        loadAggregateChildren(alertMap);
        return alertMap.values().stream().map(DemoAlert::copy).toList();
    }

    /** 用户输入按字面匹配：以 '!' 转义 LIKE 通配符（与 ESCAPE '!' 配套）。 */
    private static String escapeLike(String raw) {
        return raw.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    @Override
    public List<DemoAlert> findRecent(int limit) {
        int capped = Math.max(1, limit);
        String sql = BASE_SELECT_ROOT + " WHERE status_code <> 'CANCELLED' ORDER BY occurred_at DESC, id DESC LIMIT :limit";
        Map<UUID, DemoAlert> alertMap = new LinkedHashMap<>();
        jdbcTemplate.query(sql, Map.of("limit", capped), rs -> {
            UUID id = (UUID) rs.getObject("id");
            alertMap.put(id, mapAlertRoot(rs));
        });
        loadAggregateChildren(alertMap);
        return alertMap.values().stream().map(DemoAlert::copy).toList();
    }

    @Override
    public List<DemoAlert> findOpenAlerts(int limit) {
        int capped = Math.max(1, limit);
        String sql = BASE_SELECT_ROOT
                + " WHERE status_code <> 'CLOSED' AND status_code <> 'CANCELLED'"
                + " ORDER BY occurred_at DESC, id DESC LIMIT :limit";
        Map<UUID, DemoAlert> alertMap = new LinkedHashMap<>();
        jdbcTemplate.query(sql, Map.of("limit", capped), rs -> {
            UUID id = (UUID) rs.getObject("id");
            alertMap.put(id, mapAlertRoot(rs));
        });
        loadAggregateChildren(alertMap);
        return alertMap.values().stream().map(DemoAlert::copy).toList();
    }

    @Override
    public Optional<DemoAlert> findLatestOpenByRisk(String riskCode) {
        if (riskCode == null || riskCode.isBlank()) {
            return Optional.empty();
        }
        String normalized = RiskLevels.normalize(riskCode);
        if (normalized == null) {
            return Optional.empty();
        }
        String sql = BASE_SELECT_ROOT
                + " WHERE risk_level_code = :risk"
                + " AND status_code <> 'CLOSED' AND status_code <> 'CANCELLED'"
                + " ORDER BY occurred_at DESC, id DESC LIMIT 1";
        Map<UUID, DemoAlert> alertMap = new LinkedHashMap<>();
        jdbcTemplate.query(sql, Map.of("risk", normalized), rs -> {
            UUID id = (UUID) rs.getObject("id");
            alertMap.put(id, mapAlertRoot(rs));
        });
        if (alertMap.isEmpty()) {
            return Optional.empty();
        }
        loadAggregateChildren(alertMap);
        return alertMap.values().stream().findFirst().map(DemoAlert::copy);
    }

    @Override
    public long countOccurredSince(OffsetDateTime since) {
        if (since == null) {
            Long val = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM safety.safety_alert WHERE status_code <> 'CANCELLED'",
                    Collections.emptyMap(), Long.class);
            return val != null ? val : 0L;
        }
        Long val = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM safety.safety_alert WHERE status_code <> 'CANCELLED' AND occurred_at >= :since",
                Map.of("since", Timestamp.from(since.toInstant())),
                Long.class);
        return val != null ? val : 0L;
    }

    @Override
    public void acquireDedupLock(String dedupKey) {
        if (dedupKey == null || dedupKey.isBlank()) {
            return;
        }
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            return;
        }
        if (!supportsPgAdvisoryLock()) {
            return;
        }
        var ctx = com.bproject.safety.config.ScsCentralScope.current();
        String scopeTag = (ctx != null && ctx.projectId() != null && ctx.regionId() != null)
                ? (ctx.projectId() + ":" + ctx.regionId()) : "GLOBAL";
        long lockId = advisoryLockId("SCS_ALERT_DEDUP:" + scopeTag + ":" + dedupKey.trim());
        rawJdbcTemplate.query("SELECT pg_catalog.pg_advisory_xact_lock(:lockId)",
                Map.of("lockId", lockId), rs -> { });
    }

    /**
     * 是否为 PostgreSQL / openGauss。借当前事务已绑定的连接探测，不再另占一个连接；
     * 只缓存成功的结果——一次探测失败不能让去重锁一直关到重启。
     */
    private boolean supportsPgAdvisoryLock() {
        Boolean cached = this.pgAdvisoryLockSupported;
        if (cached != null) {
            return cached;
        }
        String product;
        try {
            product = rawJdbcTemplate.getJdbcOperations().execute(
                    (org.springframework.jdbc.core.ConnectionCallback<String>) conn ->
                            conn.getMetaData().getDatabaseProductName());
        } catch (RuntimeException ex) {
            log.warn("数据库类型探测失败，本次未加去重锁，下次重试: {}", ex.getMessage());
            return false;
        }
        if (product == null) {
            return false;
        }
        String lower = product.toLowerCase(java.util.Locale.ROOT);
        boolean supported = lower.contains("postgres") || lower.contains("opengauss");
        this.pgAdvisoryLockSupported = supported;
        return supported;
    }

    static long advisoryLockId(String key) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8));
            return java.nio.ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    // ---------- 内部持久化辅助 ----------

    /** 保存聚合根并返回实际持久化主键：新行=rootUuid；更新已有行=该行真实 PK（外部工具可能以随机 uuid 插入）。 */
    private UUID saveRootAlert(UUID rootUuid, String alertNo, DemoAlert a) {
        List<UUID> existingIds = jdbcTemplate.query(
                "SELECT id FROM safety.safety_alert WHERE alert_no = :alertNo OR id = :rootUuid LIMIT 1",
                Map.of("alertNo", alertNo, "rootUuid", rootUuid),
                (rs, rowNum) -> (UUID) rs.getObject(1)
        );

        String areaCode = resolveAreaCode(a.area);
        String assigneeCode = a.assigneeUserCode != null ? a.assigneeUserCode : resolveUserCode(a.assignee);
        String confirmCode = resolveUserCode(a.confirmUser);
        String reviewCode = resolveUserCode(a.reviewUser);

        Timestamp occurredAtTs = a.occurredAt != null ? Timestamp.from(a.occurredAt.toInstant())
                : Timestamp.from(OffsetDateTime.now(clock).toInstant());
        Timestamp slaDeadlineTs = a.slaDeadline != null ? Timestamp.from(a.slaDeadline.toInstant()) : null;
        Timestamp acceptedAtTs = a.acceptedAt != null ? Timestamp.from(a.acceptedAt.toInstant()) : null;
        Timestamp arrivedAtTs = a.arrivedAt != null ? Timestamp.from(a.arrivedAt.toInstant()) : null;
        // 复查-D2：优先沿用读回的闭环时间戳（跨天生命周期多次保存不漂移）；首次关闭才现取
        Timestamp closedAtTs = null;
        if (AlertStatuses.CLOSED.equals(a.statusCode)) {
            closedAtTs = a.closedAt != null
                    ? Timestamp.from(a.closedAt.toInstant())
                    : Timestamp.from(a.updatedAt != null ? a.updatedAt.toInstant() : OffsetDateTime.now(clock).toInstant());
        }
        Timestamp confirmedAtTs = resolveEventStepTimestamp(a.confirmedAt, a.confirmTime, a.occurredAt);

        String origin = a.origin != null ? a.origin : "CLOUD";
        String edgeNodeCode = a.edgeReplay != null ? a.edgeReplay.edgeNodeId : null;
        String offlineEventId = a.edgeReplay != null ? a.edgeReplay.offlineEventId : null;
        String ruleVersionUsed = a.edgeReplay != null ? a.edgeReplay.ruleVersionUsed : null;
        boolean offlineOccurred = a.edgeReplay != null && a.edgeReplay.offlineOccurred;
        Long syncDelaySec = a.edgeReplay != null ? a.edgeReplay.syncDelaySec : null;
        Timestamp syncedAtTs = a.edgeReplay != null && a.edgeReplay.syncedAt != null
                ? Timestamp.from(a.edgeReplay.syncedAt.toInstant()) : null;

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", rootUuid)
                .addValue("alertNo", alertNo)
                .addValue("title", a.title != null ? a.title : "安全告警")
                .addValue("source", a.source)
                .addValue("eventType", a.eventType)
                .addValue("riskLevelCode", a.riskCode != null ? a.riskCode : RiskLevels.NORMAL)
                .addValue("statusCode", a.statusCode != null ? a.statusCode : AlertStatuses.PENDING_CONFIRM)
                .addValue("previousRiskLevelCode", a.previousRiskLevelCode)
                .addValue("upgradedFromCode", a.upgradedFromCode)
                .addValue("mobileStageCode", a.mobileStage)
                .addValue("priority", a.priority)
                .addValue("areaCode", areaCode)
                .addValue("areaNameSnapshot", a.area)
                .addValue("targetObjectType", null)
                .addValue("targetObjectId", DeviceCodeNormalizer.normalize(a.target))
                .addValue("targetObjectNameSnapshot", a.target)
                .addValue("assigneeUserCode", assigneeCode)
                .addValue("assigneeNameSnapshot", a.assignee)
                .addValue("confirmUserCode", confirmCode)
                .addValue("confirmUserNameSnapshot", a.confirmUser)
                .addValue("reviewUserCode", reviewCode)
                .addValue("reviewUserNameSnapshot", a.reviewUser)
                .addValue("reviewNote", a.reviewNote)
                .addValue("decisionSourceType", a.decisionSourceType)
                .addValue("decisionSourceCode", a.decisionSourceCode)
                .addValue("decisionSourceVersion", a.decisionSourceVersion)
                .addValue("ruleCode", a.ruleId)
                .addValue("ruleVersion", a.ruleVersion)
                .addValue("origin", origin)
                .addValue("edgeNodeCode", edgeNodeCode)
                .addValue("offlineEventId", offlineEventId)
                .addValue("ruleVersionUsed", ruleVersionUsed)
                .addValue("offlineOccurred", offlineOccurred)
                .addValue("syncDelaySec", syncDelaySec)
                .addValue("syncedAt", syncedAtTs)
                .addValue("dedupKey", a.dedupKey)
                .addValue("durationSec", a.durationSec)
                .addValue("slaLimitMin", a.slaLimitMin)
                .addValue("slaDeadline", slaDeadlineTs)
                .addValue("occurredAt", occurredAtTs)
                .addValue("confirmedAt", confirmedAtTs)
                .addValue("acceptedAt", acceptedAtTs)
                .addValue("arrivedAt", arrivedAtTs)
                .addValue("closedAt", closedAtTs)
                .addValue("linkageAvailable", a.linkageAvailable)
                .addValue("linkageFinished", a.linkageFinished)
                .addValue("linkageFailed", a.linkageFailed)
                .addValue("takeover", a.takeover);

        if (existingIds.isEmpty()) {
            String insertSql = """
                    INSERT INTO safety.safety_alert (
                        id, alert_no, title, source, event_type, risk_level_code, status_code,
                        previous_risk_level_code, upgraded_from_code, mobile_stage_code, priority,
                        area_code, area_name_snapshot, target_object_type, target_object_id, target_object_name_snapshot,
                        assignee_user_code, assignee_name_snapshot, confirm_user_code, confirm_user_name_snapshot,
                        review_user_code, review_user_name_snapshot, review_note,
                        decision_source_type, decision_source_code, decision_source_version,
                        rule_code, rule_version, origin, edge_node_code, offline_event_id, rule_version_used,
                        offline_occurred, sync_delay_sec, synced_at, dedup_key, duration_sec,
                        sla_limit_min, sla_deadline, occurred_at, confirmed_at, accepted_at, arrived_at, closed_at,
                        linkage_available, linkage_finished, linkage_failed, takeover, lock_version, created_at, updated_at
                    ) VALUES (
                        :id, :alertNo, :title, :source, :eventType, :riskLevelCode, :statusCode,
                        :previousRiskLevelCode, :upgradedFromCode, :mobileStageCode, :priority,
                        :areaCode, :areaNameSnapshot, :targetObjectType, :targetObjectId, :targetObjectNameSnapshot,
                        :assigneeUserCode, :assigneeNameSnapshot, :confirmUserCode, :confirmUserNameSnapshot,
                        :reviewUserCode, :reviewUserNameSnapshot, :reviewNote,
                        :decisionSourceType, :decisionSourceCode, :decisionSourceVersion,
                        :ruleCode, :ruleVersion, :origin, :edgeNodeCode, :offlineEventId, :ruleVersionUsed,
                        :offlineOccurred, :syncDelaySec, :syncedAt, :dedupKey, :durationSec,
                        :slaLimitMin, :slaDeadline, :occurredAt, :confirmedAt, :acceptedAt, :arrivedAt, :closedAt,
                        :linkageAvailable, :linkageFinished, :linkageFailed, :takeover, 0, now(), now()
                    )
                    """;
            jdbcTemplate.update(insertSql, params);
            return rootUuid;
        } else {
            UUID existingId = existingIds.get(0);
            params.addValue("existingId", existingId);
            String updateSql = """
                    UPDATE safety.safety_alert SET
                        title = :title,
                        source = :source,
                        event_type = :eventType,
                        risk_level_code = :riskLevelCode,
                        status_code = :statusCode,
                        previous_risk_level_code = :previousRiskLevelCode,
                        upgraded_from_code = :upgradedFromCode,
                        mobile_stage_code = :mobileStageCode,
                        priority = :priority,
                        area_code = :areaCode,
                        area_name_snapshot = :areaNameSnapshot,
                        target_object_type = :targetObjectType,
                        target_object_id = :targetObjectId,
                        target_object_name_snapshot = :targetObjectNameSnapshot,
                        assignee_user_code = :assigneeUserCode,
                        assignee_name_snapshot = :assigneeNameSnapshot,
                        confirm_user_code = :confirmUserCode,
                        confirm_user_name_snapshot = :confirmUserNameSnapshot,
                        review_user_code = :reviewUserCode,
                        review_user_name_snapshot = :reviewUserNameSnapshot,
                        review_note = :reviewNote,
                        decision_source_type = :decisionSourceType,
                        decision_source_code = :decisionSourceCode,
                        decision_source_version = :decisionSourceVersion,
                        rule_code = :ruleCode,
                        rule_version = :ruleVersion,
                        origin = :origin,
                        edge_node_code = :edgeNodeCode,
                        offline_event_id = :offlineEventId,
                        rule_version_used = :ruleVersionUsed,
                        offline_occurred = :offlineOccurred,
                        sync_delay_sec = :syncDelaySec,
                        synced_at = :syncedAt,
                        dedup_key = :dedupKey,
                        duration_sec = :durationSec,
                        sla_limit_min = :slaLimitMin,
                        sla_deadline = :slaDeadline,
                        occurred_at = :occurredAt,
                        confirmed_at = :confirmedAt,
                        accepted_at = :acceptedAt,
                        arrived_at = :arrivedAt,
                        closed_at = :closedAt,
                        linkage_available = :linkageAvailable,
                        linkage_finished = :linkageFinished,
                        linkage_failed = :linkageFailed,
                        takeover = :takeover,
                        lock_version = lock_version + 1,
                        updated_at = now()
                    WHERE id = :existingId
                    """;
            jdbcTemplate.update(updateSql, params);
            return existingId;
        }
    }

    private void appendTimelineEvents(UUID rootUuid, DemoAlert a) {
        if (a.timeline == null || a.timeline.isEmpty()) {
            return;
        }
        LegacySequenceSynchronizer.executeWithSequenceSelfHeal(
                rawJdbcTemplate, supportsPgAdvisoryLock(),
                "safety_alert_timeline", "pk_safety_alert_timeline", "seq_safety_alert_timeline",
                () -> {
                    List<Integer> existingSeqs = jdbcTemplate.query(
                            "SELECT sequence_no FROM safety.safety_alert_timeline WHERE alert_id = :alertId",
                            Map.of("alertId", rootUuid),
                            (rs, rowNum) -> rs.getInt(1)
                    );
                    Set<Integer> seqSet = new HashSet<>(existingSeqs);
                    int maxSeq = seqSet.stream().max(Integer::compareTo).orElse(0);

                    String insertSql = """
                            INSERT INTO safety.safety_alert_timeline (
                                alert_id, sequence_no, event_type, state_code, message, occurred_at, created_at
                            ) VALUES (
                                :alertId, :sequenceNo, :eventType, :stateCode, :message, :occurredAt, now()
                            )
                            """;

                    for (TimelineEvent event : a.timeline) {
                        int seq = event.sequenceNo() != null ? event.sequenceNo() : ++maxSeq;
                        if (seqSet.contains(seq)) {
                            // 已持久化节点的 message/occurred_at 严格只读（append-only）；
                            // 复查-D3：state_code 例外同步——内存快照已把前序节点收敛为 done，
                            // 不回写会导致 DB 中多个节点同时 active 且重启后持续累积
                            jdbcTemplate.update(
                                    "UPDATE safety.safety_alert_timeline SET state_code = :state "
                                            + "WHERE alert_id = :alertId AND sequence_no = :sequenceNo AND state_code <> :state",
                                    new MapSqlParameterSource()
                                            .addValue("state", event.state() != null ? event.state() : "done")
                                            .addValue("alertId", rootUuid)
                                            .addValue("sequenceNo", seq));
                            continue;
                        }
                        seqSet.add(seq);

                        String eventType = event.eventType() != null ? event.eventType() : inferTimelineEventType(event.text());
                        String state = event.state() != null ? event.state() : "done";
                        Timestamp occurredAtTs = event.at() != null ? Timestamp.from(event.at().toInstant())
                                : Timestamp.from(OffsetDateTime.now(clock).toInstant());

                        jdbcTemplate.update(insertSql, new MapSqlParameterSource()
                                .addValue("alertId", rootUuid)
                                .addValue("sequenceNo", seq)
                                .addValue("eventType", eventType)
                                .addValue("stateCode", state)
                                .addValue("message", event.text())
                                .addValue("occurredAt", occurredAtTs)
                        );
                    }
                    return null;
                });
    }

    private void saveEvidence(UUID rootUuid, DemoAlert a) {
        if (a.evidence == null) {
            return;
        }

        String evidenceType = resolveEvidenceType(a.evidence);
        String sourceCode = resolveEvidenceSource(a.evidence);
        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(a.evidence);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize alert evidence to JSON", e);
        }
        PGobject payloadPg = toPgJsonb(payloadJson);
        Timestamp occurredAtTs = Timestamp.from(a.occurredAt != null ? a.occurredAt.toInstant()
                : OffsetDateTime.now(clock).toInstant());

        List<Long> evidenceIds = jdbcTemplate.query(
                "SELECT id FROM safety.safety_alert_evidence WHERE alert_id = :alertId LIMIT 1",
                Map.of("alertId", rootUuid),
                (rs, rowNum) -> rs.getLong(1)
        );

        if (evidenceIds.isEmpty()) {
            LegacySequenceSynchronizer.executeWithSequenceSelfHeal(
                    rawJdbcTemplate, supportsPgAdvisoryLock(),
                    "safety_alert_evidence", "pk_safety_alert_evidence", "seq_safety_alert_evidence",
                    () -> jdbcTemplate.update("""
                            INSERT INTO safety.safety_alert_evidence (
                                alert_id, evidence_type, source_code, occurred_at, payload, created_at
                            ) VALUES (
                                :alertId, :evidenceType, :sourceCode, :occurredAt, :payload, now()
                            )
                            """, new MapSqlParameterSource()
                            .addValue("alertId", rootUuid)
                            .addValue("evidenceType", evidenceType)
                            .addValue("sourceCode", sourceCode)
                            .addValue("occurredAt", occurredAtTs)
                            .addValue("payload", payloadPg)
                    ));
        } else {
            jdbcTemplate.update("""
                    UPDATE safety.safety_alert_evidence
                    SET evidence_type = :evidenceType,
                        source_code = :sourceCode,
                        occurred_at = :occurredAt,
                        payload = :payload
                    WHERE id = :id
                    """, new MapSqlParameterSource()
                    .addValue("id", evidenceIds.get(0))
                    .addValue("evidenceType", evidenceType)
                    .addValue("sourceCode", sourceCode)
                    .addValue("occurredAt", occurredAtTs)
                    .addValue("payload", payloadPg)
            );
        }
    }

    private void saveTreatment(UUID rootUuid, DemoAlert a) {
        if (a.treatment == null) {
            return;
        }
        TreatmentRecord tr = a.treatment;
        PGobject measuresPg = tr.measures() != null ? toPgJsonb(toJson(tr.measures())) : null;
        var attachments = objectMapper.createArrayNode();
        if (tr.attachment() != null) attachments.add(tr.attachment());
        tr.photos().forEach(photo -> attachments.add(objectMapper.valueToTree(photo)));
        // 表内没有备注列：备注作为无 id 的对象随附件数组保存，旧版本读取时会忽略它
        if (tr.note() != null && !tr.note().isBlank()) {
            attachments.addObject().put("kind", TREATMENT_NOTE_KIND).put("text", tr.note());
        }
        PGobject attachmentsPg = attachments.isEmpty() ? null : toPgJsonb(attachments.toString());
        Timestamp submittedAtTs = resolveEventStepTimestamp(tr.submittedAt(), tr.submitTime(), a.occurredAt);
        if (submittedAtTs == null) {
            submittedAtTs = Timestamp.from(OffsetDateTime.now(clock).toInstant());
        }

        List<Long> treatmentIds = jdbcTemplate.query(
                "SELECT id FROM safety.safety_alert_treatment WHERE alert_id = :alertId LIMIT 1",
                Map.of("alertId", rootUuid),
                (rs, rowNum) -> rs.getLong(1)
        );

        if (treatmentIds.isEmpty()) {
            Timestamp finalSubmittedAtTs = submittedAtTs;
            LegacySequenceSynchronizer.executeWithSequenceSelfHeal(
                    rawJdbcTemplate, supportsPgAdvisoryLock(),
                    "safety_alert_treatment", "pk_safety_alert_treatment", "seq_safety_alert_treatment",
                    () -> jdbcTemplate.update("""
                            INSERT INTO safety.safety_alert_treatment (
                                alert_id, measures, summary, operator_name_snapshot, attachments, submitted_at, created_at
                            ) VALUES (
                                :alertId, :measures, :summary, :operatorName, :attachments, :submittedAt, now()
                            )
                            """, new MapSqlParameterSource()
                            .addValue("alertId", rootUuid)
                            .addValue("measures", measuresPg)
                            .addValue("summary", tr.result())
                            .addValue("operatorName", tr.handler())
                            .addValue("attachments", attachmentsPg)
                            .addValue("submittedAt", finalSubmittedAtTs)
                    ));
        } else {
            jdbcTemplate.update("""
                    UPDATE safety.safety_alert_treatment
                    SET measures = :measures,
                        summary = :summary,
                        operator_name_snapshot = :operatorName,
                        attachments = :attachments,
                        submitted_at = :submittedAt
                    WHERE id = :id
                    """, new MapSqlParameterSource()
                    .addValue("id", treatmentIds.get(0))
                    .addValue("measures", measuresPg)
                    .addValue("summary", tr.result())
                    .addValue("operatorName", tr.handler())
                    .addValue("attachments", attachmentsPg)
                    .addValue("submittedAt", submittedAtTs)
            );
        }
    }

    private void saveLinkage(UUID rootUuid, DemoAlert a) {
        if ((a.linkage == null || a.linkage.isEmpty()) && !a.linkageAvailable) {
            return;
        }

        String statusCode = a.linkageFinished ? "FINISHED"
                : (a.linkageFailed ? "FAILED"
                : (a.takeover ? "TAKEOVER" : "STARTED"));
        Timestamp startedAtTs = Timestamp.from(a.occurredAt != null ? a.occurredAt.toInstant()
                : OffsetDateTime.now(clock).toInstant());
        Timestamp finishedAtTs = a.linkageFinished ? Timestamp.from(OffsetDateTime.now(clock).toInstant()) : null;

        List<Long> linkageIds = jdbcTemplate.query(
                "SELECT id FROM safety.safety_alert_linkage WHERE alert_id = :alertId LIMIT 1",
                Map.of("alertId", rootUuid),
                (rs, rowNum) -> rs.getLong(1)
        );

        Long linkageId;
        if (linkageIds.isEmpty()) {
            linkageId = LegacySequenceSynchronizer.executeWithSequenceSelfHeal(
                    rawJdbcTemplate, supportsPgAdvisoryLock(),
                    "safety_alert_linkage", "pk_safety_alert_linkage", "seq_safety_alert_linkage",
                    () -> jdbcTemplate.queryForObject("""
                            INSERT INTO safety.safety_alert_linkage (
                                alert_id, status_code, started_at, finished_at, created_at
                            ) VALUES (
                                :alertId, :statusCode, :startedAt, :finishedAt, now()
                            ) RETURNING id
                            """, new MapSqlParameterSource()
                            .addValue("alertId", rootUuid)
                            .addValue("statusCode", statusCode)
                            .addValue("startedAt", startedAtTs)
                            .addValue("finishedAt", finishedAtTs),
                            Long.class
                    ));
        } else {
            linkageId = linkageIds.get(0);
            jdbcTemplate.update("""
                    UPDATE safety.safety_alert_linkage
                    SET status_code = :statusCode,
                        finished_at = :finishedAt
                    WHERE id = :id
                    """, new MapSqlParameterSource()
                    .addValue("id", linkageId)
                    .addValue("statusCode", statusCode)
                    .addValue("finishedAt", finishedAtTs)
            );
        }

        if (linkageId != null && a.linkage != null && !a.linkage.isEmpty()) {
            Long finalLinkageId = linkageId;
            LegacySequenceSynchronizer.executeWithSequenceSelfHeal(
                    rawJdbcTemplate, supportsPgAdvisoryLock(),
                    "safety_alert_linkage_step", "pk_safety_alert_linkage_step", "seq_safety_alert_linkage_step",
                    () -> {
                        for (int i = 0; i < a.linkage.size(); i++) {
                            LinkageStep step = a.linkage.get(i);
                            int stepNo = i + 1;
                            String stepName = (step.id() != null ? step.id() + ":" : "") + (step.label() != null ? step.label() : "");
                            String stepStatus = step.state() != null ? step.state().toUpperCase() : "WAIT";
                            String actionText = step.detail();

                            List<Long> stepIds = jdbcTemplate.query(
                                    "SELECT id FROM safety.safety_alert_linkage_step WHERE linkage_id = :linkageId AND step_no = :stepNo",
                                    Map.of("linkageId", finalLinkageId, "stepNo", stepNo),
                                    (rs, rowNum) -> rs.getLong(1)
                            );

                            if (stepIds.isEmpty()) {
                                jdbcTemplate.update("""
                                        INSERT INTO safety.safety_alert_linkage_step (
                                            linkage_id, step_no, step_name, status_code, action_text, created_at
                                        ) VALUES (
                                            :linkageId, :stepNo, :stepName, :statusCode, :actionText, now()
                                        )
                                        """, new MapSqlParameterSource()
                                        .addValue("linkageId", finalLinkageId)
                                        .addValue("stepNo", stepNo)
                                        .addValue("stepName", stepName)
                                        .addValue("statusCode", stepStatus)
                                        .addValue("actionText", actionText)
                                );
                            } else {
                                jdbcTemplate.update("""
                                        UPDATE safety.safety_alert_linkage_step
                                        SET step_name = :stepName,
                                            status_code = :statusCode,
                                            action_text = :actionText
                                        WHERE id = :id
                                        """, new MapSqlParameterSource()
                                        .addValue("id", stepIds.get(0))
                                        .addValue("stepName", stepName)
                                        .addValue("statusCode", stepStatus)
                                        .addValue("actionText", actionText)
                                );
                            }
                        }
                        return null;
                    });
        }
    }

    // ---------- 批量加载子表聚合数据（规避 N+1，且按 <= 1000 分块杜绝 32,767 参数溢出） ----------

    private void loadAggregateChildren(Map<UUID, DemoAlert> alertMap) {
        loadAggregateChildren(alertMap, IN_CLAUSE_BATCH_SIZE);
    }

    void loadAggregateChildren(Map<UUID, DemoAlert> alertMap, int batchSize) {
        if (alertMap.isEmpty()) {
            return;
        }
        int stepSize = Math.max(1, Math.min(batchSize, IN_CLAUSE_BATCH_SIZE));
        List<UUID> ids = new ArrayList<>(alertMap.keySet());
        Map<Long, UUID> linkageToAlert = new HashMap<>();

        for (int start = 0; start < ids.size(); start += stepSize) {
            List<UUID> chunk = ids.subList(start, Math.min(start + stepSize, ids.size()));
            Map<String, Object> idParam = Map.of("ids", chunk);

            // 1. 分块批量加载时间线
            jdbcTemplate.query("""
                    SELECT alert_id, sequence_no, event_type, state_code, message, occurred_at
                    FROM safety.safety_alert_timeline
                    WHERE alert_id IN (:ids)
                    ORDER BY alert_id, sequence_no ASC
                    """, idParam, rs -> {
                UUID alertId = (UUID) rs.getObject("alert_id");
                DemoAlert a = alertMap.get(alertId);
                if (a != null) {
                    Timestamp ts = rs.getTimestamp("occurred_at");
                    OffsetDateTime at = ts != null ? ts.toInstant().atZone(ZONE).toOffsetDateTime() : null;
                    String time = at != null ? at.format(HMS) : null;
                    a.timeline.add(TimelineEvent.event(at, time, rs.getString("message"),
                            rs.getString("state_code"), rs.getString("event_type"), rs.getInt("sequence_no")));
                }
            });

            // 2. 分块批量加载证据
            jdbcTemplate.query("""
                    SELECT alert_id, evidence_type, source_code, occurred_at, payload
                    FROM safety.safety_alert_evidence
                    WHERE alert_id IN (:ids)
                    """, idParam, rs -> {
                UUID alertId = (UUID) rs.getObject("alert_id");
                DemoAlert a = alertMap.get(alertId);
                if (a != null) {
                    String payload = rs.getString("payload");
                    String evType = rs.getString("evidence_type");
                    a.evidence = deserializeEvidence(payload, evType);
                }
            });

            // 3. 分块批量加载处置记录
            jdbcTemplate.query("""
                    SELECT alert_id, measures, summary, operator_name_snapshot, attachments, submitted_at
                    FROM safety.safety_alert_treatment
                    WHERE alert_id IN (:ids)
                    ORDER BY id ASC
                    """, idParam, rs -> {
                UUID alertId = (UUID) rs.getObject("alert_id");
                DemoAlert a = alertMap.get(alertId);
                if (a != null) {
                    List<String> measures = deserializeMeasures(rs.getString("measures"));
                    String summary = rs.getString("summary");
                    String handler = rs.getString("operator_name_snapshot");
                    TreatmentAttachments attachments = deserializeAttachments(rs.getString("attachments"));
                    Timestamp subTs = rs.getTimestamp("submitted_at");
                    OffsetDateTime submittedAt = subTs != null ? subTs.toInstant().atZone(ZONE).toOffsetDateTime() : null;
                    String submitTime = submittedAt != null ? submittedAt.format(HMS) : null;
                    a.treatment = new TreatmentRecord(measures, summary, attachments.legacy(), attachments.note(), submitTime, handler,
                            attachments.photos(), submittedAt);
                }
            });

            // 4. 分块批量加载联动会话
            jdbcTemplate.query("""
                    SELECT id, alert_id, status_code
                    FROM safety.safety_alert_linkage
                    WHERE alert_id IN (:ids)
                    """, idParam, rs -> {
                linkageToAlert.put(rs.getLong("id"), (UUID) rs.getObject("alert_id"));
            });
        }

        if (!linkageToAlert.isEmpty()) {
            List<Long> allLinkageIds = new ArrayList<>(linkageToAlert.keySet());
            for (int start = 0; start < allLinkageIds.size(); start += stepSize) {
                List<Long> linkageChunk = allLinkageIds.subList(start, Math.min(start + stepSize, allLinkageIds.size()));
                jdbcTemplate.query("""
                        SELECT linkage_id, step_no, step_name, status_code, action_text
                        FROM safety.safety_alert_linkage_step
                        WHERE linkage_id IN (:linkageIds)
                        ORDER BY linkage_id, step_no ASC
                        """, Map.of("linkageIds", linkageChunk), rs -> {
                    Long linkageId = rs.getLong("linkage_id");
                    UUID alertId = linkageToAlert.get(linkageId);
                    DemoAlert a = alertMap.get(alertId);
                    if (a != null) {
                        String stepName = rs.getString("step_name");
                        String stepId = "step-" + rs.getInt("step_no");
                        String label = stepName;
                        if (stepName != null && stepName.contains(":")) {
                            String[] parts = stepName.split(":", 2);
                            stepId = parts[0];
                            label = parts[1];
                        }
                        String statusCode = rs.getString("status_code");
                        String state = statusCode != null ? statusCode.toLowerCase() : "wait";
                        a.linkage.add(new LinkageStep(stepId, label, state, rs.getString("action_text"), null));
                    }
                });
            }
        }
    }

    // ---------- 查询条件与映射辅助 ----------

    /**
     * P1-11：将生命周期步骤时间解析为精确 Timestamp，优先采用完整 OffsetDateTime；
     * 若仅存历史 HH:mm:ss 字符串，则以事件自身 occurredAt 所在上海时区日期为锚点（若时分秒早于 occurredAt 则顺延 +1 天），
     * 严禁按 LocalDate.now(clock) 重拼导致跨午夜保存时向未来漂移 +24h。
     */
    private Timestamp resolveEventStepTimestamp(OffsetDateTime exact, String timeText, OffsetDateTime anchorOccurredAt) {
        if (exact != null) {
            return Timestamp.from(exact.toInstant());
        }
        if (timeText == null || timeText.isBlank()) {
            return null;
        }
        String trimmed = timeText.trim();
        try {
            return Timestamp.from(OffsetDateTime.parse(trimmed).toInstant());
        } catch (Exception ignored) {
        }
        try {
            LocalTime lt = LocalTime.parse(trimmed, HMS);
            if (anchorOccurredAt != null) {
                var anchorZoned = anchorOccurredAt.atZoneSameInstant(ZONE);
                LocalDate baseDate = anchorZoned.toLocalDate();
                if (lt.isBefore(anchorZoned.toLocalTime().truncatedTo(java.time.temporal.ChronoUnit.SECONDS))) {
                    baseDate = baseDate.plusDays(1);
                }
                return Timestamp.from(baseDate.atTime(lt).atZone(ZONE).toInstant());
            }
            var nowZoned = OffsetDateTime.now(clock).atZoneSameInstant(ZONE);
            var candidate = nowZoned.toLocalDate().atTime(lt).atZone(ZONE);
            if (candidate.isAfter(nowZoned.plusMinutes(1))) {
                candidate = candidate.minusDays(1);
            }
            return Timestamp.from(candidate.toInstant());
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 复查-P2-4：timeRange 口径（近2小时/近4小时）→ occurred_at 下界；未知标签忽略。 */
    private OffsetDateTime timeRangeStart(String timeRange) {
        if (timeRange == null || timeRange.isBlank()) {
            return null;
        }
        return switch (timeRange) {
            case "近2小时" -> OffsetDateTime.now(clock).minusHours(2);
            case "近4小时" -> OffsetDateTime.now(clock).minusHours(4);
            default -> null;
        };
    }

    /** 复查-5.3：时间边界非法时统一 400（此前 JDBC 静默忽略、内存路径 500，三处行为不一）。 */
    private static OffsetDateTime parseBoundaryOrThrow(String iso) {
        try {
            return OffsetDateTime.parse(iso.trim());
        } catch (RuntimeException ex) {
            throw com.bproject.safety.common.error.ApiException.badRequest(
                    "时间参数格式非法（要求 ISO-8601 OffsetDateTime）: " + iso);
        }
    }

    private void buildQueryConditions(AlertQuery q, StringBuilder sql, MapSqlParameterSource params) {
        if (q.keyword() != null && !q.keyword().isBlank()) {
            String pattern = "%" + q.keyword().trim() + "%";
            sql.append("""
                    AND (alert_no ILIKE :kwPattern
                         OR title ILIKE :kwPattern
                         OR target_object_name_snapshot ILIKE :kwPattern
                         OR target_object_id ILIKE :kwPattern
                         OR dedup_key ILIKE :kwPattern
                         OR rule_code ILIKE :kwPattern
                         OR assignee_name_snapshot ILIKE :kwPattern
                         OR id IN (SELECT alert_id FROM safety.safety_alert_evidence
                                   WHERE evidence_type = 'AI'
                                     AND lower(coalesce(nullif(source_code, ''), payload ->> 'camera')) = lower(:cameraId)))
                    """);
            params.addValue("kwPattern", pattern);
            params.addValue("cameraId", q.keyword().trim());
        }
        if (q.risk() != null && !q.risk().isBlank()) {
            sql.append(" AND risk_level_code = :risk ");
            params.addValue("risk", RiskLevels.normalize(q.risk()));
        }
        if (q.status() != null && !q.status().isBlank()) {
            java.util.Set<String> codes = AlertStatuses.filterCodes(q.status());
            if (codes.isEmpty()) {
                sql.append(" AND 1 = 0 ");
            } else {
                sql.append(" AND status_code IN (:status) ");
                params.addValue("status", codes);
            }
        }
        if (q.area() != null && !q.area().isBlank()) {
            sql.append(" AND (area_code = :area OR area_name_snapshot = :area) ");
            params.addValue("area", q.area().trim());
        }
        OffsetDateTime trStart = timeRangeStart(q.timeRange());
        if (trStart != null) {
            sql.append(" AND occurred_at >= :trStart ");
            params.addValue("trStart", Timestamp.from(trStart.toInstant()));
        }
        if (q.eventType() != null && !q.eventType().isBlank()) {
            sql.append(" AND event_type = :eventType ");
            params.addValue("eventType", q.eventType().trim());
        }
        if (q.deviceCode() != null) {
            sql.append(" AND (target_object_id = :deviceCode OR target_object_name_snapshot = :deviceCode) ");
            params.addValue("deviceCode", q.deviceCode());
        }
        if (q.source() != null && !q.source().isBlank()) {
            sql.append(" AND source = :source ");
            params.addValue("source", q.source().trim());
        }
        if (q.assignee() != null && !q.assignee().isBlank()) {
            sql.append(" AND (assignee_user_code = :assignee OR assignee_name_snapshot ILIKE :assigneePattern) ");
            params.addValue("assignee", q.assignee().trim());
            params.addValue("assigneePattern", "%" + q.assignee().trim() + "%");
        }
        if (q.from() != null && !q.from().isBlank()) {
            OffsetDateTime fromOdt = parseBoundaryOrThrow(q.from());
            sql.append(" AND occurred_at >= :fromTs ");
            params.addValue("fromTs", Timestamp.from(fromOdt.toInstant()));
        }
        if (q.to() != null && !q.to().isBlank()) {
            OffsetDateTime toOdt = parseBoundaryOrThrow(q.to());
            sql.append(" AND occurred_at <= :toTs ");
            params.addValue("toTs", Timestamp.from(toOdt.toInstant()));
        }
    }

    private DemoAlert mapAlertRoot(ResultSet rs) throws SQLException {
        DemoAlert a = new DemoAlert();
        a.id = rs.getString("alert_no");
        a.title = rs.getString("title");
        a.source = rs.getString("source");
        a.eventType = rs.getString("event_type");
        a.riskCode = rs.getString("risk_level_code");
        a.statusCode = rs.getString("status_code");
        a.previousRiskLevelCode = rs.getString("previous_risk_level_code");
        a.upgradedFromCode = rs.getString("upgraded_from_code");
        a.mobileStage = rs.getString("mobile_stage_code");
        a.priority = rs.getString("priority");
        a.area = rs.getString("area_name_snapshot");
        a.target = rs.getString("target_object_name_snapshot");
        a.assigneeUserCode = rs.getString("assignee_user_code");
        a.assignee = rs.getString("assignee_name_snapshot");
        a.confirmUser = rs.getString("confirm_user_name_snapshot");
        a.reviewUser = rs.getString("review_user_name_snapshot");
        a.reviewNote = rs.getString("review_note");
        a.decisionSourceType = rs.getString("decision_source_type");
        a.decisionSourceCode = rs.getString("decision_source_code");
        a.decisionSourceVersion = rs.getString("decision_source_version");
        a.ruleId = rs.getString("rule_code");
        a.ruleVersion = rs.getString("rule_version");
        a.origin = rs.getString("origin");
        a.dedupKey = rs.getString("dedup_key");
        a.durationSec = rs.getInt("duration_sec");

        int slaLimit = rs.getInt("sla_limit_min");
        a.slaLimitMin = rs.wasNull() ? null : slaLimit;

        Timestamp occurredTs = rs.getTimestamp("occurred_at");
        if (occurredTs != null) {
            a.occurredAt = occurredTs.toInstant().atZone(ZONE).toOffsetDateTime();
            a.time = a.occurredAt.format(HMS);
        }

        Timestamp slaDeadlineTs = rs.getTimestamp("sla_deadline");
        if (slaDeadlineTs != null) {
            a.slaDeadline = slaDeadlineTs.toInstant().atZone(ZONE).toOffsetDateTime();
            if (!AlertStatuses.CLOSED.equals(a.statusCode)) {
                a.slaRemainingSec = Duration.between(OffsetDateTime.now(clock), a.slaDeadline).toSeconds();
            }
        }

        Timestamp confirmedTs = rs.getTimestamp("confirmed_at");
        if (confirmedTs != null) {
            a.confirmedAt = confirmedTs.toInstant().atZone(ZONE).toOffsetDateTime();
            a.confirmTime = a.confirmedAt.format(HMS);
        }

        Timestamp acceptedTs = rs.getTimestamp("accepted_at");
        if (acceptedTs != null) {
            a.acceptedAt = acceptedTs.toInstant().atZone(ZONE).toOffsetDateTime();
            a.acceptTime = a.acceptedAt.format(HMS);
        }

        Timestamp arrivedTs = rs.getTimestamp("arrived_at");
        if (arrivedTs != null) {
            a.arrivedAt = arrivedTs.toInstant().atZone(ZONE).toOffsetDateTime();
        }

        Timestamp closedTs = rs.getTimestamp("closed_at");
        if (closedTs != null) {
            a.closedAt = closedTs.toInstant().atZone(ZONE).toOffsetDateTime();
        }

        Timestamp updatedTs = rs.getTimestamp("updated_at");
        if (updatedTs != null) {
            a.updatedAt = updatedTs.toInstant().atZone(ZONE).toOffsetDateTime();
        }

        a.linkageAvailable = rs.getBoolean("linkage_available");
        a.linkageFinished = rs.getBoolean("linkage_finished");
        a.linkageFailed = rs.getBoolean("linkage_failed");
        a.takeover = rs.getBoolean("takeover");

        if ("EDGE_REPLAY".equals(a.origin)) {
            DemoAlert.EdgeReplayMeta replay = new DemoAlert.EdgeReplayMeta();
            replay.edgeNodeId = rs.getString("edge_node_code");
            replay.offlineEventId = rs.getString("offline_event_id");
            replay.ruleVersionUsed = rs.getString("rule_version_used");
            replay.offlineOccurred = rs.getBoolean("offline_occurred");
            long delay = rs.getLong("sync_delay_sec");
            replay.syncDelaySec = rs.wasNull() ? null : delay;
            Timestamp syncTs = rs.getTimestamp("synced_at");
            if (syncTs != null) {
                replay.syncedAt = syncTs.toInstant().atZone(ZONE).toOffsetDateTime();
            }
            a.edgeReplay = replay;
        }

        return a;
    }

    private String resolveAreaCode(String areaName) {
        if (areaName == null || areaName.isBlank()) {
            return null;
        }
        return masterData.areas().stream()
                .filter(a -> a.name().equals(areaName) || a.code().equals(areaName))
                .map(DemoMasterData.DemoArea::code)
                .findFirst()
                .orElse(areaName);
    }

    private String resolveUserCode(String userName) {
        if (userName == null || userName.isBlank() || "待分配".equals(userName)) {
            return null;
        }
        return masterData.users().stream()
                .filter(u -> userName.contains(u.name()) || userName.equals(u.id()))
                .map(DemoMasterData.DemoUser::id)
                .findFirst()
                .orElse(null);
    }

    private String resolveEvidenceType(AlertEvidence ev) {
        if (ev instanceof AlertEvidence.PersonnelEvidence) {
            return "PERSONNEL";
        } else if (ev instanceof AlertEvidence.CollisionEvidence) {
            return "COLLISION";
        } else if (ev instanceof AlertEvidence.AiEvidence) {
            return "AI";
        } else if (ev instanceof AlertEvidence.MetricEvidence) {
            return "METRIC";
        }
        return "UNKNOWN";
    }

    private String resolveEvidenceSource(AlertEvidence ev) {
        if (ev instanceof AlertEvidence.PersonnelEvidence p) {
            return p.band();
        } else if (ev instanceof AlertEvidence.CollisionEvidence c) {
            return c.radar();
        } else if (ev instanceof AlertEvidence.AiEvidence a) {
            return a.camera();
        }
        return null;
    }

    private AlertEvidence deserializeEvidence(String payloadJson, String evidenceType) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(payloadJson);
            String kind = node.has("kind") ? node.get("kind").asText() : "";
            if ("personnel".equalsIgnoreCase(kind) || "PERSONNEL".equalsIgnoreCase(evidenceType)) {
                return objectMapper.treeToValue(node, AlertEvidence.PersonnelEvidence.class);
            } else if ("collision".equalsIgnoreCase(kind) || "COLLISION".equalsIgnoreCase(evidenceType)) {
                return objectMapper.treeToValue(node, AlertEvidence.CollisionEvidence.class);
            } else if ("ai".equalsIgnoreCase(kind) || "AI".equalsIgnoreCase(evidenceType)) {
                return objectMapper.treeToValue(node, AlertEvidence.AiEvidence.class);
            } else if (kind.contains("metric") || "METRIC".equalsIgnoreCase(evidenceType)) {
                return objectMapper.treeToValue(node, AlertEvidence.MetricEvidence.class);
            }
            return null;
        } catch (Exception e) {
            log.warn("Failed to deserialize evidence payload: {}", payloadJson, e);
            return null;
        }
    }

    private List<String> deserializeMeasures(String measuresJson) {
        if (measuresJson == null || measuresJson.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(measuresJson, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private static final String TREATMENT_NOTE_KIND = "note";

    private record TreatmentAttachments(String legacy, List<AlertPhoto> photos, String note) {}

    private TreatmentAttachments deserializeAttachments(String attachmentsJson) {
        if (attachmentsJson == null || attachmentsJson.isBlank()) return new TreatmentAttachments(null, List.of(), null);
        String legacy = null;
        String note = null;
        List<AlertPhoto> photos = new ArrayList<>();
        try {
            for (JsonNode entry : objectMapper.readTree(attachmentsJson)) {
                if (entry.isTextual() && legacy == null) legacy = entry.asText();
                if (entry.isObject() && entry.hasNonNull("id")) photos.add(objectMapper.treeToValue(entry, AlertPhoto.class));
                else if (TREATMENT_NOTE_KIND.equals(entry.path("kind").asText())) note = entry.path("text").asText(null);
            }
        } catch (JsonProcessingException e) {
            log.warn("Unable to read saved treatment attachments", e);
        }
        return new TreatmentAttachments(legacy, photos, note);
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize object to JSON", e);
        }
    }

    private PGobject toPgJsonb(String jsonStr) {
        if (jsonStr == null) {
            return null;
        }
        try {
            PGobject obj = new PGobject();
            obj.setType("jsonb");
            obj.setValue(jsonStr);
            return obj;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to construct PGobject jsonb", e);
        }
    }

    private String inferTimelineEventType(String text) {
        if (text == null) {
            return AlertTimelineEventTypes.NOTE;
        }
        if (text.contains("提交处置结果")) {
            return AlertTimelineEventTypes.TREATMENT_SUBMITTED;
        }
        if (text.contains("复核驳回")) {
            return AlertTimelineEventTypes.REVIEW_REJECTED;
        }
        if (text.contains("复核通过") || text.contains("事件关闭") || text.contains("风险解除，事件关闭")) {
            return AlertTimelineEventTypes.CLOSED;
        }
        if (text.contains("升级为")) {
            return AlertTimelineEventTypes.ESCALATED;
        }
        if (text.contains("已派发")) {
            return AlertTimelineEventTypes.ASSIGNED;
        }
        if (text.contains("转派")) {
            return AlertTimelineEventTypes.TRANSFERRED;
        }
        if (text.contains("到达现场") || text.contains("已到达")) {
            return AlertTimelineEventTypes.ARRIVED;
        }
        if (text.contains("接单") || text.contains("赶赴现场")) {
            return AlertTimelineEventTypes.STARTED;
        }
        if (text.contains("确认事件") || text.contains("核实事件") || text.contains("李娜确认") || text.contains("确认并")) {
            return AlertTimelineEventTypes.CONFIRMED;
        }
        if (text.contains("人工接管")) {
            return AlertTimelineEventTypes.TAKEOVER;
        }
        if (text.contains("联动") || text.contains("PLC")) {
            return AlertTimelineEventTypes.LINKAGE_STARTED;
        }
        if (text.contains("生成") && (text.contains("告警") || text.contains("预警"))) {
            return AlertTimelineEventTypes.CREATED;
        }
        return AlertTimelineEventTypes.NOTE;
    }
}
