package com.mt.wms.dts;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Locale;

public final class DtsInventoryModels {
    private static final BigDecimal THOUSAND = new BigDecimal("1000");
    private static final BigDecimal MILLION = new BigDecimal("1000000");

    private DtsInventoryModels() {}

    public record DtsBalanceItem(
            String locationCode,
            String wmsLocationRef,
            String warehouseCode,
            String locationKind,
            String locationStatus,
            BigDecimal availableTon,
            BigDecimal totalTon,
            BigDecimal allocatedTon,
            BigDecimal frozenTon,
            String unit,
            BigDecimal rawAvailableQty,
            String rawUnit,
            String batchCode,
            String batchNo,
            String materialCode,
            String materialName,
            BigDecimal capacityTon,
            BigDecimal physicalLevelM,
            String physicalLevelSource,
            String projectId,
            String regionId,
            String updatedAt,
            String qualityCode
    ) {}

    public record BalanceRow(
            String warehouseCode,
            String locationCode,
            String locationKind,
            String locationStatus,
            BigDecimal maxWeightKg,
            String batchCode,
            String goodCode,
            String goodName,
            String goodUnit,
            BigDecimal availableQty,
            BigDecimal allocatedQty,
            BigDecimal frozenQty,
            BigDecimal serialWeightKg,
            Instant updatedAt
    ) {}

    public static DtsBalanceItem fromRow(BalanceRow row, String projectId, String regionId, Instant fallbackNow) {
        BigDecimal availQty = nonNull(row.availableQty());
        BigDecimal allocQty = nonNull(row.allocatedQty());
        BigDecimal frozenQty = nonNull(row.frozenQty());
        BigDecimal totalQty = availQty.add(allocQty).add(frozenQty);

        BigDecimal totalTon = toTons(totalQty, row.goodUnit(), row.serialWeightKg());
        BigDecimal availableTon = proportionalTons(availQty, totalQty, row.goodUnit(), totalTon);
        BigDecimal allocatedTon = proportionalTons(allocQty, totalQty, row.goodUnit(), totalTon);
        BigDecimal frozenTon = proportionalTons(frozenQty, totalQty, row.goodUnit(), totalTon);

        BigDecimal capacityTon = row.maxWeightKg() != null && row.maxWeightKg().compareTo(BigDecimal.ZERO) > 0
                ? normalizeTon(row.maxWeightKg().divide(THOUSAND, 3, RoundingMode.HALF_UP))
                : null;

        String cleanBatch = (row.batchCode() == null || row.batchCode().isBlank() || "-".equals(row.batchCode().trim()))
                ? null : row.batchCode().trim();
        Instant ts = row.updatedAt() != null ? row.updatedAt() : fallbackNow;
        String ref = "WMSLOC:" + row.warehouseCode() + ":" + row.locationCode();

        return new DtsBalanceItem(
                row.locationCode(),
                ref,
                row.warehouseCode(),
                row.locationKind(),
                row.locationStatus(),
                availableTon,
                totalTon,
                allocatedTon,
                frozenTon,
                "t",
                normalizeTon(availQty),
                row.goodUnit(),
                cleanBatch,
                cleanBatch,
                row.goodCode(),
                row.goodName(),
                capacityTon,
                null,
                "UNBOUND_NO_SENSOR",
                projectId,
                regionId,
                ts.toString(),
                "GOOD"
        );
    }

    public static BigDecimal toTons(BigDecimal qty, String unit, BigDecimal serialWeightKg) {
        if (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        String u = unit == null ? "" : unit.trim().toLowerCase(Locale.ROOT);
        return switch (u) {
            case "t", "ton", "tons", "吨" -> normalizeTon(qty);
            case "kg", "千克", "公斤" -> normalizeTon(qty.divide(THOUSAND, 6, RoundingMode.HALF_UP));
            case "g", "克" -> normalizeTon(qty.divide(MILLION, 6, RoundingMode.HALF_UP));
            default -> {
                if (serialWeightKg != null && serialWeightKg.compareTo(BigDecimal.ZERO) > 0) {
                    yield normalizeTon(serialWeightKg.divide(THOUSAND, 6, RoundingMode.HALF_UP));
                }
                yield BigDecimal.ZERO;
            }
        };
    }

    private static BigDecimal proportionalTons(BigDecimal partQty, BigDecimal totalQty, String unit, BigDecimal totalTon) {
        if (partQty.compareTo(BigDecimal.ZERO) <= 0 || totalTon.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        String u = unit == null ? "" : unit.trim().toLowerCase(Locale.ROOT);
        if (u.equals("t") || u.equals("ton") || u.equals("tons") || u.equals("吨")
                || u.equals("kg") || u.equals("千克") || u.equals("公斤")
                || u.equals("g") || u.equals("克")) {
            return toTons(partQty, unit, null);
        }
        if (totalQty.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        return normalizeTon(totalTon.multiply(partQty).divide(totalQty, 6, RoundingMode.HALF_UP));
    }

    private static BigDecimal normalizeTon(BigDecimal v) {
        BigDecimal scaled = v.setScale(3, RoundingMode.HALF_UP).stripTrailingZeros();
        return scaled.compareTo(BigDecimal.ZERO) == 0 ? BigDecimal.ZERO : scaled;
    }

    private static BigDecimal nonNull(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
