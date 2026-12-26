package com.bproject.ehm.asset.localcatalog;

import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.asset.domain.model.Component;
import com.bproject.ehm.asset.domain.model.DeviceDossier;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.ProjectContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;

/** Isolated planning seed. No public input, commissioned equipment, telemetry or operational updates. */
@org.springframework.stereotype.Component
@Profile("server & simulation-local")
@ConditionalOnProperty(name = "ehm.local-equipment-catalog.enabled", havingValue = "true")
public class LocalEquipmentCatalogImporter implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(LocalEquipmentCatalogImporter.class);
    static final String BUNDLE_TYPE = "local-equipment-catalog-bundle";
    private final OpenGaussJsonStore store;
    private final JdbcTemplate jdbc;
    private final Environment environment;

    public LocalEquipmentCatalogImporter(OpenGaussJsonStore store, JdbcTemplate jdbc, Environment environment) {
        this.store = store;
        this.jdbc = jdbc;
        this.environment = environment;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void run(ApplicationArguments args) throws Exception {
        requirePreview();
        try (var unused = ProjectContext.bind(ClientEquipmentCatalog.PROJECT)) {
            var prior = store.find(BUNDLE_TYPE, ClientEquipmentCatalog.VERSION, Receipt.class);
            if (prior.isPresent()) {
                if (store.find("local-catalog-design", "REFERENCE-V2", Receipt.class).isEmpty()) {
                    enrich(ClientEquipmentCatalog.instances(), prior.get().installedAt());
                }
                return;
            }
            var entries = ClientEquipmentCatalog.instances();
            checkIdentifiers(entries);
            var now = Instant.now();
            int components = 0;
            int points = 0;
            for (var entry : entries) {
                var row = entry.row();
                var code = entry.code();
                add("asset", code, Asset.create(code, entry.displayName(), row.type(), row.area(),
                        null, "待分配", now));
                var notes = "设计清单 " + row.ref() + "，本行序号 " + entry.sequence()
                        + "，数据仅供本地逐台建档。"
                        + (row.requirement().isBlank() ? "" : "截图规格：" + row.requirement() + "。")
                        + row.sourceNote()
                        + " 未采购/未接入；BOM、禁用测点及采集周期字段仅为工程占位，不是现场配置、阈值或读数。";
                add("asset-dossier", code, new DeviceDossier(code, "", "", "", "",
                        row.area(), "", notes, null, List.of(), 1L, now));
                for (var part : row.parts()) {
                    String componentCode = code + "-" + part.suffix();
                    add("component", componentCode, Component.create(componentCode, code, null, part.label(), "规划部件",
                            "待确认", "待确认", "待确认", "待确认", "待供货核对", null, "规划 / 未核实", now));
                    components++;
                    for (var point : part.points()) {
                        String pointCode = componentCode + "-" + point.suffix();
                        add("measurement-point", pointCode, MeasurementPoint.create(pointCode, code, componentCode,
                                point.label(), point.label(), point.unit(), "未映射", "待确认（未接入）",
                                60, null, null, false, now));
                        points++;
                    }
                }
            }
            var receipt = new Receipt(entries.size(), components, points, now);
            add(BUNDLE_TYPE, ClientEquipmentCatalog.VERSION, receipt);
            LOG.info("Local planning catalog installed: {} assets, {} planned components, {} disabled points",
                    receipt.assets(), receipt.components(), receipt.disabledPoints());
            enrich(entries, now);
        }
    }

    private void enrich(List<ClientEquipmentCatalog.Entry> entries, Instant originalImport) {
        var now = Instant.now();
        int assets=0, parts=0, points=0;
        for (var entry : entries) {
            var row = entry.row();
            String code = entry.code();
            var asset = store.find("asset", code, Asset.class).orElse(null);
            var dossier = store.find("asset-dossier", code, DeviceDossier.class).orElse(null);
            if (asset == null || asset.archived() || dossier == null || !code.equals(dossier.assetCode())
                    || !row.type().equals(asset.type()) || dossier.planningReference()!=null) continue;
            var reference = EquipmentReferences.forRow(row);
            var position = row.area().equals(dossier.processPosition()) ? "规划位置 · "+reference.station()
                    : dossier.processPosition();
            var notes = dossier.notes();
            if (dossier.version()==1 && originalImport.equals(dossier.updatedAt()) && notes.startsWith("设计清单 ")) {
                notes = "清单 "+row.ref()+" · 第 "+entry.sequence()+" 台。"+row.sourceNote();
            }
            var updated = new DeviceDossier(code, dossier.manufacturer(), dossier.model(), dossier.serialNumber(),
                    dossier.commissionedOn(), position, dossier.externalCode(), notes, dossier.maintenanceBasis(),
                    dossier.documents(), dossier.version()+1, now, reference);
            store.saveVersioned("asset-dossier", code, updated, dossier.version());
            assets++;
            for (var part : row.parts()) {
                var component = store.find("component", code+"-"+part.suffix(), Component.class).orElse(null);
                if (component==null || component.archived() || !code.equals(component.assetCode())
                        || !originalImport.equals(component.updatedAt()) || !"待供货核对".equals(component.position())) continue;
                store.save("component",component.code(),component.update(component.parentCode(),component.name(),
                        "规划部件 · "+row.type(),component.manufacturer(),component.model(),component.serialNumber(),
                        component.criticality(),reference.station()+" / "+part.label(),component.installedOn(),component.status(),now));
            }
            for (var part : ClientEquipmentCatalog.additions(row)) {
                String partCode = code+"-"+part.suffix();
                add("component", partCode, Component.create(partCode, code, null, part.label(),
                        "规划部件 · "+row.type(), null, null, null, "待确认",
                        reference.station()+" / "+part.label(), null, "规划 / 未核实", now));
                parts++;
                for (var point : part.points()) {
                    String id = partCode+"-"+point.suffix();
                    add("measurement-point",id,MeasurementPoint.create(id, code, partCode, point.label(), point.label(),
                            point.unit(), "未映射", "待确认（未接入）",60,null,null,false,now));
                    points++;
                }
            }
        }
        add("local-catalog-design","REFERENCE-V2",new Receipt(assets, parts, points, now));
        LOG.info("Local reference models: {} dossiers, {} extra components, {} extra planned points",assets,parts,points);
    }

    void requirePreview() {
        var configured = ClientEquipmentCatalog.PROJECT.equals(environment.getProperty("ehm.project.default-id"))
                && "H2-local-preview".equals(environment.getProperty("ehm.persistence.adapter"))
                && "ehm_sim".equals(environment.getProperty("ehm.persistence.schema"))
                && "local".equals(environment.getProperty("ehm.auth.mode"))
                && "127.0.0.1".equals(environment.getProperty("server.address"))
                && "18295".equals(environment.getProperty("server.port"));
        if (!configured) throw new IllegalStateException("Equipment catalog is restricted to the Stage 2 loopback preview");
        boolean actualFileH2 = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection -> {
            var meta = connection.getMetaData();
            var url = meta.getURL();
            return "H2".equals(meta.getDatabaseProductName()) && url != null && url.startsWith("jdbc:h2:file:");
        }));
        if (!actualFileH2) throw new IllegalStateException("Equipment catalog requires the isolated local H2 file database");
    }

    private void checkIdentifiers(List<ClientEquipmentCatalog.Entry> entries) {
        var unique = new HashSet<String>();
        for (var entry : entries) {
            if (!unique.add(entry.code())) throw new IllegalStateException("Duplicate local catalog asset code");
        }
        if (entries.size() != 248) throw new IllegalStateException("Unexpected revision or incomplete equipment list");
    }

    private void add(String kind, String code, Object value) {
        // Never attach planned children to an unrelated or user-edited pre-existing asset.
        // Roll back the transaction on any collision, rather than making a partial or mixed catalog.
        if (!store.insertIfAbsent(kind, code, value))
            throw new IllegalStateException("Existing catalog identifier; local import stopped without overwriting: " + code);
    }

    record Receipt(int assets, int components, int disabledPoints, Instant installedAt) {}
}
