package com.bproject.safety.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import com.bproject.safety.infrastructure.database.InterlockMigration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

/** Run against a fresh disposable database. Fixtures are visible across real connections. */
@EnabledIfEnvironmentVariable(named = "SCS_INTERLOCK_TEST_URL", matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class InterlockMigrationIntegrationTest {
    private DataSource source;
    private JdbcTemplate db;
    private TransactionTemplate transaction;

    @BeforeAll
    void setUp() {
        source = new DriverManagerDataSource(System.getenv("SCS_INTERLOCK_TEST_URL"),
                System.getenv("SCS_INTERLOCK_TEST_USER"), System.getenv("SCS_INTERLOCK_TEST_PASSWORD"));
        db = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        assertThat(db.queryForObject("SELECT count(*) FROM pg_catalog.pg_namespace WHERE nspname IN ('safety', 'safety_interlock')", Integer.class))
                .as("use a fresh disposable database for this integration test").isZero();
        db.execute("CREATE SCHEMA safety");
        db.execute("CREATE TABLE safety.safety_alert (legacy_id integer PRIMARY KEY)");
        db.update("INSERT INTO safety.safety_alert VALUES (17)");
    }

    @Test @Order(1)
    void rollbackRemovesDdlAndSeedTogether() {
        transaction.executeWithoutResult(tx -> {
            migrate();
            assertThat(db.queryForObject("SELECT count(*) FROM safety_interlock.spatial_object", Integer.class)).isEqualTo(10);
            tx.setRollbackOnly();
        });
        assertThat(db.queryForObject("SELECT count(*) FROM pg_catalog.pg_namespace WHERE nspname='safety_interlock'", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT legacy_id FROM safety.safety_alert", Integer.class)).isEqualTo(17);
    }

    @Test @Order(2)
    void existingUnmanagedSchemaIsRejected() {
        transaction.executeWithoutResult(tx -> {
            db.execute("CREATE SCHEMA safety_interlock");
            assertThatThrownBy(this::migrate).isInstanceOf(IllegalStateException.class).hasMessageContaining("缺少迁移记录");
            assertThat(db.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema='safety_interlock'", Integer.class)).isZero();
            tx.setRollbackOnly();
        });
    }

    @Test @Order(3)
    void concurrentInstallersImportOneCopyOfEachSignedObject() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var gate = new CountDownLatch(1);
            Callable<Void> install = () -> {
                gate.await();
                migrate();
                return null;
            };
            var first = pool.submit(install);
            var second = pool.submit(install);
            gate.countDown();
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        migrate();
        assertThat(db.queryForObject("SELECT count(*) FROM safety_interlock.schema_migration", Integer.class)).isOne();
        assertThat(db.queryForObject("""
                SELECT count(*) FROM information_schema.tables WHERE table_schema='safety_interlock'
                AND table_type='BASE TABLE' AND table_name <> 'schema_migration'
                """, Integer.class)).isEqualTo(57);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM safety_interlock.site_geometry_version g JOIN safety_interlock.site s ON s.site_id=g.site_id
                WHERE s.site_id='SITE-ZSB-01' AND s.project_id='PROJECT_B' AND s.region_id='SHEN_TIE'
                  AND g.geometry_version='CAD-ZSB-V1.1' AND g.unit_code='m' AND g.status_code='VALIDATED'
                """, Integer.class)).isOne();
        var mapper = new ObjectMapper();
        JsonNode cad = mapper.readTree(resource("CAD-ZSB-V1.1.json"));
        for (JsonNode fence : cad.required("fences")) {
            assertObject("FENCE", fence.required("fence_id").asText(), fence);
        }
        for (JsonNode camera : cad.required("cameras")) {
            assertObject("CAMERA", camera.required("camera_id").asText(), camera);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM safety_interlock.spatial_object", Integer.class)).isEqualTo(10);
        assertThat(db.queryForObject("SELECT legacy_id FROM safety.safety_alert", Integer.class)).isEqualTo(17);
    }

    @Test @Order(4)
    void rerunRejectsChangedMigrationHistory() {
        migrate();
        transaction.executeWithoutResult(tx -> {
            db.update("UPDATE safety_interlock.schema_migration SET sha256 = 'changed' WHERE version=1");
            assertThatThrownBy(this::migrate).isInstanceOf(IllegalStateException.class).hasMessageContaining("迁移记录");
            tx.setRollbackOnly();
        });
        migrate();
    }

    @Test @Order(5)
    void expiredStartAndPreviousWriterEpochAreRejected() {
        migrate();
        assertThatThrownBy(() -> transaction.executeWithoutResult(tx -> {
            loadReadyPermit();
            claim("expired", -1);
        })).rootCause().hasMessageContaining("Start claim violates");
        assertThatThrownBy(() -> transaction.executeWithoutResult(tx -> {
            loadReadyPermit();
            db.update("UPDATE safety_interlock.site SET current_writer_epoch=2 WHERE site_id='IT-SITE'");
            claim("old-epoch", 2000);
        })).rootCause().hasMessageContaining("stale site writer epoch");
    }

    @Test @Order(6)
    void simultaneousStartClaimsWaitForCommitAndOnlyOneSucceeds() throws Exception {
        migrate();
        transaction.executeWithoutResult(tx -> loadReadyPermit());
        var worker = Executors.newSingleThreadExecutor();
        try {
            var secondPid = new CompletableFuture<Long>();
            var loser = transaction.execute(tx -> {
                claim("first", 2000);
                var contender = worker.submit(() -> catchThrowable(() -> transaction.executeWithoutResult(other -> {
                    secondPid.complete(db.queryForObject("SELECT pg_backend_pid()", Long.class));
                    claim("second", 2000);
                })));
                long pid = secondPid.orTimeout(5, TimeUnit.SECONDS).join();
                await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(20)).until(() ->
                        db.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_locks WHERE pid=? AND NOT granted)", Boolean.class, pid));
                return contender;
            });
            assertThat(loser.get(5, TimeUnit.SECONDS)).isInstanceOf(DuplicateKeyException.class);
        } finally {
            worker.shutdownNow();
        }
        assertThat(db.queryForList("SELECT start_id FROM safety_interlock.start_claim", String.class)).containsExactly("first");
        db.update("UPDATE safety_interlock.start_claim SET state_code='CONSUMED' WHERE start_id='first'");
        assertThatThrownBy(() -> claim("after-consumption", 2000)).isInstanceOf(DuplicateKeyException.class);
    }

    private void loadReadyPermit() {
        new ResourceDatabasePopulator(new ClassPathResource("db/interlock/ready-permit.sql")).execute(source);
    }

    private void claim(String id, int validForMs) {
        db.update("""
                INSERT INTO safety_interlock.start_claim (start_id, permit_id, executor_source_id, start_request_id,
                    site_epoch, permit_revision, task_revision, execution_node_id, start_assessment_id, request_hash,
                    state_code, valid_until) VALUES (?, 'it-permit', 'it-executor', ?, 1, 1, 1, 'it-node',
                    '00000000-0000-0000-0000-000000000008', ?, 'AUTHORIZED', clock_timestamp() + ? * interval '1 millisecond')
                """, id, id, id, validForMs);
    }

    private void assertObject(String type, String code, JsonNode object) {
        assertThat(db.queryForObject("""
                SELECT count(*) FROM safety_interlock.spatial_object WHERE object_type=? AND object_code=?
                AND site_id='SITE-ZSB-01' AND zone_id=? AND geometry_version='CAD-ZSB-V1.1'
                AND calibration_required AND geometry_json=CAST(? AS jsonb)
                """, Integer.class, type, code, object.required("zone_code").asText(), object.toString())).as(code).isOne();
    }

    private void migrate() {
        try {
            InterlockMigration.apply(source);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String resource(String name) throws IOException {
        return new ClassPathResource("db/interlock/" + name).getContentAsString(StandardCharsets.UTF_8);
    }
}
