package com.bdemo.sys.log.task;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.log.task.dto.TaskEventBatchRequest;
import com.bdemo.sys.log.task.dto.TaskEventItemRequest;
import com.bdemo.sys.security.JwtAuthFilter;
import com.bdemo.sys.security.LoginUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 全系统基于 TaskID 的操作日志汇聚与查询服务（只追加表 sys.sys_task_event_log）。
 *
 * 契约要点：
 * - 机器写入：服务端调用方持 X-SSO-Service-Token，每个令牌可绑定一个子系统代号（或平台级无绑定令牌）；
 *   若令牌绑定了子系统代号，事件里的 subsystemCode 必须与之相同，防止跨子系统伪造日志。
 * - 幂等：client_event_id 唯一；openGauss 不用 ON CONFLICT，采用“先查存在性 + 捕获 DuplicateKeyException”双保险。
 * - 安全：params 中 password/token/secret/apiKey/cookie/session/authorization 等敏感键一律删除后再序列化入库。
 * - 查询：登录用户按 UserContext 范围裁剪（非 globalRead 只能查自身 project/region/subsystem 范围）。
 */
@Service
public class TaskEventLogService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> VALID_SUBSYSTEMS = Set.of("PSMS", "WMS", "EHMS", "SCS", "DTS", "SYS");
    private static final Set<String> VALID_ACTION_TYPES = Set.of("CLICK", "BIZ_STEP", "EXCEPTION", "AUTH");
    private static final List<String> SENSITIVE_SUBSTRINGS = List.of(
            "password", "passwd", "token", "secret", "apikey", "api_key", "cookie", "session", "authorization", "credential", "privatekey", "private_key");
    private static final String ZERO_HASH = "0".repeat(64);

    private static final String SELECT_COLS =
            "id, client_event_id, task_id, root_task_id, trace_id, session_id, event_time, received_at, "
                + "actor_user_id, username, role_code, project_id, region_id, subsystem_code, action_type, action_code, "
                + "menu_key, step_seq, object_type, object_id, device_code, location_code, target_location_code, "
                + "cargo_info, status_code, outcome_summary, duration_ms, params_json, source_kind, prev_hash, record_hash";

    @Autowired(required = false)
    private JdbcTemplate db;

    @Value("${sys.task-log.table-name:sys_task_event_log}")
    private String tableName = "sys_task_event_log";

    public TaskEventLogService() {}

    private String table() {
        String t = tableName == null ? "sys_task_event_log" : tableName.trim();
        if (!t.matches("^[A-Za-z0-9_]{1,63}$")) throw new IllegalStateException("Invalid task log table name");
        return "sys." + t;
    }

    /**
     * 将 SYS 自身的参数配置审计变更同步桥接一条到任务日志表（sourceKind='BIZ_BACKEND' 真实系统审计，非模拟数据）。
     * taskId 采用当日参数变更批次号 SYS-CFG-yyyyMMdd，支持在任务时间轴中一键查看并跳转回放；写入失败不影响主流程。
     */
    public void recordSysConfigAudit(String actionCode, String paramKey, String summary, String userId, String username) {
        if (db == null) return;
        try {
            String datePart = LocalDateTime.now().toString().substring(0, 10).replace("-", "");
            String taskId = "SYS-CFG-" + datePart;
            TaskEventItemRequest e = new TaskEventItemRequest();
            e.setClientEventId("sys-cfg-" + datePart + "-" + UUID.randomUUID().toString().substring(0, 8));
            e.setTaskId(taskId);
            e.setEventTime(OffsetDateTime.now().toString());
            e.setSubsystemCode("SYS");
            e.setActionType("BIZ_STEP");
            e.setActionCode("PARAM_" + (actionCode == null ? "EDIT" : actionCode.toUpperCase(Locale.ROOT)));
            e.setActionCode(e.getActionCode().substring(0, Math.min(64, e.getActionCode().length())));
            e.setObjectType("SYS_PARAM");
            e.setObjectId(paramKey == null ? "UNKNOWN" : paramKey);
            e.setOutcomeSummary(summary);
            e.setUsername(username);
            e.setActorUserId(userId);
            e.setSourceKind("BIZ_BACKEND");
            Map<String, Object> p = new HashMap<>();
            p.put("configAction", actionCode);
            p.put("paramKey", paramKey);
            e.setParams(p);

            TaskEventBatchRequest batch = new TaskEventBatchRequest();
            batch.setEvents(List.of(e));
            ingestBatch(batch, null);
        } catch (Exception ex) {
            // 桥接审计失败不影响原有业务操作与 sys_operation_log
            org.slf4j.LoggerFactory.getLogger(TaskEventLogService.class)
                .warn("Task-log bridge for SYS config audit skipped: {}", ex.getMessage());
        }
    }

    /**
     * 批量写入任务日志事件。
     *
     * @param batch              上报请求体
     * @param boundSubsystemCode 服务端令牌绑定的子系统代号（平台级令牌传 null，兼容跨系统统一网关代报）
     */
    public Map<String, Object> ingestBatch(TaskEventBatchRequest batch, String boundSubsystemCode) {
        if (db == null) throw BizException.badRequest("数据库服务不可用");
        if (batch == null || batch.getEvents() == null || batch.getEvents().isEmpty()) {
            throw BizException.badRequest("事件列表不能为空");
        }
        if (batch.getEvents().size() > 100) {
            throw BizException.badRequest("单批次上报事件数不能超过 100 条");
        }

        String boundRaw = normalizeNullable(boundSubsystemCode, 32);
        String bound = boundRaw == null ? null : boundRaw.toUpperCase(Locale.ROOT);
        List<Object[]> validParams = new ArrayList<>();
        String lastHash = latestRecordHash();

        // 先全部校验通过再写入，杜绝一批数据写了一半才发现后半段非法
        for (TaskEventItemRequest e : batch.getEvents()) {
            if (e == null) throw BizException.badRequest("事件对象不能为空");
            String cid = normalizeRequired(e.getClientEventId(), 128, "clientEventId");
            if (!cid.matches("^[A-Za-z0-9_.:\\-]{4,128}$")) throw BizException.badRequest("clientEventId 格式无效");

            String sub = normalizeRequired(e.getSubsystemCode(), 32, "subsystemCode").toUpperCase(Locale.ROOT);
            if (!VALID_SUBSYSTEMS.contains(sub)) throw BizException.badRequest("不支持的 subsystemCode：" + sub);
            if (bound != null && !bound.equals(sub)) {
                throw BizException.forbidden("服务令牌无权上报子系统「" + sub + "」的日志（令牌绑定「" + bound + "」）");
            }

            String actionType = normalizeRequired(e.getActionType(), 16, "actionType").toUpperCase(Locale.ROOT);
            if (!VALID_ACTION_TYPES.contains(actionType)) throw BizException.badRequest("不支持的 actionType：" + actionType);

            String taskId = normalizeNullable(e.getTaskId(), 128);
            if (taskId != null && !taskId.matches("^[A-Za-z0-9_.:\\-]{1,128}$")) throw BizException.badRequest("taskId 格式无效");

            LocalDateTime eventTime = parseEventTime(e.getEventTime());
            String paramsJson = sanitizeAndSerializeParams(e.getParams());
            String statusCode = normalizeNullable(e.getStatusCode(), 32);
            if (statusCode == null) statusCode = "EXCEPTION".equals(actionType) ? "EXCEPTION" : "SUCCESS";
            String sourceKind = normalizeNullable(e.getSourceKind(), 32);
            if (sourceKind == null) sourceKind = "BIZ_BACKEND";

            String recHash = sha256Hex(cid + "|" + (taskId == null ? "" : taskId) + "|" + eventTime + "|" + actionType + "|" + e.getActionCode() + "|" + paramsJson + "|" + lastHash);

            Object[] rowArgs = new Object[]{
                "te-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20),
                cid, taskId, normalizeNullable(e.getRootTaskId(), 128),
                normalizeNullable(e.getTraceId(), 128), normalizeNullable(e.getSessionId(), 128),
                Timestamp.valueOf(eventTime),
                normalizeNullable(e.getActorUserId(), 64), normalizeNullable(e.getUsername(), 64), normalizeNullable(e.getRoleCode(), 64),
                normalizeScope(e.getProjectId()), normalizeScope(e.getRegionId()), sub,
                actionType, normalizeRequired(e.getActionCode(), 64, "actionCode"),
                normalizeNullable(e.getMenuKey(), 128), e.getStepSeq(),
                normalizeNullable(e.getObjectType(), 64), normalizeNullable(e.getObjectId(), 128),
                normalizeNullable(e.getDeviceCode(), 64), normalizeNullable(e.getLocationCode(), 64), normalizeNullable(e.getTargetLocationCode(), 64),
                normalizeNullable(e.getCargoInfo(), 255), statusCode, normalizeNullable(e.getOutcomeSummary(), 512), e.getDurationMs(),
                paramsJson, sourceKind, lastHash, recHash
            };
            validParams.add(rowArgs);
            lastHash = recHash;
        }

        int inserted = 0;
        int duplicated = 0;
        String sql = "INSERT INTO " + table() + " ("
            + "id, client_event_id, task_id, root_task_id, trace_id, session_id, event_time, "
            + "actor_user_id, username, role_code, project_id, region_id, subsystem_code, action_type, action_code, "
            + "menu_key, step_seq, object_type, object_id, device_code, location_code, target_location_code, "
            + "cargo_info, status_code, outcome_summary, duration_ms, params_json, source_kind, prev_hash, record_hash"
            + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

        for (Object[] args : validParams) {
            Integer exists = db.queryForObject("SELECT count(*) FROM " + table() + " WHERE client_event_id=?", Integer.class, args[1]);
            if (exists != null && exists > 0) {
                duplicated++;
                continue;
            }
            try {
                int n = db.update(sql, args);
                if (n > 0) inserted++; else duplicated++;
            } catch (DuplicateKeyException dup) {
                duplicated++;
            }
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("inserted", inserted);
        res.put("duplicated", duplicated);
        return res;
    }

    /** 按 TaskID 查询完整时序步骤（登录用户按 UserContext 范围过滤）。 */
    public List<Map<String, Object>> queryTimeline(String taskId, String projectId, String regionId, String subsystemCode) {
        if (db == null) return List.of();
        String tid = normalizeRequired(taskId, 128, "taskId");
        if (!tid.matches("^[A-Za-z0-9_.:\\-]{1,128}$")) throw BizException.badRequest("taskId 格式无效");

        ScopeFilter sf = buildReadScopeFilter(projectId, regionId, subsystemCode);
        String sql = "SELECT " + SELECT_COLS + " FROM " + table() + " WHERE task_id=? "
            + sf.whereSql + " ORDER BY event_time ASC, step_seq ASC, id ASC LIMIT 5000";
        List<Object> args = new ArrayList<>();
        args.add(tid);
        args.addAll(sf.args);
        List<Map<String, Object>> rows = db.query(sql, this::mapRow, args.toArray());
        rows.sort(Comparator
            .comparing((Map<String, Object> m) -> String.valueOf(m.get("eventTime")))
            .thenComparingInt(m -> m.get("stepSeq") instanceof Number n ? n.intValue() : 0));
        return rows;
    }

    /** 查询可回放/可检索的任务聚合索引列表（按最近活跃时间倒序）。 */
    public List<Map<String, Object>> queryTasks(String projectId, String regionId, String subsystemCode, String keyword, int limit) {
        if (db == null) return List.of();
        int lim = Math.max(1, Math.min(limit, 200));
        ScopeFilter sf = buildReadScopeFilter(projectId, regionId, subsystemCode);
        String kw = (keyword == null || keyword.isBlank()) ? null : "%" + keyword.trim() + "%";
        StringBuilder sql = new StringBuilder(
            "SELECT task_id, COUNT(*) AS step_count, MIN(event_time) AS started_at, MAX(event_time) AS last_event_at, "
            + "MAX(CASE WHEN action_type='EXCEPTION' OR status_code='EXCEPTION' THEN 1 ELSE 0 END) AS has_exception, "
            + "MIN(subsystem_code) AS sample_subsystem, MIN(source_kind) AS source_kind "
            + "FROM " + table() + " WHERE task_id IS NOT NULL " + sf.whereSql);
        List<Object> args = new ArrayList<>(sf.args);
        if (kw != null) {
            sql.append(" AND task_id LIKE ?");
            args.add(kw);
        }
        sql.append(" GROUP BY task_id ORDER BY MAX(event_time) DESC LIMIT ?");
        args.add(lim);

        List<Map<String, Object>> out = new ArrayList<>();
        db.query(sql.toString(), (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("taskId", rs.getString("task_id"));
            m.put("stepCount", rs.getInt("step_count"));
            m.put("startedAt", formatTs(rs.getTimestamp("started_at")));
            m.put("lastEventAt", formatTs(rs.getTimestamp("last_event_at")));
            m.put("hasException", rs.getInt("has_exception") == 1);
            m.put("sampleSubsystem", rs.getString("sample_subsystem"));
            m.put("sourceKind", rs.getString("source_kind"));
            return m;
        }, args.toArray()).forEach(out::add);
        return out;
    }

    private static final class ScopeFilter {
        final String whereSql;
        final List<Object> args;
        ScopeFilter(String whereSql, List<Object> args) { this.whereSql = whereSql; this.args = args; }
    }

    private ScopeFilter buildReadScopeFilter(String projectId, String regionId, String subsystemCode) {
        StringBuilder w = new StringBuilder();
        List<Object> args = new ArrayList<>();

        LoginUser user = JwtAuthFilter.currentUser();
        String p = normalizeScope(projectId);
        String r = normalizeScope(regionId);
        String s = normalizeNullable(subsystemCode, 32);

        if (user != null && user.getUserContext() != null && !user.getUserContext().global()) {
            var ctx = user.getUserContext();
            if (ctx.projectId() != null) {
                w.append(" AND project_id = ?");
                args.add(ctx.projectId());
            }
            if (ctx.regionId() != null) {
                w.append(" AND region_id = ?");
                args.add(ctx.regionId());
            }
            if (ctx.subsystemCode() != null && !ctx.subsystemCode().equals("SYS")) {
                w.append(" AND subsystem_code = ?");
                args.add(ctx.subsystemCode());
            }
            if (ctx.projectId() == null && ctx.regionId() == null && ctx.subsystemCode() != null && !ctx.subsystemCode().equals("SYS")) {
                // 已按 subsystem 限制
            } else if (!ctx.global() && ctx.activeScope() != null && !ctx.activeScope().isEmpty()) {
                var active = ctx.activeScope().get(0);
                w.append(" AND project_id = ?");
                args.add(active.projectId());
            }
        } else {
            if (p != null) { w.append(" AND project_id = ?"); args.add(p); }
            if (r != null) { w.append(" AND region_id = ?"); args.add(r); }
            if (s != null) { w.append(" AND subsystem_code = ?"); args.add(s.toUpperCase(Locale.ROOT)); }
        }
        return new ScopeFilter(w.toString(), args);
    }

    private String latestRecordHash() {
        try {
            List<String> list = db.queryForList("SELECT record_hash FROM " + table() + " ORDER BY received_at DESC LIMIT 1", String.class);
            if (!list.isEmpty() && list.get(0) != null && list.get(0).length() == 64) return list.get(0);
        } catch (Exception ignored) {
            // 空表时查询返回空列表或子查询兼容异常则返回零哈希起点
        }
        return ZERO_HASH;
    }

    private Map<String, Object> mapRow(java.sql.ResultSet rs, int idx) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("clientEventId", rs.getString("client_event_id"));
        m.put("taskId", rs.getString("task_id"));
        m.put("rootTaskId", rs.getString("root_task_id"));
        m.put("traceId", rs.getString("trace_id"));
        m.put("sessionId", rs.getString("session_id"));
        m.put("eventTime", formatTs(rs.getTimestamp("event_time")));
        m.put("receivedAt", formatTs(rs.getTimestamp("received_at")));
        m.put("actorUserId", rs.getString("actor_user_id"));
        m.put("username", rs.getString("username"));
        m.put("roleCode", rs.getString("role_code"));
        m.put("projectId", rs.getString("project_id"));
        m.put("regionId", rs.getString("region_id"));
        m.put("subsystemCode", rs.getString("subsystem_code"));
        m.put("actionType", rs.getString("action_type"));
        m.put("actionCode", rs.getString("action_code"));
        m.put("menuKey", rs.getString("menu_key"));
        int stepSeq = rs.getInt("step_seq");
        m.put("stepSeq", rs.wasNull() ? null : stepSeq);
        m.put("objectType", rs.getString("object_type"));
        m.put("objectId", rs.getString("object_id"));
        m.put("deviceCode", rs.getString("device_code"));
        m.put("locationCode", rs.getString("location_code"));
        m.put("targetLocationCode", rs.getString("target_location_code"));
        m.put("cargoInfo", rs.getString("cargo_info"));
        m.put("statusCode", rs.getString("status_code"));
        m.put("outcomeSummary", rs.getString("outcome_summary"));
        int dur = rs.getInt("duration_ms");
        m.put("durationMs", rs.wasNull() ? null : dur);
        m.put("sourceKind", rs.getString("source_kind"));
        m.put("recordHash", rs.getString("record_hash"));
        String pj = rs.getString("params_json");
        if (pj != null && !pj.isBlank()) {
            try { m.put("params", JSON.readValue(pj, Map.class)); } catch (Exception ignored) { m.put("params", null); }
        }
        return m;
    }

    private static String formatTs(Timestamp ts) {
        if (ts == null) return null;
        return ts.toLocalDateTime().atZone(ZoneId.systemDefault()).toInstant().toString();
    }

    static String sanitizeAndSerializeParams(Map<String, Object> params) {
        if (params == null || params.isEmpty()) return null;
        Map<String, Object> clean = deepSanitize(params);
        try {
            String s = JSON.writeValueAsString(clean);
            if (s.length() > 4000) s = s.substring(0, 4000);
            return s;
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Object sanitizeValue(Object v) {
        if (v instanceof Map<?, ?> m) {
            return deepSanitize((Map<String, Object>) m);
        }
        if (v instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object item : list) out.add(sanitizeValue(item));
            return out;
        }
        if (v instanceof String s) return s.length() > 500 ? s.substring(0, 500) : s;
        return v;
    }

    private static Map<String, Object> deepSanitize(Map<String, Object> in) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : in.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().toLowerCase(Locale.ROOT);
            boolean sensitive = false;
            for (String bad : SENSITIVE_SUBSTRINGS) {
                if (k.contains(bad)) { sensitive = true; break; }
            }
            // 注意保留合法的库位/业务字段如 cargo_info、session 之外的 sessionId 处理：session_id 单列已专门存，params 内 session* 一律剔除防泄露
            if (!sensitive) out.put(e.getKey(), sanitizeValue(e.getValue()));
        }
        return out;
    }

    private static LocalDateTime parseEventTime(String raw) {
        if (raw == null || raw.isBlank()) return LocalDateTime.now();
        String s = raw.trim();
        try {
            return LocalDateTime.ofInstant(OffsetDateTime.parse(s).toInstant(), ZoneId.systemDefault());
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.ofInstant(Instant.parse(s), ZoneId.systemDefault());
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(s);
        } catch (DateTimeParseException e) {
            throw BizException.badRequest("eventTime 时间格式无效（需 ISO-8601，如 2026-12-25T10:15:00+08:00）");
        }
    }

    private static String normalizeRequired(String raw, int maxLen, String fieldName) {
        String v = normalizeNullable(raw, maxLen);
        if (v == null) throw BizException.badRequest("必填字段缺失或为空：" + fieldName);
        return v;
    }

    private static String normalizeNullable(String raw, int maxLen) {
        if (raw == null) return null;
        String v = raw.trim();
        if (v.isEmpty()) return null;
        return v.length() > maxLen ? v.substring(0, maxLen) : v;
    }

    private static String normalizeScope(String raw) {
        String v = normalizeNullable(raw, 64);
        if (v != null && !v.matches("^[A-Za-z0-9_-]{1,64}$")) throw BizException.badRequest("作用域编码格式无效：" + v);
        return v;
    }

    private static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
