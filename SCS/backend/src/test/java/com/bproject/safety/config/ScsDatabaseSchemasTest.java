package com.bproject.safety.config;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.module.fence.repository.JdbcFenceRepository;
import com.bproject.safety.module.rule.repository.JdbcRuleConflictIgnoreStore;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.bproject.safety.support.number.JdbcBusinessNumberStore;
import com.bproject.safety.support.number.JdbcConfigurationNumberGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ScsDatabaseSchemas: 可配置 Schema 校验、词法改写与 H2 真库多租户隔离测试")
class ScsDatabaseSchemasTest {

    @AfterEach
    void tearDown() {
        ScsDatabaseSchemas.resetDefaults();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("默认 Schema 保持向后兼容且 default 下 qualifyLegacySql 原样零改动返回")
    void defaultsPreserveBackwardCompatibility() {
        assertThat(ScsDatabaseSchemas.legacy()).isEqualTo("safety");
        assertThat(ScsDatabaseSchemas.interlock()).isEqualTo("safety_interlock");
        assertThat(ScsDatabaseSchemas.legacyTable("safety_fence")).isEqualTo("safety.safety_fence");
        assertThat(ScsDatabaseSchemas.interlockTable("event_outbox")).isEqualTo("safety_interlock.event_outbox");

        String sql = "SELECT count(*) FROM safety.safety_fence WHERE is_deleted = false";
        assertThat(ScsDatabaseSchemas.qualifyLegacySql(sql)).isSameAs(sql);
    }

    @Test
    @DisplayName("非法或注入型 Schema 标识符在配置期立即拒绝")
    void rejectsInvalidOrInjectionSchemaIdentifiers() {
        for (String bad : List.of(
                "", "   ", "Safety_Legacy", "123_schema", "safety; DROP TABLE x",
                "safety_legacy --", "a.b", "\"safety\"", "a".repeat(64))) {
            assertThatThrownBy(() -> ScsDatabaseSchemas.configure(bad, "safety"))
                    .as("legacy=%s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ScsDatabaseSchemas.configure("safety_legacy", bad))
                    .as("interlock=%s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(ScsDatabaseSchemas.legacy()).isEqualTo("safety");
        assertThat(ScsDatabaseSchemas.interlock()).isEqualTo("safety_interlock");
    }

    @Test
    @DisplayName("qualifyLegacySql 词法改写跳过字面量与注释、保留双引号语义且幂等")
    void qualifyLegacySqlRewritesOnlyIdentifiersAndIsIdempotent() {
        ScsDatabaseSchemas.configure("safety_legacy", "safety");

        String input = """
                SELECT 'FROM safety.safety_alert UPDATE' AS literal_a,
                       E'escaped\\' safety.ai_event' AS literal_b,
                       $$safety.safety_rule$$ AS literal_c,
                       a.id
                FROM safety.safety_alert a
                JOIN "safety"."ai_event" e ON e.id = a.id
                /* nested /* safety.safety_fence */ comment */
                -- line comment safety.safety_area
                WHERE EXISTS (SELECT 1 FROM foo.safety.bar x WHERE x.id = a.id)
                """;

        String rewritten = ScsDatabaseSchemas.qualifyLegacySql(input);
        assertThat(rewritten)
                .contains("'FROM safety.safety_alert UPDATE'")
                .contains("E'escaped\\' safety.ai_event'")
                .contains("$$safety.safety_rule$$")
                .contains("/* nested /* safety.safety_fence */ comment */")
                .contains("-- line comment safety.safety_area")
                .contains("FROM foo.safety.bar x")
                .contains("FROM safety_legacy.safety_alert a")
                .contains("JOIN \"safety_legacy\".\"ai_event\" e");

        // Idempotency
        assertThat(ScsDatabaseSchemas.qualifyLegacySql(rewritten)).isEqualTo(rewritten);
    }

    @Test
    @DisplayName("真实 H2 仅建 safety_legacy（无 safety 模式）时 ScsScopedJdbcTemplate 正常读写并保持多租户范围隔离")
    void h2RealQueryAndScopedIsolationUnderSafetyLegacySchema() {
        ScsDatabaseSchemas.configure("safety_legacy", "safety");

        var ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        var raw = new NamedParameterJdbcTemplate(ds);
        var scoped = new ScsScopedJdbcTemplate(raw);

        // Intentionally ONLY create safety_legacy (NO `safety` schema exists in H2!)
        raw.getJdbcTemplate().execute("CREATE SCHEMA safety_legacy");
        for (String table : List.of("safety_alert", "ai_event")) {
            raw.getJdbcTemplate().execute("CREATE TABLE safety_legacy." + table
                    + "(id int primary key, project_id varchar(64), region_id varchar(64), subsystem_code varchar(32), title varchar(100))");
            raw.getJdbcTemplate().execute("INSERT INTO safety_legacy." + table
                    + " VALUES (1,'PROJECT_C','SITE_C1','SCS','own'),"
                    + "(2,'PROJECT_C','SITE_C2','SCS','other_region'),"
                    + "(3,'PROJECT_B','SHEN_TIE','SCS','other_project'),"
                    + "(4,NULL,NULL,NULL,'unknown')");
        }

        // 1. Unscoped read still rewrites safety.* -> safety_legacy.*
        assertThat(scoped.queryForObject("SELECT count(*) FROM safety.safety_alert", Map.of(), Integer.class))
                .isEqualTo(4);

        // 2. Scoped read enforces PROJECT_C / SITE_C1 isolation on safety_legacy.*
        bindScopedContext("PROJECT_C", "SITE_C1");
        assertThat(scoped.queryForObject(
                "SELECT count(*) FROM safety.safety_alert WHERE id = 2 OR 1 = 1", Map.of(), Integer.class))
                .isEqualTo(1);
        assertThat(scoped.queryForObject(
                "WITH hits AS (SELECT id FROM safety.safety_alert) SELECT count(*) FROM hits", Map.of(), Integer.class))
                .isEqualTo(1);
        assertThat(scoped.queryForObject(
                "SELECT count(*) FROM safety.safety_alert a JOIN safety.ai_event e ON a.id = e.id", Map.of(), Integer.class))
                .isEqualTo(1);

        // 3. Scoped UPDATE only touches owned row in safety_legacy, never cross-region row
        assertThat(scoped.update("UPDATE safety.safety_alert SET title = :t WHERE id = 2 OR id = 3", Map.of("t", "bad")))
                .isEqualTo(0);
        assertThat(scoped.update("UPDATE safety.safety_alert SET title = :t WHERE id = 1 OR id = 2", Map.of("t", "updated")))
                .isEqualTo(1);
        assertThat(raw.queryForObject("SELECT title FROM safety_legacy.safety_alert WHERE id = 1", Map.of(), String.class))
                .isEqualTo("updated");
        assertThat(raw.queryForObject("SELECT title FROM safety_legacy.safety_alert WHERE id = 2", Map.of(), String.class))
                .isEqualTo("other_region");

        // 4. Physical DELETE remains strictly blocked on safety_legacy root tables
        assertThatThrownBy(() -> scoped.update("DELETE FROM safety.safety_alert WHERE id = 1", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scoped.update("DELETE FROM safety_legacy.safety_alert WHERE id = 1", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);

        // 5. ScsCentralScope.predicate emits safety_legacy.safety_fence
        assertThat(ScsCentralScope.predicate(ScsCentralScope.Root.FENCE, "f"))
                .contains("FROM safety_legacy.safety_fence o");
    }

    @Test
    @DisplayName("非 Scoped 存量仓库与发号器切到 safety_legacy 后发出 safety_legacy.* SQL")
    void nonScopedRepositoriesEmitConfiguredLegacySchema() {
        new ScsDatabaseSchemasConfiguration("safety_legacy", "safety");
        assertThat(ScsDatabaseSchemas.legacy()).isEqualTo("safety_legacy");
        assertThat(ScsDatabaseSchemas.interlock()).isEqualTo("safety");

        // 1. JdbcFenceRepository
        NamedParameterJdbcTemplate mockNamed = mock(NamedParameterJdbcTemplate.class);
        when(mockNamed.queryForObject(anyString(), anyMap(), eq(Long.class))).thenReturn(3L);
        var fenceRepo = new JdbcFenceRepository(
                mockNamed, new ObjectMapper(), new DemoMasterData(),
                Clock.fixed(Instant.parse("2026-12-23T12:00:00Z"), ZoneOffset.UTC));
        assertThat(fenceRepo.count()).isEqualTo(3L);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(mockNamed).queryForObject(sqlCaptor.capture(), anyMap(), eq(Long.class));
        assertThat(sqlCaptor.getValue()).contains("FROM safety_legacy.safety_fence");

        // 2. JdbcRuleConflictIgnoreStore
        NamedParameterJdbcTemplate mockRuleNamed = mock(NamedParameterJdbcTemplate.class);
        when(mockRuleNamed.queryForList(anyString(), anyMap())).thenReturn(List.of());
        var ignoreStore = new JdbcRuleConflictIgnoreStore(mockRuleNamed);
        ignoreStore.list();
        ArgumentCaptor<String> ruleSqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(mockRuleNamed).queryForList(ruleSqlCaptor.capture(), anyMap());
        assertThat(ruleSqlCaptor.getValue()).contains("FROM safety_legacy.rule_conflict_ignore");

        // 3. JdbcConfigurationNumberGenerator
        var counter = mock(JdbcBusinessNumberStore.class);
        var mockJdbc = mock(JdbcTemplate.class);
        when(counter.nextSequence("FENCE", "GLOBAL")).thenReturn(7L);
        when(mockJdbc.queryForObject(
                "SELECT count(*) FROM safety_legacy.safety_fence WHERE fence_code=?", Long.class, "FENCE-007"))
                .thenReturn(0L);
        assertThat(new JdbcConfigurationNumberGenerator(counter, mockJdbc).nextFenceNumber())
                .isEqualTo("FENCE-007");

        // 4. JdbcBusinessNumberStore
        NamedParameterJdbcTemplate mockNumNamed = mock(NamedParameterJdbcTemplate.class);
        PlatformTransactionManager mockTx = mock(PlatformTransactionManager.class);
        when(mockNumNamed.query(anyString(), anyMap(), org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<Long>>any()))
                .thenReturn(List.of(9L));
        var numStore = new JdbcBusinessNumberStore(mockNumNamed, mockTx);
        assertThat(numStore.getCurrentValue("ALERT", "20261223")).contains(9L);
        ArgumentCaptor<String> numSqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(mockNumNamed).query(numSqlCaptor.capture(), anyMap(), org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<Long>>any());
        assertThat(numSqlCaptor.getValue()).contains("FROM safety_legacy.sys_business_number");
    }

    private void bindScopedContext(String projectId, String regionId) {
        var triple = new ScopeTriple(projectId, regionId, "SCS");
        var scopes = List.of(triple);
        var filter = ScopeSql.build(ScopeSql.Mode.SCOPED, scopes);
        var ctx = new UserContext(
                2, "u", "u", "u", "u", "L4_OPERATOR", false,
                "SCS", projectId, regionId, "SCS", ScopeSql.Mode.SCOPED,
                scopes, scopes, Set.of("job"), Set.of("SCS:alarms"),
                Map.of("SCS:alarms", Set.of("VIEW", "EDIT")), Set.of(), "1",
                filter.my_info(), filter.my_project_zone_info(),
                filter.my_info_template(), filter.my_project_zone_info_template(),
                filter.scope_params());
        var req = new MockHttpServletRequest();
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }
}
