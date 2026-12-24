package com.mt.wms.dts;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class DtsInventoryRepository {
    private final JdbcClient jdbc;

    DtsInventoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<DtsInventoryModels.BalanceRow> queryBalances(String projectId, String regionId, String warehouseCode,
                                                      List<String> locationCodes, boolean includeZero) {
        StringBuilder sql = new StringBuilder("""
                SELECT w.code AS warehouse_code,
                       l.code AS location_code,
                       l.location_kind,
                       l.status AS location_status,
                       l.max_weight_kg,
                       b.batch_code,
                       g.code AS good_code,
                       g.name AS good_name,
                       g.unit AS good_unit,
                       COALESCE(b.available_qty, 0) AS available_qty,
                       COALESCE(b.allocated_qty, 0) AS allocated_qty,
                       COALESCE(b.frozen_qty, 0) AS frozen_qty,
                       COALESCE(sw.weight_kg, 0) AS serial_weight_kg,
                       COALESCE(b.updated_at, l.updated_at) AS updated_at
                  FROM wms_warehouse w
                  JOIN wms_location l ON l.warehouse_id = w.id AND l.company_id = w.company_id
                  LEFT JOIN inv_balance b
                         ON b.location_id = l.id
                        AND b.warehouse_id = w.id
                        AND b.company_id = w.company_id
                        AND (b.available_qty + b.allocated_qty + b.frozen_qty) > 0
                  LEFT JOIN wms_good g ON g.id = b.good_id
                  LEFT JOIN (
                      SELECT balance_id, SUM(weight_kg) AS weight_kg
                        FROM inv_serial
                       WHERE state = 'ACTIVE'
                       GROUP BY balance_id
                  ) sw ON sw.balance_id = b.id
                 WHERE w.status = 'ENABLED'
                   AND l.status = 'ENABLED'
                   AND w.project_id = :projectId
                   AND w.region_id = :regionId
                """);

        if (warehouseCode != null && !warehouseCode.isBlank()) {
            sql.append(" AND w.code = :warehouseCode");
        }
        if (locationCodes != null && !locationCodes.isEmpty()) {
            sql.append(" AND l.code IN (:locationCodes)");
        } else {
            sql.append(" AND l.location_kind IN ('SILO', 'STEEL_STORAGE')");
        }
        if (!includeZero) {
            sql.append(" AND b.id IS NOT NULL");
        }
        sql.append(" ORDER BY w.id, l.operation_order, l.code, b.batch_code NULLS LAST");

        var spec = jdbc.sql(sql.toString())
                .param("projectId", projectId)
                .param("regionId", regionId);
        if (warehouseCode != null && !warehouseCode.isBlank()) {
            spec = spec.param("warehouseCode", warehouseCode);
        }
        if (locationCodes != null && !locationCodes.isEmpty()) {
            spec = spec.param("locationCodes", locationCodes);
        }
        return spec.query(DtsInventoryModels.BalanceRow.class).list();
    }
}
