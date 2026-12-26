import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Properties;

/** One transaction, insert-only into PROJECT_B/EHMS_DEMO. No production/demo-history edits. */
class ImportPlanningCatalog {
    static final String PROJECT = "PROJECT_B", REGION = "EHMS_DEMO", SUBSYSTEM = "EHMS";
    static final String SHA = "ef47466eb648010fe978aac6d5b9cef0bfb67f8e7a4eee4c403ad440433c2766";
    static final String BATCH = "PLANNING-CATALOG-20261226-" + SHA.substring(0, 12);
    static final Map<String,Integer> EXPECTED = Map.of("asset",248,"asset-dossier",248,"component",1742,"measurement-point",2269);
    record Row(String kind, String key, String payload) {}

    static int site(Connection db) throws SQLException {
        try (var s = db.createStatement(); var r = s.executeQuery("select count(*) from common.region where project_id='PROJECT_B' and region_id='EHMS_DEMO' and site_id='SITE_EHMS_DEMO' and enabled=true")) {
            r.next(); return r.getInt(1);
        }
    }

    static void bind(java.sql.PreparedStatement s, Row x) throws SQLException {
        s.setString(1, x.kind()); s.setString(2, x.key());
    }

    static void main0(String[] args) throws Exception {
        if (args.length != 2 || !(args[0].equals("--plan") || args[0].equals("--apply")) || !"bpoc_ehms_app".equals(System.getenv("PGUSER"))) throw new IllegalArgumentException("Only reviewed EHMS planning migration is supported");
        boolean apply = args[0].equals("--apply");
        byte[] data = Files.readAllBytes(Path.of(args[1]));
        if (!SHA.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)))) throw new IllegalArgumentException("Catalog fingerprint changed");
        var counts = new HashMap<String,Integer>();
        var source = new ArrayList<Row>();
        for (String line : new String(data, StandardCharsets.UTF_8).split("\n")) {
            String[] fields = line.stripTrailing().split("\t", 3);
            if (fields.length != 3 || !EXPECTED.containsKey(fields[0]) || !fields[1].matches("CAT-[PS][0-9]{2}-[0-9]{2}([-A-Z0-9_]+)?")) throw new IllegalArgumentException("Unexpected catalog row");
            counts.merge(fields[0], 1, Integer::sum);
            source.add(new Row(fields[0], fields[1], new String(Base64.getDecoder().decode(fields[2]),StandardCharsets.UTF_8)));
        }
        if (!EXPECTED.equals(counts)) throw new IllegalArgumentException("Expected 4507 planning rows");
        Class.forName("org.postgresql.Driver");
        Properties props = new Properties();
        props.setProperty("user", System.getenv("PGUSER")); props.setProperty("password", System.getenv("PGPASSWORD"));
        props.setProperty("connectTimeout", "10"); props.setProperty("socketTimeout", "30");
        String jdbc = System.getenv("EHMS_MIGRATION_JDBC_URL");
        if (jdbc == null || !jdbc.matches("jdbc:postgresql://[A-Za-z0-9.-]+:[0-9]{1,5}/bpoc_integrated_v10(?:\\?sslmode=(?:require|verify-ca|verify-full))?")) {
            throw new IllegalArgumentException("Supply the approved integrated database endpoint without credentials in the URL");
        }
        try (var db = DriverManager.getConnection(jdbc, props)) {
            db.setReadOnly(!apply); db.setAutoCommit(false);
            db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try {
                if (site(db) != 1) throw new IllegalStateException("Missing enabled dedicated EHMS demo site");
                String lookup = "select region_id,payload from ehms.aggregate_store where project_id='PROJECT_B' and subsystem_code='EHMS' and aggregate_type in ('asset','asset-dossier','component','measurement-point') and aggregate_id like 'CAT-%'";
                // Keep project-wide key uniqueness: do not attach another region's catalog object to this cohort.
                int present = 0;
                var wanted = new HashMap<String,String>();
                for (Row x : source) if (wanted.put(x.kind()+"\t"+x.key(), x.payload()) != null) throw new IllegalArgumentException("Duplicate catalog key");
                try (var s = db.createStatement(); var r = s.executeQuery(lookup.replace("region_id,payload", "region_id,aggregate_type,aggregate_id,payload"))) {
                    while (r.next()) {
                        String expected = wanted.get(r.getString(2)+"\t"+r.getString(3));
                        if (expected == null || !REGION.equals(r.getString(1)) || !expected.equals(r.getString(4))) throw new IllegalStateException("Existing CAT record differs; no overwrite");
                        present++;
                    }
                }
                if (present != 0 && present != source.size()) throw new IllegalStateException("Partial existing CAT cohort; no merge");
                System.out.printf("EHMS_CATALOG_PLAN project=%s region=%s new=%s existing=%d%n", PROJECT, REGION, counts, present);
                if (!apply || present == source.size()) {
                    db.rollback();
                    System.out.println(present == source.size() ? "EHMS_CATALOG_ALREADY_IDENTICAL_NO_CHANGE" : "EHMS_CATALOG_PLAN_OK_NO_CHANGE");
                    return;
                }
                try (var s = db.createStatement(); var r = s.executeQuery("select count(*) from pg_trigger where tgrelid='ehms.aggregate_store'::regclass and not tgisinternal")) {
                    r.next(); if (r.getInt(1) != 0) throw new IllegalStateException("Unreviewed table triggers would run, no import");
                }
                String insert = "insert into ehms.aggregate_store(project_id,region_id,subsystem_code,aggregate_type,aggregate_id,payload,updated_at) values ('PROJECT_B','EHMS_DEMO','EHMS',?,?,?,CURRENT_TIMESTAMP)";
                try (var s = db.prepareStatement(insert)) {
                    int staged = 0;
                    for (Row x : source) {
                        bind(s,x); s.setString(3,x.payload()); s.addBatch();
                        if (++staged%250 == 0) s.executeBatch();
                    }
                    s.executeBatch();
                    s.setString(1,"catalog-migration-receipt"); s.setString(2,BATCH);
                    s.setString(3,"{\"batch\":\""+BATCH+"\",\"projectId\":\"PROJECT_B\",\"regionId\":\"EHMS_DEMO\",\"sha256\":\""+SHA+"\",\"assets\":248,\"dossiers\":248,\"components\":1742,\"points\":2269,\"source\":\"LOCAL_H2_PLANNING_CATALOG\"}");
                    if (s.executeUpdate() != 1) throw new IllegalStateException("No migration receipt inserted");
                }
                var observed = new HashMap<String,Integer>();
                try (var s = db.createStatement(); var r = s.executeQuery("select aggregate_type,count(*) from ehms.aggregate_store where project_id='PROJECT_B' and region_id='EHMS_DEMO' and subsystem_code='EHMS' and aggregate_id like 'CAT-%' group by 1")) {
                    while (r.next()) observed.put(r.getString(1),r.getInt(2));
                }
                if (!EXPECTED.equals(observed)) throw new IllegalStateException("Target verification count differs");
                db.commit();
                System.out.printf("EHMS_CATALOG_IMPORTED %s %s%n", BATCH, observed);
            } catch (Exception failure) {
                db.rollback(); throw failure;
            }
        }
    }

    public static void main(String[] args) {
        try { main0(args); }
        catch (SQLException e) { System.err.println("EHMS_CATALOG_STOPPED JDBC_SQLSTATE="+e.getSQLState()); System.exit(2); }
        catch (Exception e) { System.err.println("EHMS_CATALOG_STOPPED "+e.getClass().getSimpleName()+": "+e.getMessage()); System.exit(3); }
    }
}
