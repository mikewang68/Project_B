package com.bdemo.sys.config;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.config.domain.SysConfigItem;
import com.bdemo.sys.config.mapper.ConfigMapper;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SYS 五大业务系统统一参数配置 MVP（V23）测试：
 * 用基于 JDK 动态代理的内存 DataSource 驱动真实的 Spring JdbcTemplate，不依赖任何外部数据库。
 */
class SysParamMvpV23Test {

    private static List<Map<String, Object>> rowsOfInMemory(InMemoryHolder h) {
        return h.rows;
    }

    private static class InMemoryHolder {
        final List<Map<String, Object>> rows = new ArrayList<>();

        void addRow(String id, String key, String value, String type, String group, String opts,
                    String scope, String p, String r, String s, LocalDateTime updatedAt) {
            Map<String, Object> m = new HashMap<>();
            m.put("id", id);
            m.put("config_key", key);
            m.put("config_name", key);
            m.put("config_value", value);
            m.put("config_type", type);
            m.put("config_group", group);
            m.put("options_json", opts);
            m.put("unit", null);
            m.put("remark", null);
            m.put("sort_order", rows.size() + 10);
            m.put("editable", 1);
            m.put("scope_kind", scope);
            m.put("project_id", p);
            m.put("region_id", r);
            m.put("subsystem_code", s);
            m.put("updated_at", Timestamp.valueOf(updatedAt));
            rows.add(m);
        }
    }

    private static ResultSet rowResultSet(List<Map<String, Object>> list) {
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, (p, m, a) -> {
                    int col = a != null && a.length > 0 ? ((Integer) a[0]) : 0;
                    Map<String, Object> cur = list.isEmpty() ? Map.of() : list.get(0);
                    Object v = col >= 0 ? new ArrayList<>(cur.values()).get(Math.min(col, cur.size() - 1)) : null;
                    if (m.getName().equals("next")) {
                        return false;
                    }
                    if (m.getName().equals("getString")) return v == null ? null : String.valueOf(v);
                    if (m.getName().equals("getInt")) return v instanceof Number ? ((Number) v).intValue() : 0;
                    if (m.getName().equals("getTimestamp")) return v instanceof Timestamp ? v : null;
                    return null;
                });
    }

    private static JdbcTemplate buildMockJdbc(InMemoryHolder h) {
        JdbcTemplate db = org.mockito.Mockito.mock(JdbcTemplate.class);

        org.mockito.stubbing.Answer<Object> queryListAnswer = inv -> {
            String sql = inv.getArgument(0);
            RowMapper<?> mapper = null;
            List<Object> args = new ArrayList<>();
            for (int i = 1; i < inv.getArguments().length; i++) {
                Object arg = inv.getArgument(i);
                if (arg instanceof RowMapper<?> rm) mapper = rm;
                else if (arg instanceof Object[] arr) args.addAll(List.of(arr));
                else args.add(arg);
            }
            List<Map<String, Object>> matched = matchSql(sql, args, h.rows);
            if (sql.contains("max(sort_order)")) {
                return inv.getMethod().getReturnType() == List.class ? List.of(20) : Integer.valueOf(20);
            }
            List<Object> mapped = new ArrayList<>();
            for (int i = 0; i < matched.size(); i++) {
                if (mapper != null) mapped.add(mapper.mapRow(fakeRsForRow(matched.get(i)), i));
            }
            if (inv.getMethod().getReturnType() != List.class) {
                return mapped.isEmpty() ? null : mapped.get(0);
            }
            return mapped;
        };

        org.mockito.Mockito.doAnswer(queryListAnswer).when(db).query(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(Object[].class),
                org.mockito.ArgumentMatchers.<RowMapper<Object>>any());
        org.mockito.Mockito.doAnswer(queryListAnswer).when(db).query(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(),
                org.mockito.ArgumentMatchers.any(Object[].class));

        org.mockito.stubbing.Answer<Object> scalarAnswer = inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("max(sort_order)")) return Integer.valueOf(20);
            Object[] a = inv.getArguments();
            List<Object> vals = new ArrayList<>();
            for (int i = 1; i < a.length; i++) {
                Object x = a[i];
                if (x instanceof Class<?>) continue;
                if (x instanceof Object[] arr) vals.addAll(List.of(arr));
                else vals.add(x);
            }
            return Integer.valueOf(matchSql(sql, vals, h.rows).size());
        };
        org.mockito.Mockito.doAnswer(scalarAnswer).when(db).queryForObject(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(Integer.class),
                org.mockito.ArgumentMatchers.any(Object[].class));
        org.mockito.Mockito.doAnswer(scalarAnswer).when(db).queryForObject(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(Integer.class));

        org.mockito.Mockito.doAnswer(inv -> {
            String sql = inv.getArgument(0);
            List<Object> vals = new ArrayList<>();
            for (int i = 1; i < inv.getArguments().length; i++) {
                Object x = inv.getArgument(i);
                if (x instanceof Object[] arr) vals.addAll(List.of(arr));
                else vals.add(x);
            }
            if (sql.startsWith("INSERT INTO sys_config")) {
                int n = vals.size();
                Object tsObj = vals.get(n - 1);
                LocalDateTime ldt = tsObj instanceof Timestamp ts ? ts.toLocalDateTime() : LocalDateTime.now();
                h.addRow(strOf(vals.get(0)), strOf(vals.get(1)), strOf(vals.get(3)), strOf(vals.get(4)), strOf(vals.get(5)),
                        vals.get(6) == null ? null : strOf(vals.get(6)),
                        strOf(vals.get(n - 3)),
                        vals.get(n - 6) == null || strOf(vals.get(n - 6)).isEmpty() ? null : strOf(vals.get(n - 6)),
                        vals.get(n - 5) == null || strOf(vals.get(n - 5)).isEmpty() ? null : strOf(vals.get(n - 5)),
                        vals.get(n - 4) == null || strOf(vals.get(n - 4)).isEmpty() ? null : strOf(vals.get(n - 4)),
                        ldt);
                h.rows.get(h.rows.size() - 1).put("sort_order", vals.get(9));
            } else if (sql.startsWith("UPDATE sys_config")) {
                String val = strOf(vals.get(0));
                String id = strOf(vals.get(vals.size() - 1));
                for (Map<String, Object> m : h.rows) {
                    if (id.equals(m.get("id"))) m.put("config_value", val);
                }
            }
            return 1;
        }).when(db).update(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(Object[].class));

        org.mockito.Mockito.doAnswer(inv -> {
            String sqlStr = inv.getArgument(0, String.class);
            List<Object> vals = new ArrayList<>();
            for (int i = 1; i < inv.getArguments().length; i++) {
                Object x = inv.getArgument(i);
                if (x instanceof Object[] arr) vals.addAll(List.of(arr));
                else vals.add(x);
            }
            if (sqlStr.contains("WHERE id=?")) {
                String tid = strOf(vals.get(0));
                List<Map<String, Object>> out = new ArrayList<>();
                for (Map<String, Object> row : h.rows) {
                    if (tid.equals(String.valueOf(row.get("id")))) {
                        Map<String, Object> copy = new HashMap<>(row);
                        out.add(copy);
                    }
                }
                return out;
            }
            if (sqlStr.contains("COALESCE(project_id,'')")) {
                String key = strOf(vals.get(0)), scope = strOf(vals.get(1));
                String p = strOf(vals.get(2)), r = strOf(vals.get(3)), s = strOf(vals.get(4));
                List<Map<String, Object>> out = new ArrayList<>();
                for (Map<String, Object> m : h.rows) {
                    if (key.equals(m.get("config_key")) && scope.equals(m.get("scope_kind"))
                            && p.equals(strOf(m.get("project_id"))) && r.equals(strOf(m.get("region_id")))
                            && s.equals(strOf(m.get("subsystem_code")))) {
                        out.add(new HashMap<>(m));
                    }
                }
                return out;
            }
            return matchSql(sqlStr, vals, h.rows);
        }).when(db).queryForList(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(Object[].class));
        return db;
    }

    private static String strOf(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static List<Map<String, Object>> matchSql(String sql, List<Object> args, List<Map<String, Object>> allRows) {
        boolean isGlobal = sql.contains("scope_kind IN ('GLOBAL','LEGACY')");
        String scopeKind = null, proj = null, reg = null, sub = null;
        int idx = 0;
        if (!isGlobal && sql.contains("scope_kind=?")) {
            scopeKind = strOf(args.get(idx++));
            if (sql.contains(" AND project_id=?")) proj = strOf(args.get(idx++));
            if (sql.contains(" AND region_id=?")) reg = strOf(args.get(idx++));
            if (sql.contains(" AND subsystem_code=?")) sub = strOf(args.get(idx++));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : allRows) {
            String ms = strOf(m.get("scope_kind"));
            if (isGlobal) {
                if (!"GLOBAL".equals(ms) && !"LEGACY".equals(ms)) continue;
            } else {
                if (!scopeKind.equals(ms)) continue;
                if (proj != null && !proj.equals(m.get("project_id"))) continue;
                if (reg != null && !reg.equals(m.get("region_id"))) continue;
                if (sub != null && !sub.equals(m.get("subsystem_code"))) continue;
            }
            out.add(m);
        }
        return out;
    }

    private static ResultSet fakeRsForRow(Map<String, Object> row) {
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, (p, m, a) -> {
                    String method = m.getName();
                    String col = a != null && a.length > 0 ? String.valueOf(a[0]).toLowerCase(Locale.ROOT) : "";
                    if ("getString".equals(method)) {
                        Object v = row.get(col);
                        return v == null ? null : String.valueOf(v);
                    }
                    if ("getInt".equals(method)) {
                        Object v = row.get(col);
                        return v == null ? 0 : ((Number) v).intValue();
                    }
                    if ("getTimestamp".equals(method)) {
                        return row.get(col);
                    }
                    return null;
                });
    }

    private static ConfigMapper mapperFor(InMemoryHolder store) {
        return (ConfigMapper) Proxy.newProxyInstance(
                ConfigMapper.class.getClassLoader(), new Class<?>[]{ConfigMapper.class},
                (proxy, method, mArgs) -> {
                    if ("selectByKey".equals(method.getName())) {
                        String key = String.valueOf(mArgs[0]);
                        for (Map<String, Object> m : store.rows) {
                            if (key.equals(m.get("config_key")) && "GLOBAL".equals(m.get("scope_kind"))) return rowFromMap(m);
                        }
                        return null;
                    }
                    if ("selectAll".equals(method.getName())) {
                        List<SysConfigItem> list = new ArrayList<>();
                        for (Map<String, Object> m : store.rows) {
                            if ("GLOBAL".equals(m.get("scope_kind")) || "LEGACY".equals(m.get("scope_kind"))) list.add(rowFromMap(m));
                        }
                        return list;
                    }
                    return 0;
                });
    }

    private static SysConfigItem rowFromMap(Map<String, Object> m) {
        SysConfigItem c = new SysConfigItem();
        c.setId(String.valueOf(m.get("id")));
        c.setGroup(String.valueOf(m.get("config_group")));
        c.setLabel(String.valueOf(m.get("config_name")));
        c.setKey(String.valueOf(m.get("config_key")));
        c.setValue(String.valueOf(m.get("config_value")));
        c.setType(String.valueOf(m.get("config_type")));
        c.setScopeKind(String.valueOf(m.get("scope_kind")));
        c.setProjectId(m.get("project_id") == null ? null : String.valueOf(m.get("project_id")));
        c.setRegionId(m.get("region_id") == null ? null : String.valueOf(m.get("region_id")));
        c.setSubsystemCode(m.get("subsystem_code") == null ? null : String.valueOf(m.get("subsystem_code")));
        c.setEditable(1);
        if (m.get("updated_at") instanceof Timestamp ts) c.setUpdatedAt(ts.toLocalDateTime());
        return c;
    }

    private static ConfigService buildService(InMemoryHolder store) {
        ConfigService s = new ConfigService(mapperFor(store));
        ReflectionTestUtils.setField(s, "db", buildMockJdbc(store));
        return s;
    }

    @Test
    @SuppressWarnings("unchecked")
    void projectOverridesAreIsolatedBySubsystemCodeWhenRequested() {
        InMemoryHolder store = new InMemoryHolder();
        ConfigService service = buildService(store);
        store.addRow("g1", "wms.steel.spanCount", "13", "number", "仓储参数(WMS)", null,
                "GLOBAL", null, null, null, LocalDateTime.of(2026, 12, 25, 8, 0));
        store.addRow("p1", "monitor.refresh.intervalMs", "18000", "number", "运行监测", null,
                "PROJECT", "PROJECT_B", null, null, LocalDateTime.of(2026, 12, 25, 8, 30));
        store.addRow("p2", "wms.steel.spanCount", "15", "number", "仓储参数(WMS)", null,
                "PROJECT", "PROJECT_B", null, "WMS", LocalDateTime.of(2026, 12, 25, 8, 40));
        store.addRow("p3", "wms.steel.spanCount", "99", "number", "仓储参数(WMS)", null,
                "PROJECT", "PROJECT_B", null, "SCS", LocalDateTime.of(2026, 12, 25, 8, 50));

        Map<String, String> wmsVals = new HashMap<>();
        for (SysConfigItem it : service.listEffective("PROJECT_B", null, "WMS")) wmsVals.put(it.getKey(), it.getValue());
        assertThat(wmsVals).containsEntry("wms.steel.spanCount", "15")
                .containsEntry("monitor.refresh.intervalMs", "18000");

        Map<String, String> scsVals = (Map<String, String>) service.effectiveBundle("PROJECT_B", null, "SCS").get("values");
        assertThat(scsVals.get("wms.steel.spanCount")).isEqualTo("99");

        // 不传 subsystemCode 时只合入通用项目覆盖（monitor.*），不让任意子系统专属覆盖互相踩踏
        Map<String, String> genericVals = (Map<String, String>) service.effectiveBundle("PROJECT_B", null, null).get("values");
        assertThat(genericVals).containsEntry("monitor.refresh.intervalMs", "18000")
                .containsEntry("wms.steel.spanCount", "13");
    }

    @Test
    @SuppressWarnings("unchecked")
    void effectiveBundleReturnsNumericConfigVersionFromMaxUpdatedAt() {
        InMemoryHolder store = new InMemoryHolder();
        ConfigService service = buildService(store);
        store.addRow("g1", "wms.steel.spanCount", "13", "number", "仓储参数(WMS)", null,
                "GLOBAL", null, null, null, LocalDateTime.of(2026, 12, 25, 9, 10, 0));
        store.addRow("g2", "monitor.heartbeat.intervalMs", "5000", "number", "运行监测", null,
                "GLOBAL", null, null, null, LocalDateTime.of(2026, 12, 25, 9, 20, 30));

        Map<String, Object> bundle = service.effectiveBundle("PROJECT_B", "SHEN_TIE", "WMS");
        assertThat(bundle.get("configVersion")).isInstanceOf(Number.class);
        assertThat(((Number) bundle.get("configVersion")).longValue()).isGreaterThan(0L);
        assertThat((Map<String, String>) bundle.get("values")).containsEntry("wms.steel.spanCount", "13");
    }

    @Test
    @SuppressWarnings("unchecked")
    void businessSubsystemPullFiltersKeysByPrefixAndProtectsPlatformSecrets() {
        InMemoryHolder store = new InMemoryHolder();
        ConfigService service = buildService(store);
        LocalDateTime now = LocalDateTime.now();
        store.addRow("1", "security.pwdMinLen", "8", "number", "安全策略", null, "GLOBAL", null, null, null, now);
        store.addRow("2", "session.timeout", "120", "number", "会话设置", null, "GLOBAL", null, null, null, now);
        store.addRow("3", "monitor.heartbeat.intervalMs", "5000", "number", "运行监测", null, "GLOBAL", null, null, null, now);
        store.addRow("4", "wms.steel.spanCount", "13", "number", "仓储参数(WMS)", null, "GLOBAL", null, null, null, now);
        store.addRow("5", "scs.alarm.pushMinLevel", "WARNING", "select", "安全参数(SCS)", "[\"INFO\",\"WARNING\"]", "GLOBAL", null, null, null, now);
        store.addRow("6", "video.stream.subBitrateMbps", "2", "number", "视频监控参数(VIDEO)", null, "GLOBAL", null, null, null, now);
        store.addRow("7", "ai.llm.temperature", "0.2", "number", "大模型参数(AI)", null, "GLOBAL", null, null, null, now);
        store.addRow("8", "sys.name", "平台名", "string", "基础设置", null, "GLOBAL", null, null, null, now);
        store.addRow("9", "SCS.upper.key", "1", "number", "安全参数(SCS)", null, "GLOBAL", null, null, null, now);

        Map<String, Object> wmsView = service.subsystemEffectiveBundle("PROJECT_B", "SHEN_TIE", "WMS");
        Map<String, String> wmsVals = (Map<String, String>) wmsView.get("values");
        assertThat(wmsVals).containsKeys("wms.steel.spanCount", "monitor.heartbeat.intervalMs",
                        "video.stream.subBitrateMbps", "ai.llm.temperature")
                .doesNotContainKeys("scs.alarm.pushMinLevel", "SCS.upper.key", "security.pwdMinLen", "session.timeout", "sys.name");

        assertThatThrownBy(() -> service.subsystemEffectiveBundle("PROJECT_B", "SHEN_TIE", "   "))
                .isInstanceOf(BizException.class);
    }

    @Test
    void textareaTypeSupportsLongPromptUpTo4000Chars() {
        InMemoryHolder store = new InMemoryHolder();
        ConfigService service = buildService(store);

        String prompt600 = "你".repeat(600);
        var req = new ConfigService.CreateConfigRequest(
                "ai.llm.systemPromptTest", "测试提示词", "大模型参数(AI)", "textarea", prompt600,
                null, null, "长提示词", "GLOBAL", null, null, null);
        SysConfigItem created = service.createConfig(req);
        assertThat(created.getType()).isEqualTo("textarea");
        assertThat(created.getValue()).hasSize(600);
        assertThat(store.rows).hasSize(1);

        var tooLong = new ConfigService.CreateConfigRequest(
                "ai.llm.systemPromptTest2", "过长提示词", "大模型参数(AI)", "textarea", "你".repeat(4001),
                null, null, null, "GLOBAL", null, null, null);
        assertThatThrownBy(() -> service.createConfig(tooLong))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("4000");
    }

    @Test
    void plainSecretApiKeyOrPasswordKeysAreRejectedOnCreateAndUpdate() {
        InMemoryHolder store = new InMemoryHolder();
        ConfigService service = buildService(store);

        var plainKeyReq = new ConfigService.CreateConfigRequest(
                "ai.llm.apiKey", "大模型密钥", "大模型参数(AI)", "string", "sk-live-should-not-be-here-123456",
                null, null, null, "GLOBAL", null, null, null);
        assertThatThrownBy(() -> service.createConfig(plainKeyReq))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("apiKeyRef");

        var pwdReq = new ConfigService.CreateConfigRequest(
                "wms.db.password", "数据库密码", "业务参数", "string", "plaintext-password-99",
                null, null, null, "GLOBAL", null, null, null);
        assertThatThrownBy(() -> service.createConfig(pwdReq)).isInstanceOf(BizException.class);

        var refReq = new ConfigService.CreateConfigRequest(
                "ai.llm.apiKeyRef", "大模型密钥引用名", "大模型参数(AI)", "string", "ENV_AI_API_KEY",
                null, null, null, "GLOBAL", null, null, null);
        SysConfigItem ok = service.createConfig(refReq);
        assertThat(ok.getKey()).isEqualTo("ai.llm.apiKeyRef");
        assertThat(ok.getId()).startsWith("ucfg-");

        // ai.llm.maxTokens 属于合法数值键，不应被 token 密钥规则误拦截；但 webhook.secret / auth_token 必须拒绝
        var maxTokReq = new ConfigService.CreateConfigRequest(
                "ai.llm.maxTokens", "最大Token", "大模型参数(AI)", "number", "1000",
                null, null, null, "GLOBAL", null, null, null);
        assertThat(service.createConfig(maxTokReq).getKey()).isEqualTo("ai.llm.maxTokens");

        var secretReq = new ConfigService.CreateConfigRequest(
                "scs.webhook.secret", "回调密钥", "安全参数(SCS)", "string", "plain-sec",
                null, null, null, "GLOBAL", null, null, null);
        assertThatThrownBy(() -> service.createConfig(secretReq)).isInstanceOf(BizException.class);
    }

    @Test
    void projectScopedOverrideCanTargetSpecificSubsystem() {
        InMemoryHolder store = new InMemoryHolder();
        ConfigService service = buildService(store);
        store.addRow("g1", "wms.steel.spanCount", "13", "number", "仓储参数(WMS)", null,
                "GLOBAL", null, null, null, LocalDateTime.now());

        var req = new ConfigService.ScopedOverrideRequest("wms.steel.spanCount", "14", "PROJECT", "PROJECT_B", null, "WMS");
        SysConfigItem saved = service.upsertOverride(req);
        assertThat(saved.getScopeKind()).isEqualTo("PROJECT");
        assertThat(saved.getSubsystemCode()).isEqualTo("WMS");
        assertThat(saved.getValue()).isEqualTo("14");
    }

    @Test
    void upsertOverrideCanUpdateDirectlyCreatedProjectOnlyRowWithoutGlobalBase() {
        InMemoryHolder store = new InMemoryHolder();
        ConfigService service = buildService(store);
        // Directly created PROJECT-scoped row exists in DB, but NO GLOBAL base row for this key
        store.addRow("ov-direct-1", "wms.projectOnlySwitch", "30", "number", "仓储参数(WMS)", null,
                "PROJECT", "PROJECT_B", null, "WMS", LocalDateTime.now());
        // mapper.selectByKey filters GLOBAL rows in store -> returns null (matching production behavior)
        var req = new ConfigService.ScopedOverrideRequest("wms.projectOnlySwitch", "45", "PROJECT", "PROJECT_B", null, "WMS");
        SysConfigItem saved = service.upsertOverride(req);
        assertThat(saved.getValue()).isEqualTo("45");
        assertThat(store.rows.get(0).get("config_value")).isEqualTo("45");
        assertThat(store.rows).hasSize(1); // updated in place, no duplicate row
    }

    @Test
    void updateItemValueByIdUpdatesNonGlobalRowDirectly() {
        InMemoryHolder store = new InMemoryHolder();
        ConfigService service = buildService(store);
        store.addRow("ov-direct-2", "wms.projectOnlyParam", "7", "number", "仓储参数(WMS)", null,
                "PROJECT", "PROJECT_B", null, "WMS", LocalDateTime.now());
        SysConfigItem updated = service.updateItemValueById("ov-direct-2", "9");
        assertThat(updated.getValue()).isEqualTo("9");
        assertThat(updated.getScopeKind()).isEqualTo("PROJECT");
        assertThat(store.rows.get(0).get("config_value")).isEqualTo("9");
    }

    @Test
    void mapperSelectAllIncludesNonGlobalRowsInScopedAdminViewOrByIdQueryWorks() {
        InMemoryHolder store = new InMemoryHolder();
        store.addRow("ov-direct-3", "wms.directKey", "100", "number", "仓储参数(WMS)", null,
                "PROJECT", "PROJECT_B", null, "WMS", LocalDateTime.now());
        // mapper.selectAll in our test proxy filters GLOBAL only; updateItemValueById uses db.query by id
        ConfigService service = buildService(store);
        SysConfigItem updated = service.updateItemValueById("ov-direct-3", "200");
        assertThat(updated.getValue()).isEqualTo("200");
    }

    @Test
    void scsCollisionDistanceThresholdsValidateRangeAndMonotonicOrder() {
        InMemoryHolder store = new InMemoryHolder();
        LocalDateTime now = LocalDateTime.now();
        store.addRow("cfg-biz-026-scs", "scs.collision.distance.warningThresholdM", "10.0", "number", "安全参数(SCS)", null, "GLOBAL", null, null, null, now);
        store.addRow("cfg-biz-027-scs", "scs.collision.distance.severeThresholdM", "6.0", "number", "安全参数(SCS)", null, "GLOBAL", null, null, null, now);
        store.addRow("cfg-biz-028-scs", "scs.collision.distance.urgentThresholdM", "3.0", "number", "安全参数(SCS)", null, "GLOBAL", null, null, null, now);
        store.addRow("cfg-biz-029-scs", "scs.collision.distance.severeAlertThresholdM", "5.4", "number", "安全参数(SCS)", null, "GLOBAL", null, null, null, now);
        store.addRow("cfg-biz-030-scs", "scs.personnel.position.ttlSeconds", "30", "number", "安全参数(SCS)", null, "GLOBAL", null, null, null, now);
        ConfigService service = buildService(store);

        // 合法小数更新通过
        assertThat(service.updateItemValueById("cfg-biz-029-scs", "4.8").getValue()).isEqualTo("4.8");
        // urgent >= severe 必须拒绝
        assertThatThrownBy(() -> service.updateItemValueById("cfg-biz-028-scs", "6.0"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("urgentThresholdM");
        // severeAlertThresholdM 超出 50m 必须拒绝
        assertThatThrownBy(() -> service.updateItemValueById("cfg-biz-029-scs", "55.0"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("50.0");
        // ttlSeconds 非整数或越界必须拒绝
        assertThatThrownBy(() -> service.updateItemValueById("cfg-biz-030-scs", "3.5"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("5~300");
    }

    @Test
    @SuppressWarnings("unchecked")
    void ehmsOptionalSystemPromptAllowsEmptyAndEnforces4000Limit() {
        InMemoryHolder store = new InMemoryHolder();
        ConfigService service = buildService(store);

        // 1) 创建默认空字符串（无额外指引）允许通过
        var createReq = new ConfigService.CreateConfigRequest(
                "ehms.ai.systemPrompt", "EHMS 专属 AI 提示词", "设备参数(EHMS)", "textarea", "",
                null, null, "可选附加指引", "GLOBAL", null, null, null);
        SysConfigItem created = service.createConfig(createReq);
        assertThat(created.getValue()).isEqualTo("");

        // 2) EHMS 业务专口可见且返回空串，WMS 专口不可见
        Map<String, String> ehmsVals = (Map<String, String>) service.subsystemEffectiveBundle("PROJECT_B", "SHEN_TIE", "EHMS").get("values");
        assertThat(ehmsVals).containsEntry("ehms.ai.systemPrompt", "");
        Map<String, String> wmsVals = (Map<String, String>) service.subsystemEffectiveBundle("PROJECT_B", "SHEN_TIE", "WMS").get("values");
        assertThat(wmsVals).doesNotContainKey("ehms.ai.systemPrompt");

        // 3) 可设为非空文本，再清空回 ""；超 4000 字必须拒绝
        assertThat(service.updateItemValueById(created.getId(), "仅围绕轴承振动与温升趋势补充说明").getValue())
                .isEqualTo("仅围绕轴承振动与温升趋势补充说明");
        assertThat(service.updateItemValueById(created.getId(), "").getValue()).isEqualTo("");
        assertThatThrownBy(() -> service.updateItemValueById(created.getId(), "字".repeat(4001)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("4000");

        // 4) 共用 ai.llm.systemPrompt 仍不允许置空
        var sharedEmpty = new ConfigService.CreateConfigRequest(
                "ai.llm.systemPrompt", "共用提示词", "大模型参数(AI)", "textarea", "",
                null, null, null, "GLOBAL", null, null, null);
        assertThatThrownBy(() -> service.createConfig(sharedEmpty))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能为空");
    }

    @Test
    @SuppressWarnings("unchecked")
    void dynamicVideoCameraParamsSupportUpTo64AndRejectSecrets() {
        InMemoryHolder store = new InMemoryHolder();
        ConfigService service = buildService(store);

        // 1) video.camera.totalCount 合法范围 1~64，越界拒绝
        var totalReq = new ConfigService.CreateConfigRequest(
                "video.camera.totalCount", "监控摄像头总数", "视频监控参数(VIDEO)", "number", "25",
                null, "路", "支持 1~64 路", "GLOBAL", null, null, null);
        SysConfigItem totalItem = service.createConfig(totalReq);
        assertThat(totalItem.getValue()).isEqualTo("25");
        assertThatThrownBy(() -> service.updateItemValueById(totalItem.getId(), "65"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("1~64");
        assertThatThrownBy(() -> service.updateItemValueById(totalItem.getId(), "0"))
                .isInstanceOf(BizException.class);

        // 2) video.record.segmentDurationSec 60~600 整数
        var segReq = new ConfigService.CreateConfigRequest(
                "video.record.segmentDurationSec", "MP4切片周期", "视频监控参数(VIDEO)", "number", "180",
                null, "秒", "推荐180秒(3分钟)", "GLOBAL", null, null, null);
        SysConfigItem segItem = service.createConfig(segReq);
        assertThat(segItem.getValue()).isEqualTo("180");
        assertThatThrownBy(() -> service.updateItemValueById(segItem.getId(), "30"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("60~600");

        // 3) video.record.namingPattern 防路径穿越 + 须含 {cameraCode} 与 .mp4
        var namingReq = new ConfigService.CreateConfigRequest(
                "video.record.namingPattern", "MP4命名规范", "视频监控参数(VIDEO)", "string",
                "{cameraCode}_{startCST}_{endCST}.mp4", null, null, "东八区+08:00", "GLOBAL", null, null, null);
        SysConfigItem namingItem = service.createConfig(namingReq);
        assertThat(namingItem.getValue()).isEqualTo("{cameraCode}_{startCST}_{endCST}.mp4");
        assertThatThrownBy(() -> service.updateItemValueById(namingItem.getId(), "../{cameraCode}.mp4"))
                .isInstanceOf(BizException.class);

        // 4) video.camera.mappingsJson 超过 4000 字（模拟 32 路完整 JSON）应放行至 32000 字
        StringBuilder sb = new StringBuilder("[");
        for (int i = 1; i <= 32; i++) {
            if (i > 1) sb.append(",");
            String code = String.format("CAM-%02d", i);
            sb.append("{\"cameraCode\":\"").append(code)
              .append("\",\"nameZh\":\"示范场站监控点位").append(code).append("区段实时监看通道\"")
              .append(",\"nameEn\":\"Rail Freight Hub Surveillance Camera ").append(code).append(" Channel\"")
              .append(",\"areaCode\":\"REBAR_HANDOVER\",\"deviceCodes\":[\"CR-01\",\"BC-07\"],\"enabled\":true}");
        }
        sb.append("]");
        String bigJson = sb.toString();
        assertThat(bigJson.length()).isGreaterThan(4000);
        var mapReq = new ConfigService.CreateConfigRequest(
                "video.camera.mappingsJson", "摄像头中英文位置映射", "视频监控参数(VIDEO)", "textarea", bigJson,
                null, null, "1~64路", "GLOBAL", null, null, null);
        SysConfigItem mapItem = service.createConfig(mapReq);
        assertThat(mapItem.getValue().length()).isGreaterThan(4000);

        // 5) 含裸 rtsp:// 或重复 cameraCode 必须拦截
        String badRtsp = "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"stream\":\"rtsp://admin:pass@10.0.0.1/live\"}]";
        assertThatThrownBy(() -> service.updateItemValueById(mapItem.getId(), badRtsp))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("rtsp");
        String dupCode = "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"一\"},{\"cameraCode\":\"cam-01\",\"nameZh\":\"二\"}]";
        assertThatThrownBy(() -> service.updateItemValueById(mapItem.getId(), dupCode))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("重复");

        // 6) DTS 与 SCS 业务参数专口均能拉到全部 4 项 video.* 参数
        Map<String, String> dtsVals = (Map<String, String>) service.subsystemEffectiveBundle("PROJECT_B", "SHEN_TIE", "DTS").get("values");
        Map<String, String> scsVals = (Map<String, String>) service.subsystemEffectiveBundle("PROJECT_B", "SHEN_TIE", "SCS").get("values");
        for (Map<String, String> vals : List.of(dtsVals, scsVals)) {
            assertThat(vals).containsKeys(
                    "video.camera.totalCount",
                    "video.camera.mappingsJson",
                    "video.record.segmentDurationSec",
                    "video.record.namingPattern");
        }
    }
}
