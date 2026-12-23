package com.bproject.safety.infrastructure.database;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import javax.sql.DataSource;
import org.postgresql.core.Parser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 一笔事务安装联锁数据模型及配套的 CAD 坐标包。 */
public final class InterlockMigration {
    private static final Logger log = LoggerFactory.getLogger(InterlockMigration.class);

    private InterlockMigration() {}

    public static void apply(DataSource source) throws IOException {
        apply(source, com.bproject.safety.config.ScsDatabaseSchemas.interlock());
    }

    public static void apply(DataSource source, String targetSchema) throws IOException {
        String schema = com.bproject.safety.config.ScsDatabaseSchemas.validateSchema(targetSchema, "interlock-schema");
        String ddl = resource("001-schema.sql");
        String seed = resource("002-site-geometry.sql");
        String cad = resource("CAD-ZSB-V1.1.json");
        String checksum = sha256(ddl + "\0" + seed + "\0" + cad);
        JdbcTemplate db = new JdbcTemplate(source);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        boolean installed = Boolean.TRUE.equals(transaction.execute(status -> {
            // 首次安装还没有版本表，使用数据库事务锁串行化并发安装。
            db.execute("SELECT pg_catalog.pg_advisory_xact_lock(1396921088, 1)");
            if (Boolean.TRUE.equals(db.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?)",
                    Boolean.class, schema))) {
                if (!Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM information_schema.tables
                                       WHERE table_schema = ? AND table_name = 'schema_migration')
                        """, Boolean.class, schema))) {
                    throw new IllegalStateException("已有 " + schema + " 模式缺少迁移记录，请核对其来源");
                }
                var saved = db.queryForList(
                        "SELECT sha256 FROM " + schema + ".schema_migration WHERE version = 1", String.class);
                if (!saved.equals(List.of(checksum))) {
                    throw new IllegalStateException("联锁迁移记录与当前发布包不符，请核对版本");
                }
                return false;
            }

            db.execute("CREATE SCHEMA " + schema);
            db.execute("SET LOCAL search_path = " + schema + ", pg_catalog, pg_temp");
            db.execute("SET LOCAL TIME ZONE 'UTC'");
            db.execute("SET LOCAL standard_conforming_strings = on");
            executeScript(db, ddl);
            db.execute("CREATE TEMP TABLE interlock_cad_seed (payload jsonb, source_hash varchar(64)) ON COMMIT DELETE ROWS");
            db.update("INSERT INTO pg_temp.interlock_cad_seed VALUES (CAST(? AS jsonb), ?)", cad, sha256(cad));
            executeScript(db, seed);
            db.execute("""
                    CREATE TABLE %s.schema_migration (
                        version integer PRIMARY KEY,
                        sha256 varchar(64) NOT NULL,
                        applied_at timestamp with time zone NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )
                    """.formatted(schema));
            db.update("INSERT INTO " + schema + ".schema_migration (version, sha256) VALUES (1, ?)", checksum);
            return true;
        }));
        log.info("联锁数据库 {} 版本 1 {}", schema, installed ? "已安装" : "已核对");
    }

    private static void executeScript(JdbcTemplate db, String script) {
        // openGauss JDBC 的扩展协议每次接收一条语句。用驱动的词法规则跳过函数体、字面量和注释。
        char[] sql = script.toCharArray();
        int start = 0;
        for (int i = 0; i < sql.length; i++) {
            switch (sql[i]) {
                case '\'' -> i = Parser.parseSingleQuotes(sql, i, true);
                case '"' -> i = Parser.parseDoubleQuotes(sql, i);
                case '$' -> i = Parser.parseDollarQuotes(sql, i);
                case '-' -> i = Parser.parseLineComment(sql, i);
                case '/' -> i = Parser.parseBlockComment(sql, i);
                case ';' -> {
                    db.execute(script.substring(start, i + 1));
                    start = i + 1;
                }
            }
        }
        String tail = script.substring(start);
        if (!tail.isBlank()) {
            db.execute(tail);
        }
    }

    private static String resource(String name) throws IOException {
        var file = new ClassPathResource("db/interlock/" + name);
        return file.getContentAsString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
