package com.mt.wms.panel;

import com.mt.wms.auth.TenantContextService;
import com.mt.wms.auth.WmsPrincipal;
import com.mt.wms.common.api.ApiResponse;
import com.mt.wms.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.mt.wms.panel.PanelRules.Bundle;
import static com.mt.wms.panel.PanelRules.Location;
import static com.mt.wms.panel.PanelRules.Lot;

/**
 * Production read-only silo & steel-bay board backed by canonical integrated DB tables
 * (wms_location, wms_work_area, wms_silo, wms_silo_state, inv_balance, inv_serial, inv_transaction).
 * Active whenever the local simulation "panel" profile is not enabled; exposes no mutation endpoints.
 */
@RestController
@Profile("!panel")
@RequestMapping("/api/v1/panels")
public class SharedPanelController {
    private static final BigDecimal THOUSAND = new BigDecimal("1000");

    private final JdbcClient db;
    private final TenantContextService tenants;

    SharedPanelController(JdbcClient db, TenantContextService tenants) {
        this.db = db;
        this.tenants = tenants;
    }

    public record Good(String code, String name, String spec) {}
    public record Event(String location, String doc, String kind, BigDecimal delta, String unit, String time, String note) {}
    public record Run(long id, String mode, String who, String time, String input, String result) {}
    public record Board(long revision, List<Location> places, List<Good> goods, List<Event> events,
                        List<Run> history, boolean liveMode) {}

    @GetMapping
    @PreAuthorize("hasAuthority('inventory:read')")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApiResponse<Board> board(@AuthenticationPrincipal WmsPrincipal user, HttpSession session, HttpServletRequest req) {
        var tenant = tenants.current(user, session);
        long companyId = user.companyId();
        long warehouseId = tenant.currentWarehouse().id();
        long ownerId = tenant.currentOwner().id();

        List<Location> places = loadPlaces(companyId, warehouseId, ownerId);
        if (places.isEmpty()) {
            return ok(new Board(0, List.of(), List.of(), List.of(), List.of(), true), req);
        }

        List<Good> goods = db.sql("""
                SELECT code, name, COALESCE(specification, '')
                  FROM wms_good
                 WHERE company_id = ? AND owner_id = ? AND status = 'ENABLED' AND deleted_at IS NULL
                 ORDER BY code
                """).params(companyId, ownerId)
                .query((r, i) -> new Good(r.getString(1), r.getString(2), r.getString(3)))
                .list();

        List<Event> events = db.sql("""
                SELECT l.code, t.operation_code, t.transaction_type, t.quantity_change, g.unit,
                       CAST(extract(epoch FROM t.created_at) * 1000 AS BIGINT), COALESCE(t.remark, '')
                  FROM inv_transaction t
                  JOIN wms_location l ON l.id = t.location_id
                  JOIN wms_good g ON g.id = t.good_id
                 WHERE t.company_id = ? AND t.warehouse_id = ? AND t.owner_id = ?
                   AND l.location_kind IN ('SILO', 'STEEL_STORAGE')
                 ORDER BY t.id DESC
                 LIMIT 200
                """).params(companyId, warehouseId, ownerId)
                .query((r, i) -> new Event(
                        r.getString(1), r.getString(2), r.getString(3),
                        r.getBigDecimal(4), r.getString(5),
                        Long.toString(r.getLong(6)), r.getString(7)))
                .list();

        return ok(new Board(1L, places, goods, events, List.of(), true), req);
    }

    List<Location> loadPlaces(long companyId, long warehouseId, long ownerId) {
        var labels = new HashMap<Long, List<Bundle>>();
        db.sql("""
                SELECT balance_id, serial_code, weight_kg
                  FROM inv_serial
                 WHERE company_id = ? AND warehouse_id = ? AND owner_id = ? AND state = 'ACTIVE'
                 ORDER BY serial_code
                """).params(companyId, warehouseId, ownerId)
                .query((r, i) -> {
                    labels.computeIfAbsent(r.getLong(1), k -> new ArrayList<>())
                            .add(new Bundle(r.getString(2), r.getBigDecimal(3)));
                    return true;
                }).list();

        var lots = new HashMap<Long, List<Lot>>();
        db.sql("""
                SELECT b.id, b.location_id, l.location_kind, g.code, g.name, COALESCE(g.specification, ''),
                       g.unit, b.batch_code, b.available_qty, b.frozen_qty, b.allocated_qty
                  FROM inv_balance b
                  JOIN wms_good g ON g.id = b.good_id
                  JOIN wms_location l ON l.id = b.location_id
                 WHERE b.company_id = ? AND b.warehouse_id = ? AND b.owner_id = ?
                   AND (b.available_qty + b.frozen_qty + b.allocated_qty) > 0
                 ORDER BY b.id
                """).params(companyId, warehouseId, ownerId)
                .query((r, i) -> {
                    long balanceId = r.getLong(1);
                    long locationId = r.getLong(2);
                    boolean isSilo = "SILO".equals(r.getString(3));
                    String unit = r.getString(7);
                    BigDecimal avail = normalizeLotQty(r.getBigDecimal(9), unit, isSilo);
                    BigDecimal frozen = normalizeLotQty(r.getBigDecimal(10), unit, isSilo);
                    BigDecimal alloc = normalizeLotQty(r.getBigDecimal(11), unit, isSilo);
                    lots.computeIfAbsent(locationId, k -> new ArrayList<>())
                            .add(new Lot(
                                    r.getString(4), r.getString(5), r.getString(6), r.getString(8),
                                    avail, frozen, alloc, labels.getOrDefault(balanceId, List.of())));
                    return true;
                }).list();

        return db.sql("""
                SELECT l.id,
                       l.code,
                       COALESCE(l.operation_order, 0) AS operation_order,
                       l.location_kind,
                       a.code AS area_code,
                       a.bridge_equipment_code,
                       (l.status = 'ENABLED' AND a.status = 'ENABLED') AS enabled,
                       COALESCE(l.max_weight_kg, 0) AS max_weight_kg,
                       l.remark,
                       COALESCE(s.phase, 1) AS phase,
                       st.feeding,
                       st.discharging,
                       st.fault_state,
                       CAST(extract(epoch FROM COALESCE(st.updated_at, l.updated_at)) * 1000 AS BIGINT) AS updated_ms
                  FROM wms_location l
                  JOIN wms_work_area a ON a.id = l.work_area_id
                  LEFT JOIN wms_silo s ON s.location_id = l.id
                  LEFT JOIN wms_silo_state st ON st.silo_id = l.id
                 WHERE l.company_id = ?
                   AND l.warehouse_id = ?
                   AND l.deleted_at IS NULL
                   AND a.deleted_at IS NULL
                   AND NOT (COALESCE(a.area_kind,'')='STEEL_SPAN' AND l.status='DISABLED'
                     AND COALESCE(l.remark,'') LIKE '[SYS-LAYOUT-%'
                     AND NOT EXISTS (SELECT 1 FROM inv_balance ib WHERE ib.location_id=l.id
                            AND (ib.available_qty<>0 OR ib.allocated_qty<>0 OR ib.frozen_qty<>0)))
                   AND (l.location_kind IN ('SILO', 'STEEL_STORAGE')
                        OR s.location_id IS NOT NULL
                        OR a.area_kind = 'STEEL_SPAN')
                 ORDER BY l.operation_order, a.code, l.code, l.id
                """).params(companyId, warehouseId)
                .query((r, i) -> {
                    long id = r.getLong(1);
                    String code = r.getString(2);
                    int pos = r.getInt(3);
                    String kind = r.getString(4);
                    String area = r.getString(5);
                    String crane = r.getString(6);
                    boolean enabled = r.getBoolean(7);
                    BigDecimal limitKg = r.getBigDecimal(8);
                    String remark = r.getString(9);
                    int phase = r.getInt(10);
                    Boolean feeding = r.getObject(11, Boolean.class);
                    Boolean discharging = r.getObject(12, Boolean.class);
                    String faultState = r.getString(13);
                    String updatedMs = Long.toString(r.getLong(14));

                    String scenario = resolveScenario(enabled, feeding, discharging, faultState);
                    String materialHint = inferMaterialHint(remark);
                    return new Location(
                            id, code, pos, kind, area, crane,
                            false, enabled, false, materialHint, limitKg, phase,
                            scenario, null, null, null, updatedMs,
                            lots.getOrDefault(id, List.of()));
                }).list();
    }

    static String resolveScenario(boolean enabled, Boolean feeding, Boolean discharging, String faultState) {
        if (!enabled) return "STOP";
        if ("FAULT".equalsIgnoreCase(faultState)) return "FAULT";
        boolean in = Boolean.TRUE.equals(feeding);
        boolean out = Boolean.TRUE.equals(discharging);
        if (in && out) return "CONFLICT";
        if (in) return "IN";
        if (out) return "OUT";
        return "UNBOUND";
    }

    static String inferMaterialHint(String remark) {
        if (remark == null || remark.isBlank()) return null;
        if (remark.contains("水泥")) return "水泥";
        if (remark.contains("粉煤灰")) return "粉煤灰";
        if (remark.contains("盘条") || remark.contains("盘螺") || remark.contains("卷钢")) return "盘条";
        if (remark.contains("螺纹钢")) return "螺纹钢";
        return null;
    }

    static BigDecimal normalizeLotQty(BigDecimal qty, String unit, boolean isSilo) {
        if (qty == null) return BigDecimal.ZERO;
        if (!isSilo) return qty;
        String u = unit == null ? "" : unit.trim().toLowerCase(Locale.ROOT);
        if (u.equals("kg") || u.equals("千克") || u.equals("公斤")) {
            return qty.divide(THOUSAND, 3, RoundingMode.HALF_UP);
        }
        return qty;
    }

    private <T> ApiResponse<T> ok(T data, HttpServletRequest req) {
        Object rid = req.getAttribute(RequestIdFilter.ATTRIBUTE);
        return ApiResponse.ok(data, rid == null ? "" : rid.toString());
    }
}
