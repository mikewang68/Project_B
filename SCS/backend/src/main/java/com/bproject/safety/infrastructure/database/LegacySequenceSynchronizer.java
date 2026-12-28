package com.bproject.safety.infrastructure.database;

import com.bproject.safety.config.ScsDatabaseSchemas;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 存量表 BIGINT 主键序列单调对齐与运行时自愈组件（仅 {@code server} profile 激活）。
 *
 * <p>背景：整合库 {@code bpoc_integrated_v10} 的 {@code safety_legacy} 迁入历史数据后，部分表对应的
 * {@code seq_*} 序列当前值可能落后于表中既有最大主键 {@code MAX(id)}，导致后续插入告警子表（例如
 * {@code safety_alert_linkage_step}）时触发 {@code pk_safety_alert_linkage_step} 主键冲突并返回 HTTP 500。</p>
 *
 * <p>设计要点：
 * <ul>
 *   <li>仅使用 {@code SELECT}、{@code nextval} 与 {@code setval}（无需 DDL/DELETE/超级用户权限，
 *       与 {@code bpoc_scs_app} 已授予的序列 {@code USAGE/SELECT/UPDATE} 权限严格一致）；</li>
 *   <li>严格单调前进（{@code CASE WHEN cur < :maxId THEN setval(...) ELSE cur END}），多副本并发启动或写入时
 *       绝不回退序列，空表（{@code MAX(id) = 0}）或已领先序列零写入跳过；</li>
 *   <li>运行时写路径通过 JDBC {@code SAVEPOINT} 捕获主键 {@code id} 冲突并单调对齐后重试，
 *       绝不吞掉业务唯一键冲突（如 {@code uq_safety_alert_timeline_seq} / {@code uq_safety_alert_linkage_step_no}）。</li>
 * </ul></p>
 */
@Component
@Profile("server")
public class LegacySequenceSynchronizer implements ApplicationListener<ApplicationReadyEvent> {

    private static final Logger log = LoggerFactory.getLogger(LegacySequenceSynchronizer.class);
    private static final int MAX_SELF_HEAL_ATTEMPTS = 3;
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{0,62}$");
    private static final Pattern NEXTVAL_DEFAULT_PATTERN = Pattern.compile(
            "nextval\\('\"?([a-zA-Z_][a-zA-Z0-9_]*)\"?(?:\\.\"?([a-zA-Z_][a-zA-Z0-9_]*)\"?)?'(?:::regclass)?\\)",
            Pattern.CASE_INSENSITIVE);
    private static final Map<String, String> RESOLVED_SEQUENCE_CACHE = new ConcurrentHashMap<>();

    public record TableSequence(String tableName, String fallbackSequenceName, String pkConstraintName) {
    }

    public record AlignmentResult(boolean aligned, long maxId, long nextOrCurrentValue, String sequenceName) {
    }

    /** 存量 schema 中使用 BIGINT 显式主键序列的 21 张核心表。 */
    public static final List<TableSequence> LEGACY_SEQUENCES = List.of(
            new TableSequence("safety_alert_timeline", "seq_safety_alert_timeline", "pk_safety_alert_timeline"),
            new TableSequence("safety_alert_evidence", "seq_safety_alert_evidence", "pk_safety_alert_evidence"),
            new TableSequence("safety_alert_treatment", "seq_safety_alert_treatment", "pk_safety_alert_treatment"),
            new TableSequence("safety_alert_linkage", "seq_safety_alert_linkage", "pk_safety_alert_linkage"),
            new TableSequence("safety_alert_linkage_step", "seq_safety_alert_linkage_step", "pk_safety_alert_linkage_step"),
            new TableSequence("ops_event_log", "seq_ops_event_log", "pk_ops_event_log"),
            new TableSequence("ai_event_timeline", "seq_ai_event_timeline", "pk_ai_event_timeline"),
            new TableSequence("safety_fence", "seq_safety_fence", "pk_safety_fence"),
            new TableSequence("safety_fence_version", "seq_safety_fence_version", "pk_safety_fence_version"),
            new TableSequence("safety_fence_edge_sync", "seq_safety_fence_edge_sync", "pk_safety_fence_edge_sync"),
            new TableSequence("safety_rule", "seq_safety_rule", "pk_safety_rule"),
            new TableSequence("safety_rule_area", "seq_safety_rule_area", "pk_safety_rule_area"),
            new TableSequence("safety_rule_version", "seq_safety_rule_version", "pk_safety_rule_version"),
            new TableSequence("safety_rule_edge_sync", "seq_safety_rule_edge_sync", "pk_safety_rule_edge_sync"),
            new TableSequence("safety_personnel", "seq_safety_personnel", "pk_safety_personnel"),
            new TableSequence("device_camera", "seq_device_camera", "pk_device_camera"),
            new TableSequence("collision_device", "seq_collision_device", "pk_collision_device"),
            new TableSequence("edge_node", "seq_edge_node", "pk_edge_node"),
            new TableSequence("sys_team", "seq_sys_team", "pk_sys_team"),
            new TableSequence("safety_area", "seq_safety_area", "pk_safety_area"),
            new TableSequence("sys_user", "seq_sys_user", "pk_sys_user")
    );

    private final NamedParameterJdbcTemplate rawJdbcTemplate;
    private final boolean syncOnStartup;

    @Autowired
    public LegacySequenceSynchronizer(
            NamedParameterJdbcTemplate rawJdbcTemplate,
            @Value("${app.db.sequence-sync-on-startup:true}") boolean syncOnStartup) {
        this.rawJdbcTemplate = rawJdbcTemplate;
        this.syncOnStartup = syncOnStartup;
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!syncOnStartup) {
            return;
        }
        syncAllOnStartup();
    }

    /** 启动期尽力单调对齐全部存量主键序列（单表失败仅记录日志，绝不阻断服务启动）。 */
    public int syncAllOnStartup() {
        if (!isPostgresOrOpenGauss(rawJdbcTemplate)) {
            return 0;
        }
        int alignedCount = 0;
        for (TableSequence ts : LEGACY_SEQUENCES) {
            try {
                AlignmentResult res = alignSequence(rawJdbcTemplate, ts.tableName(), ts.fallbackSequenceName());
                if (res.aligned()) {
                    alignedCount++;
                }
            } catch (RuntimeException ex) {
                log.warn("启动期检查存量表 {} 主键序列 {} 失败（已跳过，不阻断启动）: {}",
                        ts.tableName(), ts.fallbackSequenceName(), ex.getMessage());
            }
        }
        if (alignedCount > 0) {
            log.info("启动期存量主键序列单调对齐完成：共修正 {} 个滞后序列（schema={}）",
                    alignedCount, ScsDatabaseSchemas.legacy());
        }
        return alignedCount;
    }

    /** 判断底层数据源是否为真实 PostgreSQL / openGauss（排除 Mockito mock 与 H2）。 */
    public static boolean isPostgresOrOpenGauss(NamedParameterJdbcTemplate rawJdbc) {
        DataSource ds = extractDataSource(rawJdbc);
        if (ds == null) {
            return false;
        }
        try (Connection conn = ds.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            String lower = product == null ? "" : product.toLowerCase(Locale.ROOT);
            return lower.contains("postgres") || lower.contains("opengauss");
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 检查并单调推进指定存量表主键序列，使其下一次 {@code nextval} 严格大于当前全表 {@code MAX(id)}。
     * 必须传入未套租户过滤的 {@code rawJdbc}，以读取跨租户全局最大主键。
     */
    public static AlignmentResult alignSequence(
            NamedParameterJdbcTemplate rawJdbc,
            String tableName,
            String fallbackSequenceName) {
        String qualifiedTable = ScsDatabaseSchemas.legacyTable(tableName);
        Long maxIdObj = rawJdbc.queryForObject(
                "SELECT COALESCE(MAX(id), 0) FROM " + qualifiedTable,
                Map.of(),
                Long.class);
        long maxId = maxIdObj == null ? 0L : maxIdObj;
        String qualifiedSeq = resolveSequenceName(rawJdbc, tableName, fallbackSequenceName);
        if (maxId <= 0L) {
            return new AlignmentResult(false, 0L, 0L, qualifiedSeq);
        }

        long nextEmit = readNextEmitValue(rawJdbc, qualifiedSeq);
        if (nextEmit > maxId) {
            return new AlignmentResult(false, maxId, nextEmit, qualifiedSeq);
        }

        // 双重检查 + PG/openGauss 咨询锁串行化同序列对齐，避免多副本并发 setval 回退
        long lockId = advisoryLockId("SCS_SEQ_ALIGN:" + qualifiedSeq);
        boolean inTx = TransactionSynchronizationManager.isActualTransactionActive();
        if (inTx) {
            rawJdbc.query("SELECT pg_catalog.pg_advisory_xact_lock(:lockId)",
                    Map.of("lockId", lockId), rs -> { });
            return advanceLocked(rawJdbc, qualifiedTable, qualifiedSeq);
        }
        return rawJdbc.getJdbcOperations().execute((org.springframework.jdbc.core.ConnectionCallback<AlignmentResult>) conn -> {
            NamedParameterJdbcTemplate pinned = new NamedParameterJdbcTemplate(
                    new org.springframework.jdbc.datasource.SingleConnectionDataSource(conn, true));
            pinned.query("SELECT pg_catalog.pg_advisory_lock(:lockId)",
                    Map.of("lockId", lockId), rs -> { });
            try {
                return advanceLocked(pinned, qualifiedTable, qualifiedSeq);
            } finally {
                try {
                    pinned.query("SELECT pg_catalog.pg_advisory_unlock(:lockId)",
                            Map.of("lockId", lockId), rs -> { });
                } catch (RuntimeException ignored) {
                }
            }
        });
    }

    private static AlignmentResult advanceLocked(NamedParameterJdbcTemplate jdbc,
                                                 String qualifiedTable,
                                                 String qualifiedSeq) {
        long latestMaxId = readMaxId(jdbc, qualifiedTable);
        long recheckedNext = readNextEmitValue(jdbc, qualifiedSeq);
        if (latestMaxId <= 0L || recheckedNext > latestMaxId) {
            return new AlignmentResult(false, latestMaxId, recheckedNext, qualifiedSeq);
        }
        Long curObj = jdbc.queryForObject(
                "SELECT nextval('" + qualifiedSeq + "'::regclass)", Map.of(), Long.class);
        long cur = curObj == null ? 0L : curObj;
        long alignedVal = cur;
        if (cur < latestMaxId) {
            Long setObj = jdbc.queryForObject(
                    "SELECT setval('" + qualifiedSeq + "'::regclass, :maxId, true)",
                    Map.of("maxId", latestMaxId),
                    Long.class);
            alignedVal = setObj == null ? latestMaxId : setObj;
        }
        log.warn("检测到存量表 {} 主键序列 {} 滞后（nextVal={} <= maxId={}），已单调对齐至 {}",
                qualifiedTable, qualifiedSeq, recheckedNext, latestMaxId, alignedVal);
        return new AlignmentResult(true, latestMaxId, alignedVal, qualifiedSeq);
    }

    private static long readMaxId(NamedParameterJdbcTemplate rawJdbc, String qualifiedTable) {
        Long maxIdObj = rawJdbc.queryForObject(
                "SELECT COALESCE(MAX(id), 0) FROM " + qualifiedTable,
                Map.of(),
                Long.class);
        return maxIdObj == null ? 0L : maxIdObj;
    }

    private static long readNextEmitValue(NamedParameterJdbcTemplate rawJdbc, String qualifiedSeq) {
        List<long[]> stateRows = rawJdbc.query(
                "SELECT last_value, CASE WHEN is_called THEN 1 ELSE 0 END FROM " + qualifiedSeq,
                Map.of(),
                (rs, rowNum) -> new long[]{rs.getLong(1), rs.getLong(2)});
        if (stateRows.isEmpty()) {
            return Long.MAX_VALUE;
        }
        long lastValue = stateRows.get(0)[0];
        boolean isCalled = stateRows.get(0)[1] == 1L;
        return isCalled ? (lastValue + 1L) : lastValue;
    }

    private static long advisoryLockId(String key) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.nio.ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * 在 PostgreSQL / openGauss 上执行带主键序列自愈的插入逻辑：
     * 若命中目标表主键 {@code id} 冲突，则仅回滚子保存点、单调对齐序列并自动重试；
     * 非主键冲突（如业务唯一键）直接原样抛出，绝不静默吞错。
     */
    public static <T> T executeWithSequenceSelfHeal(
            NamedParameterJdbcTemplate rawJdbc,
            boolean pgOrOpenGauss,
            String tableName,
            String pkConstraintName,
            String fallbackSequenceName,
            Supplier<T> action) {
        if (!pgOrOpenGauss) {
            return action.get();
        }
        DataSource ds = extractDataSource(rawJdbc);
        boolean inTx = ds != null && TransactionSynchronizationManager.isActualTransactionActive();
        for (int attempt = 1; attempt <= MAX_SELF_HEAL_ATTEMPTS; attempt++) {
            Connection txConn = null;
            Savepoint savepoint = null;
            try {
                if (inTx) {
                    txConn = DataSourceUtils.getConnection(ds);
                    if (!txConn.getAutoCommit()) {
                        savepoint = txConn.setSavepoint("scs_seq_heal_" + attempt);
                    }
                }
                T result = action.get();
                if (txConn != null && savepoint != null) {
                    releaseSavepointQuietly(txConn, savepoint);
                }
                return result;
            } catch (DuplicateKeyException ex) {
                if (!isPrimaryKeyIdCollision(ex, pkConstraintName) || attempt >= MAX_SELF_HEAL_ATTEMPTS) {
                    throw ex;
                }
                if (txConn != null && savepoint != null) {
                    rollbackToSavepoint(txConn, savepoint);
                    releaseSavepointQuietly(txConn, savepoint);
                }
                log.warn("写入 {} 命中主键序列冲突（{}，第 {}/{} 次），单调对齐序列 {} 后自动重试",
                        tableName, pkConstraintName, attempt, MAX_SELF_HEAL_ATTEMPTS, fallbackSequenceName);
                alignSequence(rawJdbc, tableName, fallbackSequenceName);
            } catch (SQLException sqlEx) {
                throw new IllegalStateException("管理主键序列自愈保存点失败 table=" + tableName, sqlEx);
            } finally {
                if (txConn != null) {
                    DataSourceUtils.releaseConnection(txConn, ds);
                }
            }
        }
        throw new IllegalStateException("主键序列自愈重试耗尽 table=" + tableName);
    }

    /** 严格判定是否为目标表主键 {@code id} 冲突，排除业务唯一键冲突（如 {@code uq_*}）。 */
    static boolean isPrimaryKeyIdCollision(DuplicateKeyException ex, String pkConstraintName) {
        if (ex == null) {
            return false;
        }
        String pkLower = pkConstraintName == null ? "" : pkConstraintName.toLowerCase(Locale.ROOT);
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            String msg = cur.getMessage();
            if (msg == null || msg.isBlank()) {
                continue;
            }
            String lower = msg.toLowerCase(Locale.ROOT);
            if (!pkLower.isEmpty() && lower.contains(pkLower)) {
                return true;
            }
            if (lower.contains("key (id)=") && !lower.contains("uq_")) {
                return true;
            }
        }
        return false;
    }

    /** 解析 {@code id} 列实际绑定的序列名（优先读取 {@code information_schema.columns.column_default}）。 */
    static String resolveSequenceName(
            NamedParameterJdbcTemplate rawJdbc,
            String tableName,
            String fallbackSequenceName) {
        String schema = ScsDatabaseSchemas.legacy();
        String cacheKey = schema + "." + tableName;
        String cached = RESOLVED_SEQUENCE_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        String resolved = null;
        try {
            List<String> defaults = rawJdbc.query(
                    "SELECT column_default FROM information_schema.columns "
                            + "WHERE table_schema = :schema AND table_name = :table AND column_name = 'id'",
                    Map.of("schema", schema, "table", tableName),
                    (rs, rowNum) -> rs.getString(1));
            if (!defaults.isEmpty() && defaults.get(0) != null) {
                resolved = parseSequenceFromDefault(defaults.get(0), schema);
            }
        } catch (RuntimeException ignored) {
            resolved = null;
        }
        if (resolved == null) {
            resolved = ScsDatabaseSchemas.legacyTable(fallbackSequenceName);
        }
        RESOLVED_SEQUENCE_CACHE.put(cacheKey, resolved);
        return resolved;
    }

    /** 清空解析缓存（供切换 Schema 的单元测试使用）。 */
    public static void clearSequenceCache() {
        RESOLVED_SEQUENCE_CACHE.clear();
    }

    static String parseSequenceFromDefault(String columnDefault, String fallbackSchema) {
        if (columnDefault == null || columnDefault.isBlank()) {
            return null;
        }
        Matcher m = NEXTVAL_DEFAULT_PATTERN.matcher(columnDefault);
        if (!m.find()) {
            return null;
        }
        String g1 = m.group(1);
        String g2 = m.group(2);
        String targetSchema;
        String targetSeq;
        if (g2 != null && !g2.isBlank()) {
            targetSchema = g1.toLowerCase(Locale.ROOT);
            targetSeq = g2.toLowerCase(Locale.ROOT);
        } else {
            targetSchema = fallbackSchema.toLowerCase(Locale.ROOT);
            targetSeq = g1.toLowerCase(Locale.ROOT);
        }
        if (!IDENTIFIER_PATTERN.matcher(targetSchema).matches()
                || !IDENTIFIER_PATTERN.matcher(targetSeq).matches()) {
            return null;
        }
        return targetSchema + "." + targetSeq;
    }

    private static DataSource extractDataSource(NamedParameterJdbcTemplate rawJdbc) {
        if (rawJdbc == null) {
            return null;
        }
        var ops = rawJdbc.getJdbcOperations();
        if (ops instanceof JdbcTemplate jt) {
            return jt.getDataSource();
        }
        return null;
    }

    private static void rollbackToSavepoint(Connection conn, Savepoint savepoint) {
        try {
            conn.rollback(savepoint);
        } catch (SQLException ex) {
            throw new IllegalStateException("回滚序列自愈保存点失败", ex);
        }
    }

    private static void releaseSavepointQuietly(Connection conn, Savepoint savepoint) {
        try {
            conn.releaseSavepoint(savepoint);
        } catch (SQLException ignored) {
        }
    }
}
