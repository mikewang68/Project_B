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
        boolean hasWarehouse = warehouseCode != null && !warehouseCode.isBlank();
        boolean hasLocationCodes = locationCodes != null && !locationCodes.isEmpty();
        String sql = buildQuerySql(hasWarehouse, hasLocationCodes, includeZero);

        var spec = jdbc.sql(sql)
                .param("projectId", projectId)
                .param("regionId", regionId);
        if (hasWarehouse) {
            spec = spec.param("warehouseCode", warehouseCode);
        }
        if (hasLocationCodes) {
            spec = spec.param("locationCodes", locationCodes);
        }
        return spec.query(DtsInventoryModels.BalanceRow.class).list();
    }

    static String buildQuerySql(boolean hasWarehouse, boolean hasLocationCodes, boolean includeZero) {
        StringBuilder sql = new StringBuilder("""
                WITH slot_bal AS (
                    SELECT b.company_id,
                           b.warehouse_id,
                           b.location_id,
                           SUM(b.available_qty) AS available_qty,
                           SUM(b.allocated_qty) AS allocated_qty,
                           SUM(b.frozen_qty) AS frozen_qty,
                           SUM(COALESCE(sw.weight_kg, 0)) AS serial_weight_kg,
                           MIN(g.code) AS min_good_code,
                           COUNT(DISTINCT g.code) AS good_code_cnt,
                           MIN(g.name) AS min_good_name,
                           COUNT(DISTINCT g.name) AS good_name_cnt,
                           MAX(g.unit) AS good_unit,
                           MIN(NULLIF(NULLIF(TRIM(b.batch_code), ''), '-')) AS min_batch_code,
                           COUNT(DISTINCT NULLIF(NULLIF(TRIM(b.batch_code), ''), '-')) AS batch_cnt,
                           MAX(b.updated_at) AS max_bal_updated_at
                      FROM inv_balance b
                      LEFT JOIN wms_good g ON g.id = b.good_id
                      LEFT JOIN (
                          SELECT balance_id, SUM(weight_kg) AS weight_kg
                            FROM inv_serial
                           WHERE state = 'ACTIVE'
                           GROUP BY balance_id
                      ) sw ON sw.balance_id = b.id
                     WHERE (b.available_qty + b.allocated_qty + b.frozen_qty) > 0
                     GROUP BY b.company_id, b.warehouse_id, b.location_id
                )
                SELECT warehouse_code,
                       location_code,
                       location_kind,
                       location_status,
                       max_weight_kg,
                       batch_code,
                       good_code,
                       good_name,
                       good_unit,
                       available_qty,
                       allocated_qty,
                       frozen_qty,
                       serial_weight_kg,
                       updated_at
                  FROM (
                    SELECT w.id AS sort_wh_id,
                           1 AS sort_group,
                           COALESCE(l.operation_order, 0) AS sort_ord,
                           l.code AS sort_code,
                           w.code AS warehouse_code,
                           l.code AS location_code,
                           l.location_kind,
                           l.status AS location_status,
                           l.max_weight_kg,
                           CASE WHEN sb.batch_cnt = 1 THEN sb.min_batch_code ELSE NULL END AS batch_code,
                           CASE WHEN sb.good_code_cnt = 1 THEN sb.min_good_code ELSE NULL END AS good_code,
                           CASE WHEN sb.good_name_cnt = 1 THEN sb.min_good_name
                                WHEN sb.good_name_cnt > 1 THEN '混合散料'
                                ELSE NULL END AS good_name,
                           sb.good_unit,
                           COALESCE(sb.available_qty, 0) AS available_qty,
                           COALESCE(sb.allocated_qty, 0) AS allocated_qty,
                           COALESCE(sb.frozen_qty, 0) AS frozen_qty,
                           COALESCE(sb.serial_weight_kg, 0) AS serial_weight_kg,
                           COALESCE(sb.max_bal_updated_at, l.updated_at) AS updated_at
                      FROM wms_warehouse w
                      JOIN wms_location l ON l.warehouse_id = w.id AND l.company_id = w.company_id
                      LEFT JOIN wms_work_area a ON a.id = l.work_area_id AND a.deleted_at IS NULL
                      LEFT JOIN slot_bal sb
                             ON sb.location_id = l.id
                            AND sb.warehouse_id = w.id
                            AND sb.company_id = w.company_id
                     WHERE w.status = 'ENABLED'
                       AND w.deleted_at IS NULL
                       AND l.status = 'ENABLED'
                       AND l.deleted_at IS NULL
                       AND w.project_id = :projectId
                       AND w.region_id = :regionId
                """);
        if (hasWarehouse) {
            sql.append("       AND w.code = :warehouseCode\n");
        }
        if (hasLocationCodes) {
            sql.append("       AND l.code IN (:locationCodes)\n");
            sql.append("       AND NOT (COALESCE(a.area_kind, '') = 'STEEL_SPAN' AND l.code = a.code)\n");
        } else {
            sql.append("       AND (l.location_kind = 'SILO' OR (l.location_kind = 'STEEL_STORAGE' AND COALESCE(a.area_kind, '') <> 'STEEL_SPAN'))\n");
        }
        if (!includeZero) {
            sql.append("       AND sb.location_id IS NOT NULL\n");
        }

        sql.append("""
                    UNION ALL
                    SELECT w.id AS sort_wh_id,
                           2 AS sort_group,
                           0 AS sort_ord,
                           a.code AS sort_code,
                           w.code AS warehouse_code,
                           a.code AS location_code,
                           'STEEL_STORAGE' AS location_kind,
                           a.status AS location_status,
                           SUM(COALESCE(l.max_weight_kg, 0)) AS max_weight_kg,
                           CASE WHEN COUNT(DISTINCT sb.min_batch_code) = 1 AND MAX(COALESCE(sb.batch_cnt, 0)) = 1
                                THEN MIN(sb.min_batch_code) ELSE NULL END AS batch_code,
                           CASE WHEN COUNT(DISTINCT sb.min_good_code) = 1 AND MAX(COALESCE(sb.good_code_cnt, 0)) = 1
                                THEN MIN(sb.min_good_code)
                                WHEN COUNT(sb.location_id) > 0 THEN 'STEEL-MIX'
                                ELSE NULL END AS good_code,
                           CASE WHEN COUNT(DISTINCT sb.min_good_name) = 1 AND MAX(COALESCE(sb.good_name_cnt, 0)) = 1
                                THEN MIN(sb.min_good_name)
                                WHEN COUNT(sb.location_id) > 0 THEN '螺纹钢/盘条'
                                ELSE NULL END AS good_name,
                           MAX(sb.good_unit) AS good_unit,
                           COALESCE(SUM(sb.available_qty), 0) AS available_qty,
                           COALESCE(SUM(sb.allocated_qty), 0) AS allocated_qty,
                           COALESCE(SUM(sb.frozen_qty), 0) AS frozen_qty,
                           COALESCE(SUM(sb.serial_weight_kg), 0) AS serial_weight_kg,
                           COALESCE(MAX(sb.max_bal_updated_at), MAX(l.updated_at), a.updated_at) AS updated_at
                      FROM wms_warehouse w
                      JOIN wms_work_area a ON a.warehouse_id = w.id AND a.company_id = w.company_id
                      JOIN wms_location l ON l.work_area_id = a.id AND l.warehouse_id = w.id AND l.company_id = w.company_id
                      LEFT JOIN slot_bal sb
                             ON sb.location_id = l.id
                            AND sb.warehouse_id = w.id
                            AND sb.company_id = w.company_id
                     WHERE w.status = 'ENABLED'
                       AND w.deleted_at IS NULL
                       AND a.status = 'ENABLED'
                       AND a.deleted_at IS NULL
                       AND a.area_kind = 'STEEL_SPAN'
                       AND l.location_kind = 'STEEL_STORAGE'
                       AND l.status = 'ENABLED'
                       AND l.deleted_at IS NULL
                       AND w.project_id = :projectId
                       AND w.region_id = :regionId
                """);
        if (hasWarehouse) {
            sql.append("       AND w.code = :warehouseCode\n");
        }
        if (hasLocationCodes) {
            sql.append("       AND a.code IN (:locationCodes)\n");
        }
        sql.append("     GROUP BY w.id, w.code, a.id, a.code, a.status, a.updated_at\n");
        if (!includeZero) {
            sql.append("    HAVING (COALESCE(SUM(sb.available_qty), 0) + COALESCE(SUM(sb.allocated_qty), 0) + COALESCE(SUM(sb.frozen_qty), 0)) > 0\n");
        }
        sql.append("""
                ) aggregated
                 ORDER BY sort_wh_id, sort_group, sort_ord, sort_code
                """);
        return sql.toString();
    }
}
