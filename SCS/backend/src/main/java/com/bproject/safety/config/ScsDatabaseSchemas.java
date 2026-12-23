package com.bproject.safety.config;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 统一管理 SCS 持久化层的数据库 Schema 名称（消除 SQL 中的硬编码 {@code safety.} / {@code safety_interlock}）。
 *
 * <p>默认保持向后兼容（{@code legacy=safety}、{@code interlock=safety_interlock}）；
 * 接入整合库 {@code bpoc_integrated_v10} 时通过环境变量切换为
 * {@code APP_DB_LEGACY_SCHEMA=safety_legacy} 与 {@code APP_DB_INTERLOCK_SCHEMA=safety}。</p>
 *
 * <p>所有 Schema 与对象标识符均按 PostgreSQL / openGauss 小写标识符白名单严格校验，杜绝拼接注入。</p>
 */
public final class ScsDatabaseSchemas {

    public static final String DEFAULT_LEGACY_SCHEMA = "safety";
    public static final String DEFAULT_INTERLOCK_SCHEMA = "safety_interlock";

    private static final Pattern VALID_IDENTIFIER = Pattern.compile("^[a-z][a-z0-9_]{0,62}$");

    private static volatile String legacySchema = DEFAULT_LEGACY_SCHEMA;
    private static volatile String interlockSchema = DEFAULT_INTERLOCK_SCHEMA;

    private ScsDatabaseSchemas() {}

    /** 当前存量监控/告警/围栏/规则等业务表所在 Schema（默认 {@code safety}，整合库为 {@code safety_legacy}）。 */
    public static String legacy() {
        return legacySchema;
    }

    /** 当前新版 57 表安全联锁模型所在 Schema（默认 {@code safety_interlock}，整合库为 {@code safety}）。 */
    public static String interlock() {
        return interlockSchema;
    }

    /** 校验并拼装存量业务 Schema 的完全限定表名。 */
    public static String legacyTable(String table) {
        return legacySchema + "." + validateIdentifier(table, "legacy table");
    }

    /** 校验并拼装新版联锁 Schema 的完全限定表名。 */
    public static String interlockTable(String table) {
        return interlockSchema + "." + validateIdentifier(table, "interlock table");
    }

    /** 配置两个 Schema 名称（启动期由 {@link ScsDatabaseSchemasConfiguration} 调用）。 */
    public static void configure(String legacy, String interlock) {
        String validLegacy = validateSchema(legacy, "app.db.legacy-schema");
        String validInterlock = validateSchema(interlock, "app.db.interlock-schema");
        legacySchema = validLegacy;
        interlockSchema = validInterlock;
    }

    /** 恢复默认值（主要用于单元测试隔离清理）。 */
    public static void resetDefaults() {
        legacySchema = DEFAULT_LEGACY_SCHEMA;
        interlockSchema = DEFAULT_INTERLOCK_SCHEMA;
    }

    /** 严格校验 Schema 标识符（仅允许小写字母开头、字母数字下划线，最长 63 字节）。 */
    public static String validateSchema(String schema, String label) {
        if (schema == null || schema.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        String trimmed = schema.trim();
        if (!VALID_IDENTIFIER.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid SQL schema identifier for " + label + ": " + trimmed);
        }
        return trimmed;
    }

    private static String validateIdentifier(String ident, String label) {
        if (ident == null || ident.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        String trimmed = ident.trim();
        if (!VALID_IDENTIFIER.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid SQL identifier for " + label + ": " + trimmed);
        }
        return trimmed;
    }

    /**
     * 将存量仓库 SQL 模板中的 {@code safety.<ident>}（含双引号 {@code "safety".<ident>}）按词法安全改写为当前
     * {@link #legacy()} Schema。
     *
     * <p>特性：
     * <ul>
     *   <li>当 {@code legacy() == "safety"} 时零开销原样返回；</li>
     *   <li>完整跳过单引号字面量（含 {@code E'...'}）、美元引号 {@code $$...$$}、{@code --} 行注释及嵌套 {@code /* ... *\/} 块注释；</li>
     *   <li>幂等：已改写为 {@code safety_legacy.<table>} 的 SQL 再次调用保持不变。</li>
     * </ul></p>
     */
    public static String qualifyLegacySql(String sql) {
        String target = legacySchema;
        if (sql == null || sql.isEmpty() || DEFAULT_LEGACY_SCHEMA.equals(target)) {
            return sql;
        }
        List<Token> tokens = lex(sql);
        if (tokens.size() < 3) {
            return sql;
        }
        List<Edit> edits = new ArrayList<>();
        for (int i = 0; i + 2 < tokens.size(); i++) {
            Token schemaTok = tokens.get(i);
            Token dotTok = tokens.get(i + 1);
            Token objectTok = tokens.get(i + 2);
            if (!schemaTok.identifier || !dotTok.word.equals(".") || !objectTok.identifier) {
                continue;
            }
            if (!schemaTok.word.equals("SAFETY")) {
                continue;
            }
            if (i > 0 && tokens.get(i - 1).word.equals(".")) {
                continue;
            }
            String replacement = schemaTok.quoted ? ("\"" + target + "\"") : target;
            edits.add(new Edit(schemaTok.start, schemaTok.end, replacement));
        }
        if (edits.isEmpty()) {
            return sql;
        }
        edits.sort(Comparator.comparingInt(Edit::start).reversed());
        StringBuilder out = new StringBuilder(sql);
        for (Edit edit : edits) {
            out.replace(edit.start, edit.end, edit.replacement);
        }
        return out.toString();
    }

    private record Token(String word, int start, int end, boolean identifier, boolean quoted) {}

    private record Edit(int start, int end, String replacement) {}

    private static List<Token> lex(String sql) {
        List<Token> result = new ArrayList<>();
        int len = sql.length();
        for (int i = 0; i < len; ) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            // Single-quoted string literal (including PostgreSQL E'...' escapes)
            if (c == '\'') {
                boolean escapes = i > 0 && (sql.charAt(i - 1) == 'E' || sql.charAt(i - 1) == 'e');
                i++;
                while (i < len) {
                    if (escapes && sql.charAt(i) == '\\') {
                        i += 2;
                        continue;
                    }
                    if (sql.charAt(i++) == '\'') {
                        if (i < len && sql.charAt(i) == '\'') {
                            i++;
                            continue;
                        }
                        break;
                    }
                }
                continue;
            }
            // Line comment -- ...
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            // Nested block comment /* ... */
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                int nesting = 1;
                while (i < len && nesting > 0) {
                    if (i + 1 < len && sql.startsWith("/*", i)) {
                        nesting++;
                        i += 2;
                    } else if (i + 1 < len && sql.startsWith("*/", i)) {
                        nesting--;
                        i += 2;
                    } else {
                        i++;
                    }
                }
                continue;
            }
            // Dollar-quoted literal $$...$$ or $tag$...$tag$
            if (c == '$') {
                int end = sql.indexOf('$', i + 1);
                if (end >= 0 && sql.substring(i + 1, end).matches("[A-Za-z_0-9]*")) {
                    String tag = sql.substring(i, end + 1);
                    int close = sql.indexOf(tag, end + 1);
                    if (close >= 0) {
                        i = close + tag.length();
                        continue;
                    }
                }
            }
            int start = i;
            // Double-quoted identifier
            if (c == '"') {
                i++;
                StringBuilder name = new StringBuilder();
                while (i < len) {
                    char n = sql.charAt(i++);
                    if (n == '"') {
                        if (i < len && sql.charAt(i) == '"') {
                            name.append('"');
                            i++;
                            continue;
                        }
                        break;
                    }
                    name.append(n);
                }
                result.add(new Token(name.toString().toUpperCase(Locale.ROOT), start, i, true, true));
                continue;
            }
            // Unquoted identifier / keyword
            if (Character.isLetter(c) || c == '_') {
                i++;
                while (i < len && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
                    i++;
                }
                result.add(new Token(sql.substring(start, i).toUpperCase(Locale.ROOT), start, i, true, false));
                continue;
            }
            // Punctuation / operator
            result.add(new Token(String.valueOf(c), i, i + 1, false, false));
            i++;
        }
        return result;
    }
}
