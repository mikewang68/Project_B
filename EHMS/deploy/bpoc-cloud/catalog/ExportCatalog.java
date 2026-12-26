import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;

/** H2 live-file read-only extraction. Health scores, auth, documents, history and simulation are not exported. */
class ExportCatalog {
    public static void main(String[] args) throws Exception {
        Path db = Path.of(args[0]).toRealPath();
        Path pw = Path.of(args[1]).toRealPath();
        if (!db.getFileName().toString().equals("ehm-simulation.mv.db") || !pw.getFileName().toString().equals("database.password")) {
            throw new IllegalArgumentException("Expected the local Stage 2 H2 file and its existing credential file");
        }
        String file = db.toString().replace('\\', '/').replaceFirst("\\.mv\\.db$", "");
        String jdbc = "jdbc:h2:file:" + file + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
        try (var connection = DriverManager.getConnection(jdbc, "sa", Files.readString(pw).strip());
             var statement = connection.createStatement()) {
            connection.setReadOnly(true);
            try (var rows = statement.executeQuery("select project_id,region_id,subsystem_code,aggregate_type,count(*) from ehm_sim.aggregate_store group by 1,2,3,4 order by 1,2,3,4")) {
                while (rows.next()) System.out.printf("%s %s %s %s %d%n", rows.getString(1),rows.getString(2),rows.getString(3),rows.getString(4),rows.getLong(5));
            }
            if (args.length != 3) return;
            String sql = "select aggregate_type,aggregate_id,payload from ehm_sim.aggregate_store "
                         + "where project_id='SIM_EHM' and subsystem_code='EHMS' and region_id='UNASSIGNED' "
                         + "and aggregate_type in ('asset','asset-dossier','component','measurement-point') and aggregate_id like 'CAT-%' order by 1,2";
            Map<String,Integer> counts = new TreeMap<>();
            try (var rows = statement.executeQuery(sql); BufferedWriter out = Files.newBufferedWriter(Path.of(args[2]), StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW)) {
                while (rows.next()) {
                    String kind = rows.getString(1), id = rows.getString(2);
                    if (!id.matches("CAT-[PS][0-9]{2}-[0-9]+(?:-[A-Z0-9_]+)*")) throw new IllegalStateException("Unexpected planning identifier");
                    out.write(kind + "\t" + id + "\t" + Base64.getEncoder().encodeToString(rows.getString(3).getBytes(StandardCharsets.UTF_8)) + "\n");
                    counts.merge(kind, 1, Integer::sum);
                }
            }
            System.out.println("EXPORTED_PLANNING_OBJECTS " + counts);
        }
    }
}
