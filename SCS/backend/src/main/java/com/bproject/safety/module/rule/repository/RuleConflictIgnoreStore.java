package com.bproject.safety.module.rule.repository;

import java.util.List;

/** 规则冲突忽略决策存储（conflict-check 排除已忽略配对）。 */
public interface RuleConflictIgnoreStore {

    record IgnoredConflict(String ruleA, String ruleB, String param, String ignoredBy, String ignoredAt) {
    }

    /** 字典序归一化规则对 (min, max)，消除忽略写入与冲突扫描顺序不一致导致的漏判。 */
    static String[] normalizePair(String ruleA, String ruleB) {
        String a = ruleA == null ? "" : ruleA.trim();
        String b = ruleB == null ? "" : ruleB.trim();
        return a.compareTo(b) <= 0 ? new String[]{a, b} : new String[]{b, a};
    }

    /** 幂等记录忽略决策；重复忽略同一配对返回 false。 */
    boolean ignore(String ruleA, String ruleB, String param, String operator);

    List<IgnoredConflict> list();

    boolean isIgnored(String ruleA, String ruleB, String param);
}
