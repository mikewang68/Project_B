package com.bproject.safety.module.rule.repository;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** server profile：忽略决策落 openGauss safety.rule_conflict_ignore（NOT EXISTS 幂等）。 */
@Component
@Profile("server")
public class JdbcRuleConflictIgnoreStore implements RuleConflictIgnoreStore {

    private final NamedParameterJdbcTemplate jdbc;

    public JdbcRuleConflictIgnoreStore(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static String sql(String raw) {
        return com.bproject.safety.config.ScsDatabaseSchemas.qualifyLegacySql(raw);
    }

    @Override
    public boolean ignore(String ruleA, String ruleB, String param, String operator) {
        String[] pair = RuleConflictIgnoreStore.normalizePair(ruleA, ruleB);
        String p = param == null ? "" : param.trim();
        int updated = jdbc.update(
                sql("INSERT INTO safety.rule_conflict_ignore (rule_a, rule_b, param, ignored_by) "
                        + "SELECT :ruleA, :ruleB, :param, :operator "
                        + "WHERE NOT EXISTS (SELECT 1 FROM safety.rule_conflict_ignore "
                        + "WHERE ((rule_a=:ruleA AND rule_b=:ruleB) OR (rule_a=:ruleB AND rule_b=:ruleA)) "
                        + "AND param=:param)"),
                Map.of("ruleA", pair[0], "ruleB", pair[1], "param", p,
                        "operator", operator == null ? "" : operator));
        return updated > 0;
    }

    @Override
    public List<IgnoredConflict> list() {
        var rows = jdbc.queryForList(
                sql("SELECT rule_a, rule_b, param, ignored_by, ignored_at FROM safety.rule_conflict_ignore "
                        + "ORDER BY ignored_at DESC"),
                Map.of());
        return rows.stream().map(row -> {
            String[] pair = RuleConflictIgnoreStore.normalizePair(
                    String.valueOf(row.get("rule_a")), String.valueOf(row.get("rule_b")));
            return new IgnoredConflict(
                    pair[0],
                    pair[1],
                    String.valueOf(row.get("param")),
                    row.get("ignored_by") == null ? "" : String.valueOf(row.get("ignored_by")),
                    row.get("ignored_at") == null ? "" : String.valueOf(row.get("ignored_at")));
        }).toList();
    }

    @Override
    public boolean isIgnored(String ruleA, String ruleB, String param) {
        String[] pair = RuleConflictIgnoreStore.normalizePair(ruleA, ruleB);
        String p = param == null ? "" : param.trim();
        var rows = jdbc.queryForList(
                sql("SELECT 1 FROM safety.rule_conflict_ignore "
                        + "WHERE ((rule_a=:ruleA AND rule_b=:ruleB) OR (rule_a=:ruleB AND rule_b=:ruleA)) "
                        + "AND param=:param"),
                Map.of("ruleA", pair[0], "ruleB", pair[1], "param", p));
        return !rows.isEmpty();
    }
}
