package com.bproject.ehm.asset.domain.model;

import com.bproject.ehm.shared.error.DomainConflictException;

import java.time.Instant;
import java.util.Locale;

public record Asset(
        String code,
        String name,
        String type,
        String area,
        String maintenanceDate,
        String owner,
        boolean archived,
        Instant createdAt,
        Instant updatedAt,
        Long version,
        String animationKey
) {
    public Asset(String code, String name, String type, String area, String maintenanceDate, String owner,
                 boolean archived, Instant createdAt, Instant updatedAt, Long version) {
        this(code, name, type, area, maintenanceDate, owner, archived, createdAt, updatedAt, version, null);
    }

    public Asset withAnimation(String key) {
        if (key == null) return this; // older clients do not overwrite this field
        String value = key.equals("auto") ? null : key;
        if (value != null && !java.util.Set.of("silo","roof-filter","air-slide","inlet-filter","elevator","fan",
                "tippler","hopper","unloading-filter","compressor","loader","container-crane","gantry",
                "magnetic-bridge","coil-bridge","hook-bridge","truck-scale","rail-scale","generic").contains(value)) {
            throw new IllegalArgumentException("不支持的设备二维图标");
        }
        return new Asset(code, name, type, area, maintenanceDate, owner, archived, createdAt, updatedAt, version, value);
    }
    public static Asset create(String code, String name, String type, String area,
                               String maintenanceDate, String owner, Instant now) {
        return new Asset(normalizeCode(code), required(name, "设备名称"), fallback(type, "未分类"),
                fallback(area, "未分区"), maintenanceDate, fallback(owner, "待分配"),
                false, now, now, null);
    }

    public Asset update(String name, String type, String area, String maintenanceDate, String owner, Instant now) {
        if (archived) throw new DomainConflictException("已归档设备不能修改");
        return new Asset(code, required(name, "设备名称"), fallback(type, "未分类"),
                fallback(area, "未分区"), maintenanceDate, fallback(owner, "待分配"),
                false, createdAt, now, version, animationKey);
    }

    public Asset archive(Instant now) {
        if (archived) return this;
        return new Asset(code, name, type, area, maintenanceDate, owner, true, createdAt, now, version, animationKey);
    }

    public static String normalizeCode(String code) {
        return required(code, "设备编码").toUpperCase(Locale.ROOT);
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "不能为空");
        return value.trim();
    }

    private static String fallback(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
