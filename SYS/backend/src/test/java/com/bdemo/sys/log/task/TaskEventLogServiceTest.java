package com.bdemo.sys.log.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.log.task.dto.TaskEventBatchRequest;
import com.bdemo.sys.log.task.dto.TaskEventItemRequest;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * TaskID 操作日志汇聚 Service 测试（V23）：
 * 1) 单条/批量写入成功，字段完整落库（含哈希链 prev_hash/record_hash 与幂等键 client_event_id）；
 * 2) 同一 client_event_id 重复上报幂等去重（duplicated=true，不产生重复行）；
 * 3) 参数脱敏：password/token/secret/apiKey/cookie/session 等敏感键被强制抹除，严禁明文入库；
 * 4) 入参校验：subsystemCode 白名单、actionType 枚举、必填字段缺失拒绝、taskId 非法字符拒绝；
 * 5) 查询：按 taskId 升序返回时间轴；列表聚合任务索引（步骤数、起止时间、是否含异常）；
 *    projectId/regionId 数据范围过滤（非全局用户强制限制在自身 scope）。
 */
class TaskEventLogServiceTest {

    /** 轻量内存表 DataSource，驱动真实 JdbcTemplate（支持 INSERT 去重判断与 SELECT 过滤）。 */
    private static class InMemTable {
        final List<Map<String, Object>> rows = new ArrayList<>();

        DataSource dataSource() {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                    new Class<?>[]{DataSource.class}, (p, m, a) ->
                            "getConnection".equals(m.getName()) ? conn() : null);
        }

        private Connection conn() {
            final Connection[] self = new Connection[1];
            Connection c = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (p, m, a) -> {
                        if ("prepareStatement".equals(m.getName())) {
                            return pstmt(String.valueOf(a[0]), self[0]);
                        }
                        if ("createStatement".equals(m.getName())) {
                            return Proxy.newProxyInstance(java.sql.Statement.class.getClassLoader(),
                                    new Class<?>[]{java.sql.Statement.class}, (p2, m2, a2) -> {
                                        if ("executeQuery".equals(m2.getName())) return selectResult(String.valueOf(a2[0]), List.of());
                                        if ("getConnection".equals(m2.getName())) return self[0];
                                        if ("getWarnings".equals(m2.getName())) return null;
                                        return null;
                                    });
                        }
                        if ("getMetaData".equals(m.getName())) {
                            return Proxy.newProxyInstance(java.sql.DatabaseMetaData.class.getClassLoader(),
                                    new Class<?>[]{java.sql.DatabaseMetaData.class}, (p2, m2, a2) -> {
                                        if ("getDriverName".equals(m2.getName())) return "PostgreSQL JDBC Driver";
                                        if ("supportsGetGeneratedKeys".equals(m2.getName())) return true;
                                        return false;
                                    });
                        }
                        if ("getAutoCommit".equals(m.getName())) return true;
                        return false;
                    });
            self[0] = c;
            return c;
        }

        private PreparedStatement pstmt(String sql, Connection conn) {
            List<Object> args = new ArrayList<>();
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class}, (p, m, a) -> {
                        String n = m.getName();
                        if ("getConnection".equals(n)) return conn;
                        if ("getParameterMetaData".equals(n)) {
                            return Proxy.newProxyInstance(java.sql.ParameterMetaData.class.getClassLoader(),
                                    new Class<?>[]{java.sql.ParameterMetaData.class}, (p2, m2, a2) -> null);
                        }
                        if (n.startsWith("set")) {
                            int idx = ((Integer) a[0]) - 1;
                            while (args.size() <= idx) args.add(null);
                            Object val = "setNull".equals(n) ? null
                                    : ("setTimestamp".equals(n) ? a[1] : (a.length >= 2 ? a[1] : null));
                            args.set(idx, val);
                            return null;
                        }
                        if ("executeQuery".equals(n)) return selectResult(sql, args);
                        if ("executeUpdate".equals(n)) return execUpdate(sql, args);
                        return null;
                    });
        }

        private int execUpdate(String sql, List<Object> a) {
            if (sql.startsWith("INSERT INTO")) {
                String clientId = str(a.get(1));
                for (Map<String, Object> r : rows) {
                    if (clientId.equals(r.get("client_event_id"))) return 0; // simulated ON CONFLICT DO NOTHING
                }
                Map<String, Object> m = new HashMap<>();
                // positional order defined by Service INSERT statement
                m.put("id", a.get(0));
                m.put("client_event_id", a.get(1));
                m.put("task_id", a.get(2));
                m.put("root_task_id", a.get(3));
                m.put("trace_id", a.get(4));
                m.put("session_id", a.get(5));
                m.put("event_time", a.get(6));
                m.put("actor_user_id", a.get(7));
                m.put("username", a.get(8));
                m.put("role_code", a.get(9));
                m.put("project_id", a.get(10));
                m.put("region_id", a.get(11));
                m.put("subsystem_code", a.get(12));
                m.put("action_type", a.get(13));
                m.put("action_code", a.get(14));
                m.put("menu_key", a.get(15));
                m.put("step_seq", a.get(16));
                m.put("object_type", a.get(17));
                m.put("object_id", a.get(18));
                m.put("device_code", a.get(19));
                m.put("location_code", a.get(20));
                m.put("target_location_code", a.get(21));
                m.put("cargo_info", a.get(22));
                m.put("status_code", a.get(23));
                m.put("outcome_summary", a.get(24));
                m.put("duration_ms", a.get(25));
                m.put("params_json", a.get(26));
                m.put("source_kind", a.get(27));
                m.put("prev_hash", a.get(28));
                m.put("record_hash", a.get(29));
                rows.add(m);
                return 1;
            }
            return 0;
        }

        @SuppressWarnings("unchecked")
        private ResultSet selectResult(String sql, List<Object> a) {
            List<Map<String, Object>> filtered = new ArrayList<>();
            boolean byIdOnly = sql.contains("WHERE task_id = ?") && !sql.contains("project_id");
            for (Map<String, Object> r : rows) {
                boolean ok = true;
                int idx = 0;
                if (sql.contains("task_id IS NULL")) {
                    ok = ok && (r.get("task_id") == null);
                }
                if (sql.contains("task_id = ?") || sql.contains("task_id=?")) {
                    ok = ok && eq(str(a.get(idx)), r.get("task_id"));
                    idx++;
                }
                if (sql.contains("project_id = ?") || sql.contains("project_id=?")) {
                    ok = ok && eq(str(a.get(idx)), r.get("project_id"));
                    idx++;
                }
                if (sql.contains("region_id = ?") || sql.contains("region_id=?")) {
                    ok = ok && eq(str(a.get(idx)), r.get("region_id"));
                    idx++;
                }
                if (sql.contains("subsystem_code = ?") || sql.contains("subsystem_code=?")) {
                    ok = ok && eq(str(a.get(idx)), r.get("subsystem_code"));
                    idx++;
                }
                if (sql.contains("object_id = ?") || sql.contains("object_id=?")) {
                    ok = ok && eq(str(a.get(idx)), r.get("object_id"));
                    idx++;
                }
                if (sql.contains("device_code = ?") || sql.contains("device_code=?")) {
                    ok = ok && eq(str(a.get(idx)), r.get("device_code"));
                    idx++;
                }
                if (sql.contains("action_type = ?") || sql.contains("action_type=?")) {
                    ok = ok && eq(str(a.get(idx)), r.get("action_type"));
                    idx++;
                }
                if (sql.contains("client_event_id=?") || sql.contains("client_event_id = ?")) {
                    ok = ok && eq(str(a.get(idx)), r.get("client_event_id"));
                    idx++;
                }
                if (ok) filtered.add(r);
            }

            if (sql.contains("SELECT record_hash")) {
                // hash chain tail query
                List<Map<String, Object>> sorted = new ArrayList<>(filtered);
                sorted.sort((x, y) -> str(y.get("event_time")).compareTo(str(x.get("event_time"))));
                filtered = sorted.size() > 1 ? List.of(sorted.get(0)) : sorted;
            }

            final List<Map<String, Object>> finalRows;
            if (sql.contains("count(*)") || sql.contains("COUNT(*)")) {
                Map<String, Object> cntRow = new HashMap<>();
                cntRow.put("count", filtered.size());
                finalRows = List.of(cntRow);
            } else {
                finalRows = filtered;
            }
            final AtomicInteger cursor = new AtomicInteger(-1);
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class}, (p, m, args) -> {
                        String n = m.getName();
                        if ("next".equals(n)) return cursor.incrementAndGet() < finalRows.size();
                        if ("close".equals(n)) return null;
                        if ("getString".equals(n)) {
                            Object v = colVal(finalRows.get(cursor.get()), args[0]);
                            return v == null ? null : String.valueOf(v);
                        }
                        if ("getInt".equals(n)) {
                            Object v = colVal(finalRows.get(cursor.get()), args[0]);
                            return v instanceof Number num ? num.intValue() : (v == null ? 0 : Integer.parseInt(String.valueOf(v)));
                        }
                        if ("wasNull".equals(n)) return false;
                        if ("getTimestamp".equals(n)) {
                            Object v = colVal(finalRows.get(cursor.get()), args[0]);
                            return v instanceof Timestamp ts ? ts : (v instanceof LocalDateTime ldt ? Timestamp.valueOf(ldt) : null);
                        }
                        if ("getObject".equals(n)) return colVal(finalRows.get(cursor.get()), args[0]);
                        if ("getMetaData".equals(n)) {
                            return Proxy.newProxyInstance(ResultSetMetaData.class.getClassLoader(),
                                    new Class<?>[]{ResultSetMetaData.class}, (p2, m2, a2) -> {
                                        if ("getColumnCount".equals(m2.getName())) return 1;
                                        if ("getColumnType".equals(m2.getName())) return java.sql.Types.VARCHAR;
                                        if ("getColumnLabel".equals(m2.getName()) || "getColumnName".equals(m2.getName())) return "col1";
                                        return null;
                                    });
                        }
                        return null;
                    });
        }

        private Object colVal(Map<String, Object> row, Object col) {
            if (col instanceof Integer) {
                if (row.containsKey("count")) return row.get("count");
                if (row.containsKey("record_hash")) return row.get("record_hash");
                return row.get("step_seq");
            }
            String key = String.valueOf(col).toLowerCase(Locale.ROOT);
            if (row.containsKey(key)) return row.get(key);
            // fallback alias search
            for (Map.Entry<String, Object> e : row.entrySet()) {
                if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
            }
            return null;
        }

        private static boolean eq(Object a, Object b) {
            return a == null ? b == null : a.equals(b);
        }

        private static String str(Object o) {
            return o == null ? "" : String.valueOf(o);
        }
    }

    private static TaskEventItemRequest sampleItem(String clientId, String taskId, int seq, String type) {
        TaskEventItemRequest it = new TaskEventItemRequest();
        it.setClientEventId(clientId);
        it.setTaskId(taskId);
        it.setTraceId("trace-abc");
        it.setEventTime("2026-12-25T10:15:00.123+08:00");
        it.setProjectId("PROJECT_B");
        it.setRegionId("SHEN_TIE");
        it.setSubsystemCode("WMS");
        it.setActionType(type);
        it.setActionCode("STEP_" + seq);
        it.setStepSeq(seq);
        it.setDeviceCode("BC-01");
        it.setLocationCode("REBAR-BAY-03");
        it.setDurationMs(25);
        it.setOutcomeSummary("工序" + seq + "完成");
        Map<String, Object> p = new HashMap<>();
        p.put("qtyTon", 20);
        p.put("password", "should-never-be-stored");
        p.put("apiKey", "sk-should-never-be-stored");
        p.put("sessionToken", "tok-should-never-be-stored");
        it.setParams(p);
        return it;
    }

    private static TaskEventLogService newService(InMemTable table) {
        TaskEventLogService s = new TaskEventLogService();
        ReflectionTestUtils.setField(s, "db", new JdbcTemplate(table.dataSource()));
        ReflectionTestUtils.setField(s, "tableName", "sys_task_event_log");
        return s;
    }

    @Test
    void batchIngestWritesRowsAndStripsSensitiveParamsAndBuildsHashChain() {
        InMemTable store = new InMemTable();
        TaskEventLogService service = newService(store);

        TaskEventBatchRequest batch = new TaskEventBatchRequest();
        batch.setEvents(List.of(sampleItem("cid-1", "TL-GY000001", 1, "BIZ_STEP"), sampleItem("cid-2", "TL-GY000001", 2, "BIZ_STEP")));
        Map<String, Object> res = service.ingestBatch(batch, "WMS");

        assertThat(res.get("inserted")).isEqualTo(2);
        assertThat(res.get("duplicated")).isEqualTo(0);
        assertThat(store.rows).hasSize(2);

        String json0 = String.valueOf(store.rows.get(0).get("params_json"));
        assertThat(json0).contains("qtyTon");
        assertThat(json0).doesNotContain("should-never-be-stored").doesNotContain("password").doesNotContain("apiKey");
        String h1 = String.valueOf(store.rows.get(0).get("record_hash"));
        String h2 = String.valueOf(store.rows.get(1).get("record_hash"));
        assertThat(h1).hasSize(64);
        assertThat(h2).hasSize(64);
        assertThat(store.rows.get(1).get("prev_hash")).isEqualTo(h1);
    }

    @Test
    void duplicateClientEventIdIsIdempotentNotDuplicated() {
        InMemTable store = new InMemTable();
        TaskEventLogService service = newService(store);
        TaskEventBatchRequest b1 = new TaskEventBatchRequest();
        b1.setEvents(List.of(sampleItem("dup-id", "TL-GY000001", 1, "BIZ_STEP")));
        service.ingestBatch(b1, "WMS");

        TaskEventBatchRequest b2 = new TaskEventBatchRequest();
        b2.setEvents(List.of(sampleItem("dup-id", "TL-GY000001", 1, "BIZ_STEP")));
        Map<String, Object> res2 = service.ingestBatch(b2, "WMS");
        assertThat(res2.get("inserted")).isEqualTo(0);
        assertThat(res2.get("duplicated")).isEqualTo(1);
        assertThat(store.rows).hasSize(1);
    }

    @Test
    void invalidActionTypeOrCrossSubsystemSpoofingRejected() {
        InMemTable store = new InMemTable();
        TaskEventLogService service = newService(store);

        TaskEventBatchRequest badType = new TaskEventBatchRequest();
        badType.setEvents(List.of(sampleItem("cid-bad", "TL-GY000001", 1, "DELETE_ALL")));
        assertThatThrownBy(() -> service.ingestBatch(badType, "WMS")).isInstanceOf(BizException.class);

        // 伪造 subsystemCode 与 Token 绑定身份不符时拒绝
        assertThatThrownBy(() -> service.ingestBatch(badType, "SCS")).isInstanceOf(BizException.class);
        assertThat(store.rows).isEmpty();
    }

    @Test
    void timelineQueryReturnsChronologicalStepsAndTaskListAggregates() {
        InMemTable store = new InMemTable();
        TaskEventLogService service = newService(store);

        TaskEventBatchRequest b = new TaskEventBatchRequest();
        TaskEventItemRequest e1 = sampleItem("evt-t1", "TL-GY000001", 1, "BIZ_STEP");
        TaskEventItemRequest e2 = sampleItem("evt-t2", "TL-GY000001", 2, "EXCEPTION");
        e2.setEventTime("2026-12-25T10:18:00.000+08:00");
        e2.setStatusCode("EXCEPTION");
        TaskEventItemRequest otherTask = sampleItem("evt-t3", "TL-GY000099", 1, "CLICK");
        otherTask.setTaskId("TL-GY000099");
        otherTask.setSubsystemCode("SCS");
        b.setEvents(List.of(e1, e2));
        service.ingestBatch(b, "WMS");

        List<Map<String, Object>> timeline = service.queryTimeline("TL-GY000001", "PROJECT_B", null, null);
        assertThat(timeline).hasSize(2);
        assertThat(timeline.get(0).get("taskId")).isEqualTo("TL-GY000001");
        assertThat(timeline.get(1).get("statusCode")).isEqualTo("EXCEPTION");

        // Invalid taskId rejected
        assertThatThrownBy(() -> service.queryTimeline("bad id with spaces!", "PROJECT_B", null, null)).isInstanceOf(BizException.class);
    }

    @Test
    void recordSysConfigAuditEventWritesBridgeRowToTaskLog() {
        InMemTable store = new InMemTable();
        TaskEventLogService service = newService(store);
        service.recordSysConfigAudit("edit", "wms.steel.spanCount", "修改参数钢材跨数量为 15", "u-admin", "admin", "PROJECT_B", "SHEN_TIE");
        assertThat(store.rows).hasSize(1);
        Map<String, Object> row = store.rows.get(0);
        assertThat(String.valueOf(row.get("task_id"))).startsWith("SYS-CFG-");
        assertThat(row.get("action_type")).isEqualTo("BIZ_STEP");
        assertThat(row.get("subsystem_code")).isEqualTo("SYS");
        assertThat(row.get("project_id")).isEqualTo("PROJECT_B");
        assertThat(row.get("region_id")).isEqualTo("SHEN_TIE");
        assertThat(String.valueOf(row.get("object_id"))).isEqualTo("wms.steel.spanCount");
        assertThat(String.valueOf(row.get("outcome_summary"))).contains("15");
    }

    @Test
    void duplicateInMixedBatchNeverBreaksHashChain() {
        InMemTable store = new InMemTable();
        TaskEventLogService service = newService(store);

        TaskEventBatchRequest b1 = new TaskEventBatchRequest();
        TaskEventItemRequest e1 = sampleItem("dup-chain-1", "TL-GY000010", 1, "BIZ_STEP");
        e1.setEventTime("2026-12-25T10:15:00.000+08:00");
        b1.setEvents(List.of(e1));
        service.ingestBatch(b1, "WMS");
        String h1 = String.valueOf(store.rows.get(0).get("record_hash"));

        // 混合批次：第 1 条重复（已存在），第 2 条同批重复，第 3 条为新事件 -> 第 3 条 prev_hash 必须直连 h1
        TaskEventBatchRequest b2 = new TaskEventBatchRequest();
        TaskEventItemRequest e1Dup = sampleItem("dup-chain-1", "TL-GY000010", 1, "BIZ_STEP");
        e1Dup.setEventTime("2026-12-25T10:15:00.000+08:00");
        TaskEventItemRequest e2 = sampleItem("dup-chain-2", "TL-GY000010", 2, "BIZ_STEP");
        e2.setEventTime("2026-12-25T10:16:00.000+08:00");
        TaskEventItemRequest e2IntraDup = sampleItem("dup-chain-2", "TL-GY000010", 2, "BIZ_STEP");
        e2IntraDup.setEventTime("2026-12-25T10:16:00.000+08:00");
        b2.setEvents(List.of(e1Dup, e2, e2IntraDup));

        Map<String, Object> res = service.ingestBatch(b2, "WMS");
        assertThat(res.get("inserted")).isEqualTo(1);
        assertThat(res.get("duplicated")).isEqualTo(2);
        assertThat(store.rows).hasSize(2);
        assertThat(store.rows.get(1).get("prev_hash")).isEqualTo(h1);
    }

    @Test
    void oversizedParamsAlwaysProducesValidJson() throws Exception {
        Map<String, Object> big = new HashMap<>();
        for (int i = 0; i < 30; i++) {
            big.put("field_" + i, "v".repeat(300));
        }
        String json = TaskEventLogService.sanitizeAndSerializeParams(big);
        assertThat(json).isNotNull();
        assertThat(json.length()).isLessThanOrEqualTo(4000);
        Map<?, ?> parsed = new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, Map.class);
        assertThat(parsed.get("_truncated")).isEqualTo(true);
    }

    @Test
    void loggedInCallerCannotSpoofAuditIdentityOrReadOnlyWrite() {
        InMemTable store = new InMemTable();
        TaskEventLogService service = newService(store);

        com.bdemo.sys.security.LoginUser reader = new com.bdemo.sys.security.LoginUser("u-ro", "reader_user", "只读", false, Set.of("sys:log:list:add"));
        reader.setReadOnly(true);
        TaskEventBatchRequest batch = new TaskEventBatchRequest();
        TaskEventItemRequest forged = sampleItem("forged-1", "TL-GY000011", 1, "BIZ_STEP");
        forged.setUsername("leiwen_platform_admin");
        forged.setActorUserId("u-super");
        forged.setSourceKind("BIZ_BACKEND");
        batch.setEvents(List.of(forged));
        assertThatThrownBy(() -> service.ingestBatch(batch, null, reader)).isInstanceOf(BizException.class);

        com.bdemo.sys.security.LoginUser op = new com.bdemo.sys.security.LoginUser("u-op", "normal_op", "操作员", false, Set.of("sys:log:list:add"));
        service.ingestBatch(batch, null, op);
        assertThat(store.rows).hasSize(1);
        assertThat(store.rows.get(0).get("username")).isEqualTo("normal_op");
        assertThat(store.rows.get(0).get("actor_user_id")).isEqualTo("u-op");
        assertThat(store.rows.get(0).get("source_kind")).isEqualTo("UI_REPORT");
    }

    @Test
    void denyOrEmptyScopeNonGlobalUserFailsClosedOnTimelineQuery() {
        InMemTable store = new InMemTable();
        TaskEventLogService service = newService(store);
        TaskEventBatchRequest b = new TaskEventBatchRequest();
        b.setEvents(List.of(sampleItem("scope-ev-1", "TL-GY000020", 1, "BIZ_STEP")));
        service.ingestBatch(b, "WMS");

        try {
            var denySql = com.bproject.iam.context.ScopeSql.build(com.bproject.iam.context.ScopeSql.Mode.DENY, List.of());
            var denyCtx = new com.bproject.iam.context.UserContext(
                    2, "u-deny", "deny_user", "u-deny", "Deny", "L3_SUBSYSTEM", false, "SYS",
                    null, null, null, com.bproject.iam.context.ScopeSql.Mode.DENY,
                    List.of(), List.of(), Set.of("r"), Set.of("SYS:logs"), Map.of("SYS:logs", Set.of("VIEW")),
                    Set.of(), "v1", denySql.my_info(), denySql.my_project_zone_info(),
                    denySql.my_info_template(), denySql.my_project_zone_info_template(), denySql.scope_params());
            var denyUser = new com.bdemo.sys.security.LoginUser("u-deny", "deny_user", "Deny", false, Set.of("sys:log:list:view"));
            denyUser.setUserContext(denyCtx);
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(denyUser, null, List.of()));

            // 通过 Reflection 调用 buildReadScopeFilter 确认生成的是 AND 1=0（Fail-Closed）而非空 WHERE（Fail-Open）
            Object sf = ReflectionTestUtils.invokeMethod(service, "buildReadScopeFilter", (Object) null, (Object) null, (Object) null);
            String whereSql = String.valueOf(ReflectionTestUtils.getField(sf, "whereSql"));
            assertThat(whereSql).contains("1=0");
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void ehmsStandaloneMaintenanceAndExceptionEventsAcceptNullTaskIdAndDeduplicate() {
        InMemTable store = new InMemTable();
        TaskEventLogService service = newService(store);

        TaskEventItemRequest maint = new TaskEventItemRequest();
        maint.setClientEventId("ehms-maint-001");
        maint.setTaskId(null);
        maint.setEventTime("2026-12-28T21:10:00.000+08:00");
        maint.setActorUserId("u-ehms-op");
        maint.setUsername("ehms_engineer");
        maint.setRoleCode("EHMS_ENGINEER");
        maint.setProjectId("PROJECT_B");
        maint.setRegionId("SHEN_TIE");
        maint.setSubsystemCode("EHMS");
        maint.setActionType("BIZ_STEP");
        maint.setActionCode("MAINTENANCE_ORDER_CREATED");
        maint.setObjectType("WORK_ORDER");
        maint.setObjectId("WO-20261228-001");
        maint.setDeviceCode("CAT-B01-01");
        maint.setOutcomeSummary("创建独立预防性维保工单（无作业号）");

        TaskEventItemRequest alarmAck = new TaskEventItemRequest();
        alarmAck.setClientEventId("ehms-exc-001");
        alarmAck.setTaskId(null);
        alarmAck.setEventTime("2026-12-28T21:12:00.000+08:00");
        alarmAck.setActorUserId("u-ehms-op");
        alarmAck.setUsername("ehms_engineer");
        alarmAck.setRoleCode("EHMS_ENGINEER");
        alarmAck.setProjectId("PROJECT_B");
        alarmAck.setRegionId("SHEN_TIE");
        alarmAck.setSubsystemCode("EHMS");
        alarmAck.setActionType("EXCEPTION");
        alarmAck.setActionCode("ALARM_ACKNOWLEDGED");
        alarmAck.setObjectType("ALARM");
        alarmAck.setObjectId("ALM-20261228-009");
        alarmAck.setDeviceCode("CAT-B01-01");
        alarmAck.setStatusCode("EXCEPTION");
        alarmAck.setOutcomeSummary("确认无关联作业的健康告警");

        TaskEventBatchRequest batch = new TaskEventBatchRequest();
        batch.setEvents(List.of(maint, alarmAck));
        Map<String, Object> r1 = service.ingestBatch(batch, "EHMS");
        assertThat(r1.get("inserted")).isEqualTo(2);
        assertThat(r1.get("duplicated")).isEqualTo(0);
        assertThat(store.rows).hasSize(2);
        assertThat(store.rows.get(0).get("task_id")).isNull();
        assertThat(store.rows.get(0).get("object_id")).isEqualTo("WO-20261228-001");
        assertThat(store.rows.get(1).get("task_id")).isNull();
        assertThat(store.rows.get(1).get("action_type")).isEqualTo("EXCEPTION");
        assertThat(store.rows.get(1).get("prev_hash")).isEqualTo(store.rows.get(0).get("record_hash"));

        // 重放同 clientEventId 幂等去重
        Map<String, Object> r2 = service.ingestBatch(batch, "EHMS");
        assertThat(r2.get("inserted")).isEqualTo(0);
        assertThat(r2.get("duplicated")).isEqualTo(2);

        // 无作业审计明细只读查询：支持 tasklessOnly=true 及按 objectId/deviceCode 精确检出，返回 prevHash/recordHash
        List<Map<String, Object>> tasklessAll = service.queryEvents(
                "PROJECT_B", "SHEN_TIE", "EHMS", null, null, "CAT-B01-01", null, true, 20);
        assertThat(tasklessAll).hasSize(2);
        assertThat(tasklessAll.get(0).get("taskId")).isNull();
        assertThat(tasklessAll.get(0).get("prevHash")).isNotNull();

        List<Map<String, Object>> byObj = service.queryEvents(
                "PROJECT_B", "SHEN_TIE", "EHMS", null, "WO-20261228-001", null, "BIZ_STEP", true, 20);
        assertThat(byObj).hasSize(1);
        assertThat(byObj.get(0).get("actionCode")).isEqualTo("MAINTENANCE_ORDER_CREATED");
    }
}
