package com.bproject.ehm.asset.localcatalog;

import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.asset.domain.model.Component;
import com.bproject.ehm.asset.domain.model.DeviceDossier;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.ProjectContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LocalEquipmentCatalogImporterTest {
    @TempDir Path temp;

    @Test
    void sourceRowsCountAndPerInstanceCodesAreExplicit() {
        var catalog = ClientEquipmentCatalog.ROWS;
        assertEquals(18, catalog.size());
        var expected = Map.ofEntries(Map.entry("P01", 40), Map.entry("P02", 40), Map.entry("P03", 8),
                Map.entry("P04", 16), Map.entry("P05", 4), Map.entry("P06", 44), Map.entry("P07", 8),
                Map.entry("P08", 8), Map.entry("P09", 8), Map.entry("P10", 8), Map.entry("P11", 40),
                Map.entry("P12", 3), Map.entry("S14", 3), Map.entry("S15", 9), Map.entry("S16", 4),
                Map.entry("S17", 2), Map.entry("S18", 2), Map.entry("S19", 1));
        for (var row : catalog) assertEquals(expected.get(row.ref()), row.quantity(), row.ref());
        var instances = ClientEquipmentCatalog.instances();
        assertEquals(248, instances.stream().map(ClientEquipmentCatalog.Entry::code).distinct().count());
        assertEquals(227L, instances.stream().filter(e -> e.code().startsWith("CAT-P")).count());
        assertEquals(21L, instances.stream().filter(e -> e.code().startsWith("CAT-S")).count());
        var silo = catalog.get(0);
        assertEquals("筒仓1", silo.instance(1).displayName());
        assertEquals("筒仓40", silo.instance(40).displayName());
        assertEquals("CAT-P01-41", silo.instance(41).code());
        assertTrue(catalog.stream().noneMatch(r -> r.ref().endsWith("13")));
        assertTrue(catalog.get(4).sourceNote().contains("合计8台"));
    }

    @Test
    void writes248IndividualH2RowsAndNeverFabricatesRuntimeHistory() throws Exception {
        var fixture = fixture("catalog");
        try (var unused = ProjectContext.bind(ClientEquipmentCatalog.PROJECT)) {
            var now = Instant.now();
            fixture.store().save("asset", "SAMPLE-GT-01", Asset.create("SAMPLE-GT-01", "既有虚拟演示门机",
                    "门式起重机", "演示", null, null, now));
            fixture.store().save("sample-telemetry", "SAMPLE-GT-01:1", Map.of("retained", true));
            fixture.install();
            assertEquals(249, fixture.store().count("asset"));
            assertEquals(248, fixture.store().count("asset-dossier"));
            assertEquals(40, fixture.store().findByIdPrefix("asset", "CAT-P01-", Asset.class).size());
            assertEquals(1, fixture.store().count("sample-telemetry"));
            for (var kind : new String[]{"device-snapshot", "point-quality", "health-assessment", "alarm"})
                assertEquals(0, fixture.store().count(kind), kind);
            var points = fixture.store().findAll("measurement-point", MeasurementPoint.class);
            var profiles=fixture.store().findAll("asset-dossier",DeviceDossier.class);
            assertTrue(profiles.stream().allMatch(p->p.planningReference()!=null
                    && p.planningReference().sourceUrl().startsWith("https://")
                    && p.serialNumber().isEmpty() && p.model().isEmpty()));
            assertEquals(18,profiles.stream().map(p->p.planningReference().family()).distinct().count());
            var parts=fixture.store().findAll("component",Component.class);
            var byCode=parts.stream().collect(java.util.stream.Collectors.toMap(Component::code,Component::assetCode));
            assertTrue(points.stream().allMatch(p->p.assetCode().equals(byCode.get(p.componentCode()))));
            assertEquals(byCode.keySet(),points.stream().map(MeasurementPoint::componentCode).collect(java.util.stream.Collectors.toSet()));
            assertTrue(parts.stream().allMatch(c->c.position().contains(c.name())));
            assertFalse(points.isEmpty());
            assertTrue(points.stream().allMatch(p -> !p.enabled() && p.lowerLimit() == null
                    && p.upperLimit() == null && p.sourceProtocol().equals("未映射")));
            assertTrue(fixture.store().findAll("component", Component.class).stream().allMatch(c -> c.status().contains("未核实")));
            assertTrue(fixture.store().find("asset-dossier", "CAT-P05-04", DeviceDossier.class).orElseThrow().notes().contains("合计8台"));
            var first = fixture.store().find("asset", "CAT-P01-01", Asset.class).orElseThrow();
            fixture.store().save("asset", first.code(), first.update("验收人员已改名", first.type(), first.area(), null, null, now));
            fixture.install();
            assertEquals(249, fixture.store().count("asset"));
            assertEquals("验收人员已改名", fixture.store().find("asset", first.code(), Asset.class).orElseThrow().name());
            assertEquals(points.size(), fixture.store().count("measurement-point"));
            assertEquals(parts.size(), fixture.store().count("component"));
            assertEquals(1, fixture.store().count(LocalEquipmentCatalogImporter.BUNDLE_TYPE));
        }
    }

    @Test
    void wrongProcessTargetOrExistingIdentifierCannotCommitAnyNewRows() throws Exception {
        var fixture = fixture("guard");
        try (var unused = ProjectContext.bind(ClientEquipmentCatalog.PROJECT)) {
            fixture.environment().setProperty("server.port", "18294");
            assertThrows(IllegalStateException.class, fixture::install);
            assertEquals(0, fixture.store().count("asset"));
            fixture.environment().setProperty("server.port", "18295");
            fixture.store().save("asset", "CAT-P01-02", Asset.create("CAT-P01-02", "保留原记录", "已登记",
                    "本地", null, null, Instant.now()));
            assertThrows(IllegalStateException.class, fixture::install);
            assertEquals(1, fixture.store().count("asset"));
            assertEquals(0, fixture.store().count("asset-dossier"));
            assertEquals(0, fixture.store().count(LocalEquipmentCatalogImporter.BUNDLE_TYPE));
            assertEquals("保留原记录", fixture.store().find("asset", "CAT-P01-02", Asset.class).orElseThrow().name());
        }
    }

    @Test
    void simulationIsSeparateRepeatableAndCatchesUpAfterShutdown() throws Exception {
        var f=fixture("scheduled");
        f.install();
        var simulation=new CatalogSimulation(f.store(),f.importer(),f.transaction());
        var start=Instant.parse("2026-12-20T00:00:00Z");
        try(var scope=ProjectContext.bind("SIM_EHM")){
            f.transaction().executeWithoutResult(tx->{
                var h=simulation.advance(start);
                assertEquals(248,h.devices());
                assertEquals(2269,h.points());
                assertEquals(360,h.frames().entrySet().stream().filter(e->e.getKey().startsWith("CAT-P01-"))
                        .mapToInt(e->e.getValue().values().size()).sum());
                assertEquals(0,f.store().count("sample-telemetry"));
                assertEquals(0,f.store().count("point-quality"));
                assertEquals(1,f.store().count("alarm"));
                assertEquals(1,f.store().count("maintenance-case"));
                assertEquals(2,f.store().count("work-order"));
                assertEquals(3,f.store().count("user-task"));
                assertEquals(248,f.store().count("maintenance-plan"));
                assertEquals(248,f.store().count("inspection-task"));
                assertEquals(1,f.store().count("shift-handover"));
                assertEquals(4,f.store().count("failure-mode"));
                var local=new CatalogSimulation(f.store(),f.importer(),f.transaction()){
                    @Override public Preview preview(String code){
                        return new Preview(true,h.devices(),h.points(),0,h.frames().get(code));
                    }
                };
                var order=f.store().findAll("work-order",com.bproject.ehm.maintenance.domain.model.WorkOrder.class).get(0);
                var point=f.store().findAll("measurement-point",MeasurementPoint.class).stream()
                        .filter(x->x.assetCode().equals(order.deviceCode())).findFirst().orElseThrow();
                assertTrue(local.permitsRetest(order.orderNo(),point));
                assertFalse(local.permitsRetest("CSIM-WO-OTHER",point));
                assertFalse(local.permitsRetest("REAL-001",point));
                assertFalse(local.permitsRetest(order.orderNo(),point.archive(start)));
                assertFalse(simulation.permitsRetest(order.orderNo(),point));
                var alarm=f.store().findAll("alarm",com.bproject.ehm.alarm.domain.model.Alarm.class).get(0);
                var s=CatalogSignals.scenario(h.minute());
                double reading=h.frames().get(alarm.deviceCode()).values().get(s.point());
                assertTrue(reading>s.limit()&&alarm.summary().contains(reading+s.unit()));
                f.store().save("alarm",alarm.alarmNo(),alarm.acknowledge("human",start));
                assertEquals(h,simulation.advance(start.plusSeconds(10)));
                simulation.advance(start.plusSeconds(60));
                assertEquals(1,f.store().count("alarm"));
                assertNotNull(f.store().findAll("alarm",com.bproject.ehm.alarm.domain.model.Alarm.class).get(0).acknowledgedAt());
            });
            var restart=new CatalogSimulation(f.store(),f.importer(),f.transaction());
            f.transaction().executeWithoutResult(tx->{
                String code="CAT-P01-40-SILO-LEVEL";
                var next=restart.advance(start.plusSeconds(3600));
                assertTrue(next.frames().get("CAT-P01-40").values().containsKey(code));
                var history=restart.readHistory(code,start,start.plusSeconds(3600),2000);
                assertEquals(5,history.size());
                assertTrue(history.stream().allMatch(t->t.simulated()&&t.quality().equals("SYNTHETIC_GOOD")));
                assertEquals(3,history.stream().filter(t->t.eventId().startsWith("CATALOG-BACKFILL-")).count());
                assertTrue(history.stream().map(t->t.value()).distinct().count()>1);
                var p=f.store().find("measurement-point",code,MeasurementPoint.class).orElseThrow();
                assertFalse(p.enabled());
                f.store().save("measurement-point",code,p.archive(start));
                assertEquals(2268,restart.advance(start.plusSeconds(3660)).points());
                assertTrue(restart.readHistory(code,start,start.plusSeconds(3600),2000).isEmpty());
                assertEquals(2,f.store().count("alarm"));
                var resumed=start.plusSeconds(2*86400+1980);
                var live=restart.advance(resumed);
                var signal=CatalogSignals.scenario(live.minute());
                var event=restart.readHistory(signal.point(),resumed,resumed,1);
                assertEquals(1,event.size());
                assertTrue(event.get(0).value()>signal.limit());
                assertEquals(live.frames().get(signal.point().substring(0,10)).values().get(signal.point()),event.get(0).value());
                assertEquals(6,f.store().count("work-order"));
                assertEquals(3,f.store().count("alarm"));
                assertEquals(248,f.store().count("inspection-task"));
                assertEquals(2,f.store().count("shift-handover"));
                assertEquals(0,f.store().count("health-assessment"));
                assertEquals(0,f.store().count("device-snapshot"));
            });
        }
    }

    private Fixture fixture(String db) {
        var data = new DriverManagerDataSource("jdbc:h2:file:" + temp.resolve(db).toString().replace('\\','/')
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(data);
        jdbc.execute("CREATE SCHEMA ehm_sim");
        jdbc.execute("""
                CREATE TABLE ehm_sim.aggregate_store (
                  project_id VARCHAR(64) NOT NULL, region_id VARCHAR(64) NOT NULL, subsystem_code VARCHAR(64) NOT NULL,
                  aggregate_type VARCHAR(64) NOT NULL, aggregate_id VARCHAR(192) NOT NULL, payload TEXT NOT NULL,
                  updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                  PRIMARY KEY(project_id,region_id,subsystem_code,aggregate_type,aggregate_id))
                """);
        var store = new OpenGaussJsonStore(jdbc, new ObjectMapper().findAndRegisterModules(), "ehm_sim", "aggregate_store", false);
        var env = new MockEnvironment()
                .withProperty("ehm.project.default-id", "SIM_EHM").withProperty("ehm.persistence.adapter", "H2-local-preview")
                .withProperty("ehm.persistence.schema", "ehm_sim").withProperty("ehm.auth.mode", "local")
                .withProperty("server.address", "127.0.0.1").withProperty("server.port", "18295");
        return new Fixture(store, env, new LocalEquipmentCatalogImporter(store, jdbc, env),
                new TransactionTemplate(new DataSourceTransactionManager(data)));
    }

    private record Fixture(OpenGaussJsonStore store, MockEnvironment environment, LocalEquipmentCatalogImporter importer,
                           TransactionTemplate transaction) {
        void install() {
            transaction.executeWithoutResult(status -> {
                try {
                    importer.run(null);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        }
    }
}
