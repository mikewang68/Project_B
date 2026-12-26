package com.bproject.safety.module.wms;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 第四阶段钢材跨位、转接位与一期 EX02 筒仓静态编码对照表（基于 R4 契约、CAD-ZSB-V1.1 与 WMS 确认回执）。
 *
 * <p>明确口径：
 * <ul>
 *   <li>钢材跨位：{@code SP-01} 至 {@code SP-13} 对应 {@code REBAR-BAY-01} 至 {@code REBAR-BAY-13}；</li>
 *   <li>07 跨存储位与转接位：07 跨入库默认 {@code 07-03}、出库沿用 {@code 07-04}，{@code 07-11} 仅作门外/跨门转接位禁止作为存储位向 WMS 查询；
 *       客户端对 {@code 07-03}/{@code 07-04} 及其他合法存储位均按任务动态放行，仅拦截转接位 {@code 07-11}；</li>
 *   <li>一期 EX02 筒仓（{@code SILO-01} 至 {@code SILO-40}，其中 {@code 01~08} 为 {@code CEMENT} 对应 DTS 别名 {@code A01/B01..A04/B04}，
 *       {@code 09~40} 为 {@code FLY_ASH} 对应 {@code A05/B05..A20/B20}，分期 {@code PHASE_1}）：
 *       <strong>仅作一期静态编码对照，非实时可用清单，实际可测仓由 WMS 联调时另行确认，不做业务可用性假定。</strong></li>
 * </ul>
 */
public final class WmsSiteCodeCatalog {

    public static final String MATERIAL_CEMENT = "CEMENT";
    public static final String MATERIAL_FLY_ASH = "FLY_ASH";
    public static final String PHASE_1 = "PHASE_1";

    /**
     * 一期 EX02 筒仓静态编码对照条目（仅作静态编码对照，非实时可用清单，不做业务可用性假定）。
     *
     * @param siloId   R4 建议标准筒仓编码（{@code SILO-01}..{@code SILO-40}）
     * @param ex02Code EX02 编码（与 {@code siloId} 一致）
     * @param dtsAlias DTS 展示别名（{@code A01/B01..A20/B20}）
     * @param material 物料类型（{@code CEMENT} 或 {@code FLY_ASH}）
     * @param phase    分期标识（{@code PHASE_1}）
     * @param reserved 是否预留（一期 40 仓均为 {@code false}）
     */
    public record SiloMetadata(
            String siloId,
            String ex02Code,
            String dtsAlias,
            String material,
            String phase,
            boolean reserved) {
    }

    private static final Map<String, String> SPAN_TO_REBAR_BAY;
    private static final Map<String, String> REBAR_BAY_TO_SPAN;
    private static final Set<String> TRANSFER_LOCATIONS = Set.of("07-11");
    private static final Map<String, SiloMetadata> PHASE1_SILOS;
    private static final Map<String, String> DTS_ALIAS_TO_SILO_ID;

    static {
        Map<String, String> s2b = new LinkedHashMap<>();
        Map<String, String> b2s = new LinkedHashMap<>();
        for (int i = 1; i <= 13; i++) {
            String num = String.format(Locale.ROOT, "%02d", i);
            String span = "SP-" + num;
            String bay = "REBAR-BAY-" + num;
            s2b.put(span, bay);
            b2s.put(bay, span);
        }
        SPAN_TO_REBAR_BAY = Collections.unmodifiableMap(s2b);
        REBAR_BAY_TO_SPAN = Collections.unmodifiableMap(b2s);

        Map<String, SiloMetadata> silos = new LinkedHashMap<>();
        Map<String, String> aliasToSilo = new LinkedHashMap<>();
        for (int i = 1; i <= 40; i++) {
            String siloId = String.format(Locale.ROOT, "SILO-%02d", i);
            String dtsAlias = ((i % 2 == 1) ? "A" : "B") + String.format(Locale.ROOT, "%02d", (i + 1) / 2);
            String material = i <= 8 ? MATERIAL_CEMENT : MATERIAL_FLY_ASH;
            SiloMetadata metadata = new SiloMetadata(siloId, siloId, dtsAlias, material, PHASE_1, false);
            silos.put(siloId, metadata);
            aliasToSilo.put(dtsAlias, siloId);
        }
        PHASE1_SILOS = Collections.unmodifiableMap(silos);
        DTS_ALIAS_TO_SILO_ID = Collections.unmodifiableMap(aliasToSilo);
    }

    private WmsSiteCodeCatalog() {
    }

    public static Map<String, String> spanToRebarBay() {
        return SPAN_TO_REBAR_BAY;
    }

    public static Optional<String> toRebarBayCode(String spanCode) {
        if (spanCode == null || spanCode.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(SPAN_TO_REBAR_BAY.get(spanCode.trim().toUpperCase(Locale.ROOT)));
    }

    public static Optional<String> toSpanCode(String rebarBayOrAlias) {
        if (rebarBayOrAlias == null || rebarBayOrAlias.isBlank()) {
            return Optional.empty();
        }
        String norm = rebarBayOrAlias.trim().toUpperCase(Locale.ROOT);
        if (SPAN_TO_REBAR_BAY.containsKey(norm)) {
            return Optional.of(norm);
        }
        if (REBAR_BAY_TO_SPAN.containsKey(norm)) {
            return Optional.of(REBAR_BAY_TO_SPAN.get(norm));
        }
        if (norm.startsWith("SPAN-") && norm.length() == 7) {
            String sp = "SP-" + norm.substring(5);
            if (SPAN_TO_REBAR_BAY.containsKey(sp)) {
                return Optional.of(sp);
            }
        }
        if (norm.startsWith("BAY-") && norm.length() == 6) {
            String sp = "SP-" + norm.substring(4);
            if (SPAN_TO_REBAR_BAY.containsKey(sp)) {
                return Optional.of(sp);
            }
        }
        return Optional.empty();
    }

    /**
     * 判断指定货位编码是否为转接位（如 {@code 07-11}），转接位不得作为 WMS 存储位查询。
     * {@code 07-03}（07 跨入库默认位）、{@code 07-04}（07 跨出库沿用位）及其他合法存储位均返回 {@code false} 并动态放行。
     */
    public static boolean isTransferPosition(String locationCode) {
        if (locationCode == null || locationCode.isBlank()) {
            return false;
        }
        return TRANSFER_LOCATIONS.contains(locationCode.trim().toUpperCase(Locale.ROOT));
    }

    /**
     * 返回一期 EX02 40 仓只读不可变静态编码对照表（{@code SILO-01}..{@code SILO-40}）。
     *
     * <p>仅作一期静态编码对照，非实时可用清单，实际可测仓由 WMS 联调时另行确认，不做业务可用性假定。</p>
     */
    public static Map<String, SiloMetadata> phase1Silos() {
        return PHASE1_SILOS;
    }

    /**
     * 将标准 {@code silo_id}（{@code SILO-01}..{@code SILO-40}）或 DTS 展示别名（{@code A01/B01..A20/B20}）
     * 规范化为一期标准 {@code silo_id}；仅作静态编码对照，不做实时可用性假定。
     */
    public static Optional<String> toSiloId(String siloIdOrAlias) {
        if (siloIdOrAlias == null || siloIdOrAlias.isBlank()) {
            return Optional.empty();
        }
        String norm = siloIdOrAlias.trim().toUpperCase(Locale.ROOT);
        if (PHASE1_SILOS.containsKey(norm)) {
            return Optional.of(norm);
        }
        return Optional.ofNullable(DTS_ALIAS_TO_SILO_ID.get(norm));
    }

    /**
     * 按标准 {@code silo_id} 或 DTS 展示别名查询一期 EX02 筒仓静态元数据；
     * 仅作一期静态编码对照，非实时可用清单，不做业务可用性假定。
     */
    public static Optional<SiloMetadata> siloMetadata(String siloIdOrAlias) {
        return toSiloId(siloIdOrAlias).map(PHASE1_SILOS::get);
    }
}
