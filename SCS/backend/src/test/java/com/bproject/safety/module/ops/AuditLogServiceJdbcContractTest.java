package com.bproject.safety.module.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bproject.safety.module.ops.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * server 模式 JDBC 契约测试：不依赖外部数据库，模拟真实 PostgreSQL/openGauss jsonb 往返
 * （键序重排、冒号后带空格）和 advisory lock + INSERT 事务，验证：
 * 1) site_id 以 NULL 写入（不因 safety.site 未预置行触发外键失败）；
 * 2) jsonb 重排后哈希链重算仍然完整一致，不会被误判为篡改；
 * 3) 查询 SQL 带回 previous_hash / event_hash，RowMapper 正确回填；
 * 4) detail 被篡改时能准确定位 firstBrokenId。
 */
@DisplayName("审计日志 server 模式 JDBC 与 jsonb 哈希链契约")
class AuditLogServiceJdbcContractTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class FakeDb {
        final List<Map<String, Object>> rows = new ArrayList<>();
        final List<String> executedSql = new ArrayList<>();
        boolean insertHadNullSiteId = true;
    }

    private record Harness(AuditLogService service, FakeDb db) {}

    private Harness harness() throws Exception {
        FakeDb fake = new FakeDb();
        // Seed a PSMS task row from PsmsPilotStore (different chain format, previous_hash NULL)
        Map<String, Object> psmsRow = new LinkedHashMap<>();
        psmsRow.put("id", "11111111-1111-1111-1111-111111111111");
        psmsRow.put("occurred_at", Timestamp.from(Instant.parse("2026-12-25T01:00:00Z")));
        psmsRow.put("actor_type", "SERVICE");
        psmsRow.put("actor_id", "psms-pilot");
        psmsRow.put("action_code", "PERMIT_ISSUED");
        psmsRow.put("entity_type", "PSMS_SIMULATION_TASK");
        psmsRow.put("entity_id", "TASK-1");
        psmsRow.put("request_id", "req-psms");
        psmsRow.put("trace_id", null);
        psmsRow.put("detail_text", "{\"event_seq\": 1, \"event_type\": \"PERMIT_ISSUED\"}");
        psmsRow.put("previous_hash", null);
        psmsRow.put("event_hash", "psms-detail-sha256");
        fake.rows.add(psmsRow);

        Connection conn = mock(Connection.class);
        DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            PreparedStatement ps = mock(PreparedStatement.class);
            Map<Integer, Object> params = new LinkedHashMap<>();
            org.mockito.Mockito.doAnswer(a -> { params.put(a.getArgument(0), a.getArgument(1)); return null; })
                    .when(ps).setString(any(Integer.class), anyString());
            org.mockito.Mockito.doAnswer(a -> { params.put(a.getArgument(0), a.getArgument(1)); return null; })
                    .when(ps).setTimestamp(any(Integer.class), any(Timestamp.class));

            if (sql.contains("clock_timestamp()")) {
                when(ps.executeQuery()).thenAnswer(a -> {
                    ResultSet rs = mock(ResultSet.class);
                    final boolean[] done = {false};
                    when(rs.next()).thenAnswer(x -> { if (done[0]) return false; done[0] = true; return true; });
                    when(rs.getTimestamp(1)).thenAnswer(x -> new Timestamp(System.currentTimeMillis()));
                    return rs;
                });
            } else if (sql.contains("pg_advisory_xact_lock")) {
                fake.executedSql.add("LOCK");
                when(ps.execute()).thenReturn(true);
            } else if (sql.startsWith("SELECT event_hash")) {
                when(ps.executeQuery()).thenAnswer(a -> {
                    String chain = (String) params.get(1);
                    List<Map<String, Object>> matched = fake.rows.stream()
                            .filter(r -> isChain(r, chain))
                            .toList();
                    // SQL 为 ORDER BY occurred_at DESC, chain_seq DESC, audit_event_id DESC LIMIT 1，返回最新尾部行
                    List<Map<String, Object>> tail = matched.isEmpty()
                            ? List.of()
                            : List.of(matched.get(matched.size() - 1));
                    return resultSet(tail);
                });
            } else if (sql.startsWith("INSERT INTO")) {
                when(ps.executeUpdate()).thenAnswer(a -> {
                    // Column order in INSERT: (audit_event_id, site_id, actor_type, actor_id, actor_role,
                    // action_code, entity_type, entity_id, request_id, trace_id, previous_hash, event_hash, detail, occurred_at)
                    // site_id is literal NULL in SQL, so parameters 1..13 map to non-site_id columns.
                    assertThat(sql).contains("site_id");
                    assertThat(sql).contains("VALUES (CAST(? AS uuid), NULL,");
                    fake.insertHadNullSiteId = true;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", (String) params.get(1));
                    row.put("occurred_at", params.get(13));
                    row.put("actor_type", (String) params.get(2));
                    row.put("actor_id", (String) params.get(3));
                    row.put("actor_role", (String) params.get(4));
                    row.put("action_code", (String) params.get(5));
                    row.put("entity_type", (String) params.get(6));
                    row.put("entity_id", (String) params.get(7));
                    row.put("request_id", (String) params.get(8));
                    row.put("trace_id", (String) params.get(9));
                    row.put("previous_hash", (String) params.get(10));
                    row.put("event_hash", (String) params.get(11));
                    // Simulate PostgreSQL jsonb::text: reorder keys and add spaces after colons!
                    row.put("detail_text", toPgJsonbText((String) params.get(12)));
                    fake.rows.add(row);
                    return 1;
                });
            }
            return ps;
        });

        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.query(anyString(), ArgumentMatchers.<MapSqlParameterSource>any(), ArgumentMatchers.<RowMapper<Object>>any()))
                .thenAnswer(inv -> {
                    String sql = inv.getArgument(0, String.class);
                    MapSqlParameterSource params = inv.getArgument(1, MapSqlParameterSource.class);
                    @SuppressWarnings("unchecked")
                    RowMapper<Object> mapper = (RowMapper<Object>) inv.getArgument(2);
                    assertThat(sql).contains("audit_chain");
                    List<Map<String, Object>> filtered = fake.rows.stream()
                            .filter(r -> isChain(r, (String) params.getValue("chain")))
                            .toList();
                    List<Object> out = new ArrayList<>();
                    for (int i = 0; i < filtered.size(); i++) {
                        out.add(mapper.mapRow(resultSetRow(filtered.get(i)), i));
                    }
                    return out;
                });

        AuditLogService service = new AuditLogService(JSON, jdbc, ds, "server");
        return new Harness(service, fake);
    }

    private static boolean isChain(Map<String, Object> row, String chain) {
        try {
            return chain != null && chain.equals(JSON.readTree((String) row.get("detail_text")).path("audit_chain").asText(null));
        } catch (Exception e) {
            return false;
        }
    }

    private static String toPgJsonbText(String json) throws Exception {
        var node = JSON.readTree(json);
        Map<String, Object> reversed = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        for (int i = names.size() - 1; i >= 0; i--) {
            String k = names.get(i);
            reversed.put(k, JSON.convertValue(node.get(k), Object.class));
        }
        // Jackson default serializer prints no spaces; Postgres jsonb prints ": " and ", "
        String compact = JSON.writeValueAsString(reversed);
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (var e : reversed.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(JSON.writeValueAsString(e.getKey())).append(": ").append(JSON.writeValueAsString(e.getValue()));
        }
        return sb.append("}").toString();
    }

    private static ResultSet resultSet(List<Map<String, Object>> rows) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        final int[] idx = {-1};
        when(rs.next()).thenAnswer(a -> ++idx[0] < rows.size());
        when(rs.getString(1)).thenAnswer(a -> (String) rows.get(idx[0]).get("event_hash"));
        return rs;
    }

    private static ResultSet resultSetRow(Map<String, Object> row) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString(anyString())).thenAnswer(a -> {
            Object v = row.get(a.getArgument(0));
            return v == null ? null : v.toString();
        });
        when(rs.getTimestamp(anyString())).thenAnswer(a -> (Timestamp) row.get(a.getArgument(0)));
        return rs;
    }

    @Test
    @DisplayName("jsonb 键序重排与空格格式化后哈希链仍然完整，且 site_id 写 NULL、PSMS 行不混链")
    void jsonbRoundTripKeepsHashChainIntact() throws Exception {
        Harness h = harness();
        h.service().appendBusinessAudit("USER", "zhangsan", "OPERATOR", "CONFIRM", "ALERT", "ALM-100", "CRANE-01", "req-1", "t-1",
                Map.of("summary", "确认告警", "z_extra", "last"));
        h.service().appendBusinessAudit("USER", "lisi", "OPERATOR", "CLOSE", "ALERT", "ALM-100", "CRANE-01", "req-2", "t-2",
                Map.of("summary", "关闭告警", "a_extra", "first"));

        assertThat(h.db().insertHadNullSiteId).isTrue();
        assertThat(h.db().executedSql).contains("LOCK");
        assertThat(h.db().rows).hasSize(3); // 1 PSMS row + 2 business rows

        var report = h.service().verifyIntegrity();
        assertThat(report.valid()).as(report.detail()).isTrue();
        assertThat(report.checkedCount()).isEqualTo(2);

        var query = h.service().query(null, "ALM-100", null, "BUSINESS", null, null, 1, 20);
        assertThat(query.total()).isEqualTo(2);
        assertThat(query.list()).allSatisfy(r -> {
            assertThat(r.eventHash()).isNotBlank();
            assertThat(r.previousHash()).isNotBlank();
            assertThat(r.deviceCode()).isEqualTo("CRANE-01");
        });
        assertThat(query.list()).noneMatch(r -> "PSMS_SIMULATION_TASK".equals(r.entityType()));
    }

    @Test
    @DisplayName("P3-2 JDBC jsonb 往返：既有无 task_id 存量行与新增含 task_id 行共存时，全链核验与按 taskId 核验均通过")
    void jsonbRoundTripWithLegacyAndTaskIdRowsSupportsPerTaskIntegrity() throws Exception {
        Harness h = harness();
        // 存量行（无 task_id）
        h.service().appendBusinessAudit("USER", "legacy-user", "ADMIN", "UPDATE", "FENCE", "FENCE-1",
                null, "req-0", "t-0", Map.of("summary", "历史存量审计"));
        // 新增含 task_id 告警处置行
        h.service().appendBusinessAudit("USER", "zhangsan", "BUSINESS_USER", "CONFIRM", "ALERT", "ALM-20261229-001",
                null, "req-1", "t-1", Map.of("summary", "POST /api/v1/alerts/ALM-20261229-001/confirm（成功）",
                        "task_id", "TASK-SCS-JOINT-20261229A"));
        h.service().appendBusinessAudit("USER", "lisi", "BUSINESS_USER", "REVIEW", "ALERT", "ALM-20261229-001",
                null, "req-2", "t-2", Map.of("summary", "POST /api/v1/alerts/ALM-20261229-001/review（成功）",
                        "task_id", "TASK-SCS-JOINT-20261229A"));

        // 模拟前驱锚点查询 queryForList（按 :hashes 集合精确筛选）
        NamedParameterJdbcTemplate jdbcMock = (NamedParameterJdbcTemplate)
                org.springframework.test.util.ReflectionTestUtils.getField(h.service(), "jdbc");
        when(jdbcMock.queryForList(anyString(), ArgumentMatchers.<MapSqlParameterSource>any(), eq(String.class)))
                .thenAnswer(inv -> {
                    MapSqlParameterSource p = inv.getArgument(1, MapSqlParameterSource.class);
                    @SuppressWarnings("unchecked")
                    java.util.Collection<String> hashes = (java.util.Collection<String>) p.getValue("hashes");
                    return h.db().rows.stream()
                            .filter(r -> isChain(r, "SCS_BIZ_V1"))
                            .map(r -> (String) r.get("event_hash"))
                            .filter(eh -> hashes != null && hashes.contains(eh))
                            .toList();
                });

        var full = h.service().verifyIntegrity();
        assertThat(full.valid()).as(full.detail()).isTrue();
        assertThat(full.checkedCount()).isEqualTo(3);

        var byTask = h.service().verifyIntegrity("TASK-SCS-JOINT-20261229A");
        assertThat(byTask.valid()).as(byTask.detail()).isTrue();
        assertThat(byTask.checkedCount()).isEqualTo(2);
        assertThat(byTask.taskId()).isEqualTo("TASK-SCS-JOINT-20261229A");

        var otherTask = h.service().verifyIntegrity("TASK-SCS-JOINT-20261229B");
        assertThat(otherTask.valid()).isTrue();
        assertThat(otherTask.checkedCount()).isZero();
    }

    @Test
    @DisplayName("篡改 jsonb 中任一业务字段（如 summary）会被完整性核验检出")
    void tamperedJsonbDetailDetected() throws Exception {
        Harness h = harness();
        h.service().appendBusinessAudit("USER", "wangwu", "OPERATOR", "PUBLISH", "FENCE", "FENCE-9", null, "req-a", null,
                Map.of("summary", "发布围栏"));
        String original = (String) h.db().rows.get(1).get("detail_text");
        h.db().rows.get(1).put("detail_text", original.replace("发布围栏", "篡改后的摘要"));

        var report = h.service().verifyIntegrity();
        assertThat(report.valid()).isFalse();
        assertThat(report.firstBrokenId()).isEqualTo(h.db().rows.get(1).get("id"));
        assertThat(report.detail()).contains("篡改");
    }

    @Test
    @DisplayName("P1-03 核验触及 maxChainRows 上限时显式返回 truncated=true，绝不静默伪报全链完整")
    void verifyIntegrityReportsTruncatedWhenExceedingMaxChainRows() throws Exception {
        Harness h = harness();
        h.service().appendBusinessAudit("USER", "u1", "OPERATOR", "CONFIRM", "ALERT", "ALM-1", null, "r1", null, Map.of("summary", "s1"));
        h.service().appendBusinessAudit("USER", "u2", "OPERATOR", "CONFIRM", "ALERT", "ALM-2", null, "r2", null, Map.of("summary", "s2"));
        h.service().appendBusinessAudit("USER", "u3", "OPERATOR", "CONFIRM", "ALERT", "ALM-3", null, "r3", null, Map.of("summary", "s3"));

        org.springframework.test.util.ReflectionTestUtils.setField(h.service(), "maxChainRows", 2);
        var report = h.service().verifyIntegrity();
        assertThat(report.valid()).isTrue();
        assertThat(report.checkedCount()).isEqualTo(2);
        assertThat(report.truncated()).isTrue();
        assertThat(report.detail()).contains("截断");
    }

    @Test
    @DisplayName("P1-R1 loadRecentDedupKeys 将租户 scope 下推到 SQL WHERE（在 ORDER BY/LIMIT 之前）并对 DENY 短路返空")
    void loadRecentDedupKeysPushesTenantScopeToSqlAndShortCircuitsDeny() throws Exception {
        List<Map<String, Object>> tableRows = new ArrayList<>();
        // 租户 C 写入 1 批较早记录
        Map<String, Object> rowC = new LinkedHashMap<>();
        rowC.put("id", "c-batch-1");
        rowC.put("occurred_at", Timestamp.from(Instant.parse("2026-12-25T01:00:00Z")));
        rowC.put("actor_type", "SERVICE");
        rowC.put("actor_id", "edge-c");
        rowC.put("action_code", "EDGE_REPLAY_RECONCILE");
        rowC.put("entity_type", "EDGE_REPLAY_BATCH");
        rowC.put("entity_id", "B-C-1");
        rowC.put("request_id", "B-C-1");
        rowC.put("trace_id", null);
        rowC.put("detail_text", "{\"audit_chain\":\"SCS_BIZ_V1\",\"project_id\":\"PROJECT_C\",\"region_id\":\"SITE_C1\",\"acceptedDedupKeys\":[\"key-tenant-c-001\"]}");
        rowC.put("previous_hash", "0");
        rowC.put("event_hash", "hc1");
        tableRows.add(rowC);

        // 邻租户 B 在之后写入 250 批（超过 maxBatches=200）
        for (int i = 1; i <= 250; i++) {
            Map<String, Object> rowB = new LinkedHashMap<>();
            rowB.put("id", "b-batch-" + i);
            rowB.put("occurred_at", Timestamp.from(Instant.parse("2026-12-25T02:00:00Z").plusSeconds(i)));
            rowB.put("actor_type", "SERVICE");
            rowB.put("actor_id", "edge-b");
            rowB.put("action_code", "EDGE_REPLAY_RECONCILE");
            rowB.put("entity_type", "EDGE_REPLAY_BATCH");
            rowB.put("entity_id", "B-B-" + i);
            rowB.put("request_id", "B-B-" + i);
            rowB.put("trace_id", null);
            rowB.put("detail_text", "{\"audit_chain\":\"SCS_BIZ_V1\",\"project_id\":\"PROJECT_B\",\"region_id\":\"SHEN_TIE\",\"acceptedDedupKeys\":[\"key-tenant-b-" + i + "\"]}");
            rowB.put("previous_hash", "0");
            rowB.put("event_hash", "hb" + i);
            tableRows.add(rowB);
        }

        List<String> capturedSql = new ArrayList<>();
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.query(anyString(), ArgumentMatchers.<MapSqlParameterSource>any(), ArgumentMatchers.<RowMapper<Object>>any()))
                .thenAnswer(inv -> {
                    String sql = inv.getArgument(0, String.class);
                    MapSqlParameterSource params = inv.getArgument(1, MapSqlParameterSource.class);
                    @SuppressWarnings("unchecked")
                    RowMapper<Object> mapper = (RowMapper<Object>) inv.getArgument(2);
                    capturedSql.add(sql);
                    String sp0 = params.hasValue("sp_0") ? (String) params.getValue("sp_0") : null;
                    String sr0 = params.hasValue("sr_0") ? (String) params.getValue("sr_0") : null;
                    int maxRows = (Integer) params.getValue("maxRows");
                    // 模拟数据库先执行 WHERE 租户下推，再按 occurred_at DESC LIMIT :maxRows
                    List<Map<String, Object>> filtered = tableRows.stream()
                            .filter(r -> {
                                if (sp0 == null) return true;
                                try {
                                    var node = JSON.readTree((String) r.get("detail_text"));
                                    return sp0.equals(node.path("project_id").asText())
                                            && sr0.equals(node.path("region_id").asText());
                                } catch (Exception e) {
                                    return false;
                                }
                            })
                            .sorted((a, b) -> ((Timestamp) b.get("occurred_at")).compareTo((Timestamp) a.get("occurred_at")))
                            .limit(maxRows)
                            .toList();
                    List<Object> out = new ArrayList<>();
                    for (int i = 0; i < filtered.size(); i++) {
                        out.add(mapper.mapRow(resultSetRow(filtered.get(i)), i));
                    }
                    return out;
                });

        AuditLogService service = new AuditLogService(JSON, jdbc, mock(DataSource.class), "server");
        try {
            // 1) 租户 C 恢复去重键：SQL 必须包含下推条件（在 ORDER BY/LIMIT 之前），且不被租户 B 250 批挤空
            var scopeC = new com.bproject.iam.context.ScopeTriple("PROJECT_C", "SITE_C1", "SCS");
            var fC = com.bproject.iam.context.ScopeSql.build(com.bproject.iam.context.ScopeSql.Mode.SCOPED, List.of(scopeC));
            var ctxC = new com.bproject.iam.context.UserContext(
                    2, "u-c", "u-c", "u-c", "u-c", "L4_OPERATOR", false, "SCS",
                    "PROJECT_C", "SITE_C1", "SCS", com.bproject.iam.context.ScopeSql.Mode.SCOPED,
                    List.of(scopeC), List.of(scopeC), java.util.Set.of("OPERATOR"), java.util.Set.of(),
                    Map.of("SCS:operations", java.util.Set.of("VIEW")), java.util.Set.of(), "v1",
                    fC.my_info(), fC.my_project_zone_info(), fC.my_info_template(), fC.my_project_zone_info_template(), fC.scope_params());
            var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/v1/edge/reconcile/batches");
            com.bproject.safety.config.ScsCentralScope.bind(req, ctxC);
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(req));

            var keysC = service.loadRecentDedupKeys("EDGE_REPLAY_RECONCILE", "EDGE_EVENT_ACCEPTED", null, 200);
            assertThat(keysC).containsExactly("key-tenant-c-001");
            assertThat(capturedSql).hasSize(1);
            String sql = capturedSql.get(0);
            assertThat(sql).contains("detail ->> 'project_id' = :sp_0 AND detail ->> 'region_id' = :sr_0");
            assertThat(sql.indexOf(":sp_0")).isLessThan(sql.indexOf("ORDER BY occurred_at DESC LIMIT :maxRows"));

            // 2) DENY 上下文：直接短路返空集，不执行任何 SQL 查询
            var fDeny = com.bproject.iam.context.ScopeSql.build(com.bproject.iam.context.ScopeSql.Mode.DENY, List.of());
            var ctxDeny = new com.bproject.iam.context.UserContext(
                    2, "u-deny", "u-deny", "u-deny", "u-deny", "L4_OPERATOR", false, "SCS",
                    null, null, "SCS", com.bproject.iam.context.ScopeSql.Mode.DENY,
                    List.of(), List.of(), java.util.Set.of("OPERATOR"), java.util.Set.of(),
                    Map.of(), java.util.Set.of(), "v1",
                    fDeny.my_info(), fDeny.my_project_zone_info(), fDeny.my_info_template(), fDeny.my_project_zone_info_template(), fDeny.scope_params());
            com.bproject.safety.config.ScsCentralScope.bind(req, ctxDeny);
            var keysDeny = service.loadRecentDedupKeys("EDGE_REPLAY_RECONCILE", "EDGE_EVENT_ACCEPTED", null, 200);
            assertThat(keysDeny).isEmpty();
            assertThat(capturedSql).hasSize(1);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }
}
