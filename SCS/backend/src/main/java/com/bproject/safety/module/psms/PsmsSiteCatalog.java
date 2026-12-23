package com.bproject.safety.module.psms;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * SCS ↔ S1（工艺管理系统）区域、工位、围栏与设备静态映射目录（基于 CAD-ZSB-V1.1）。
 *
 * <p>无法唯一匹配设备或工位时返回空，由上层显式标注为“待核对（PENDING_VERIFICATION）”或拒绝，
 * 严禁静默猜测或回退放行。</p>
 */
@Component
public class PsmsSiteCatalog {

    public record AreaMapping(
            String canonicalAreaCode,
            String psmsAreaAlias,
            String areaName,
            String legacyAreaName,
            String sensorZoneCode,
            Set<String> workPositions,
            List<String> fenceIds,
            Set<String> deviceIds,
            Set<String> storageCodes) {
    }

    private final List<AreaMapping> mappings;
    private final Map<String, AreaMapping> byAreaKey = new LinkedHashMap<>();

    public PsmsSiteCatalog() {
        this.mappings = List.of(
                new AreaMapping(
                        "AREA-RAIL-STEEL",
                        "A1",
                        "钢材铁路卸车与转接区",
                        "龙门吊作业区",
                        "LOADING-A",
                        Set.of("P01", "BAY-07", "REBAR_HANDOVER"),
                        List.of("FENCE-REBAR-CRANE-ZONE", "FENCE-REBAR-HANDOVER"),
                        Set.of("CRANE-01", "EQ-CRANE-02", "CR-02"),
                        Set.of("H1", "H3", "H4")),
                new AreaMapping(
                        "AREA-WH-STEEL",
                        "A2",
                        "钢筋仓库室内储装区",
                        "装卸区 A",
                        "LOADING-A",
                        Set.of("P02", "BAY-07"),
                        List.of("FENCE-REBAR-BAY-07", "FENCE-REBAR-HANDOVER"),
                        Set.of("EQ-BRIDGE-07", "BC-07"),
                        Set.of("SPAN-07", "H1")),
                new AreaMapping(
                        "AREA-BULK-TIPPER",
                        "B1",
                        "散料铁路翻箱卸料区",
                        "翻箱机区",
                        "LOADING-B",
                        Set.of("P03", "TIP-01", "TIP-02", "TIP-03", "TIP-04"),
                        List.of("FENCE-TIPPER-ZONE", "FENCE-TIPPER-02", "FENCE-BULK-CRANE-ZONE"),
                        Set.of("TIP-02", "VEH-07"),
                        Set.of("H1", "H2")),
                new AreaMapping(
                        "AREA-SILO-LOADING",
                        "B2",
                        "筒仓库底装料区",
                        "装卸区 B",
                        "LOADING-B",
                        Set.of("P04", "SILO-01"),
                        List.of("FENCE-SILO-LOADING", "FENCE-FLY-ASH-SILO"),
                        Set.of("VEH-08"),
                        Set.of("SILO-CEMENT", "SILO-FLYASH")),
                new AreaMapping(
                        "AREA-YARD-OPEN",
                        "Y1",
                        "露天堆放与加工辅助区",
                        "临时施工区域",
                        null,
                        Set.of("P05", "MAINT-01"),
                        List.of("FENCE-OPEN-STORAGE", "FENCE-REBAR-PROC", "FENCE-MAINT-SHOP"),
                        Set.of(),
                        Set.of("YARD-OPEN"))
        );

        for (AreaMapping m : mappings) {
            byAreaKey.put(norm(m.canonicalAreaCode()), m);
            byAreaKey.put(norm(m.psmsAreaAlias()), m);
            byAreaKey.put(norm(m.legacyAreaName()), m);
        }
        // 兼容既有装卸区简称
        byAreaKey.put("LOADING-A", byAreaKey.get("AREA-WH-STEEL"));
        byAreaKey.put("LOADING-B", byAreaKey.get("AREA-SILO-LOADING"));
    }

    public List<AreaMapping> all() {
        return mappings;
    }

    public Optional<AreaMapping> findByAreaCode(String areaCode) {
        if (areaCode == null || areaCode.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(byAreaKey.get(norm(areaCode)));
    }

    /** 按工位唯一匹配区域；匹配到 0 个或多个均返回 empty，避免歧义误判。 */
    public Optional<AreaMapping> findUniqueByWorkPosition(String workPosition) {
        if (workPosition == null || workPosition.isBlank()) {
            return Optional.empty();
        }
        String key = norm(workPosition);
        List<AreaMapping> matched = mappings.stream()
                .filter(m -> m.workPositions().stream().anyMatch(wp -> norm(wp).equals(key)))
                .toList();
        return matched.size() == 1 ? Optional.of(matched.get(0)) : Optional.empty();
    }

    /** 按设备唯一匹配区域；匹配到 0 个或多个均返回 empty。 */
    public Optional<AreaMapping> findUniqueByDevice(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return Optional.empty();
        }
        String key = norm(deviceId);
        List<AreaMapping> matched = mappings.stream()
                .filter(m -> m.deviceIds().stream().anyMatch(d -> norm(d).equals(key)))
                .toList();
        return matched.size() == 1 ? Optional.of(matched.get(0)) : Optional.empty();
    }

    public boolean supportsWorkPosition(AreaMapping area, String workPosition) {
        if (area == null || workPosition == null || workPosition.isBlank()) {
            return false;
        }
        String key = norm(workPosition);
        return area.workPositions().stream().anyMatch(wp -> norm(wp).equals(key));
    }

    public boolean supportsDevice(AreaMapping area, String deviceId) {
        if (area == null || deviceId == null || deviceId.isBlank()) {
            return false;
        }
        String key = norm(deviceId);
        return area.deviceIds().stream().anyMatch(d -> norm(d).equals(key));
    }

    private static String norm(String raw) {
        return raw.trim().toUpperCase(Locale.ROOT);
    }
}
