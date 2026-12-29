package com.bproject.safety.infrastructure.database;

import com.bproject.safety.infrastructure.health.InfrastructureProbe;
import com.bproject.safety.infrastructure.health.ProbeResult;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** openGauss 连接探针：执行 SELECT 1 验证连接池与数据库可用性。 */
@Component
public class DatabaseProbe implements InfrastructureProbe {

    public record ProbeSnapshot(ProbeResult result, Instant checkedAt, long latencyMs) {}

    private final JdbcTemplate jdbcTemplate;
    private volatile ProbeSnapshot lastSnapshot;

    public DatabaseProbe(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public String componentName() {
        return "database";
    }

    /** 最近一次探针执行快照（纯内存 O(1) 只读，不发起阻塞 SQL 查询）。 */
    public ProbeSnapshot lastSnapshot() {
        return lastSnapshot;
    }

    @Override
    public ProbeResult probe() {
        long startNs = System.nanoTime();
        ProbeResult result;
        try {
            Integer one = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            if (Integer.valueOf(1).equals(one)) {
                result = ProbeResult.up("openGauss SELECT 1 OK");
            } else {
                result = ProbeResult.down("unexpected SELECT 1 result: " + one);
            }
        } catch (RuntimeException ex) {
            result = ProbeResult.down(rootCause(ex));
        }
        long elapsedMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        this.lastSnapshot = new ProbeSnapshot(result, Instant.now(), elapsedMs);
        return result;
    }

    private String rootCause(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getClass().getSimpleName() + ": " + cur.getMessage();
    }
}
