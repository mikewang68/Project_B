package com.bproject.safety.module.platform;

import com.bproject.safety.module.alert.model.RiskLevels;
import java.util.Locale;

/**
 * SCS ↔ SYS ↔ DTS 告警等级 1:1 确定性兼容映射工具（第 26 次组会契约一）。
 *
 * <p>标准 4 档映射关系（由低到高）：</p>
 * <ul>
 *   <li>rank 0: SYS {@code INFO} ↔ SCS {@code NORMAL} ↔ DTS {@code LOW}（提示 / 一般）</li>
 *   <li>rank 1: SYS {@code WARNING} ↔ SCS {@code WARNING} ↔ DTS {@code MEDIUM}（一般 / 预警）</li>
 *   <li>rank 2: SYS {@code SERIOUS} ↔ SCS {@code SEVERE} ↔ DTS {@code HIGH}（重要 / 严重）</li>
 *   <li>rank 3: SYS {@code CRITICAL} ↔ SCS {@code URGENT} ↔ DTS {@code CRITICAL}（紧急）</li>
 * </ul>
 */
public final class AlertLevelCompat {

    public static final String SYS_INFO = "INFO";
    public static final String SYS_WARNING = "WARNING";
    public static final String SYS_SERIOUS = "SERIOUS";
    public static final String SYS_CRITICAL = "CRITICAL";

    public static final String DTS_LOW = "LOW";
    public static final String DTS_MEDIUM = "MEDIUM";
    public static final String DTS_HIGH = "HIGH";
    public static final String DTS_CRITICAL = "CRITICAL";

    private AlertLevelCompat() {
    }

    /** 将 SYS / SCS / DTS 任意合法级别或中文标签归一化为 SYS 标准 4 档；无法识别返回 null。 */
    public static String toSysLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return switch (trimmed.toUpperCase(Locale.ROOT)) {
            case SYS_INFO, RiskLevels.NORMAL, DTS_LOW, "一般", "提示" -> SYS_INFO;
            case SYS_WARNING, DTS_MEDIUM, "预警" -> SYS_WARNING;
            case SYS_SERIOUS, RiskLevels.SEVERE, DTS_HIGH, "严重", "重要" -> SYS_SERIOUS;
            case SYS_CRITICAL, RiskLevels.URGENT, "紧急" -> SYS_CRITICAL;
            default -> null;
        };
    }

    /** 将 SYS / SCS / DTS 任意合法级别归一化为 SCS 主表 {@link RiskLevels} 4 档；无法识别返回 null。 */
    public static String toScsRiskCode(String raw) {
        String sys = toSysLevel(raw);
        if (sys == null) {
            return null;
        }
        return switch (sys) {
            case SYS_INFO -> RiskLevels.NORMAL;
            case SYS_WARNING -> RiskLevels.WARNING;
            case SYS_SERIOUS -> RiskLevels.SEVERE;
            case SYS_CRITICAL -> RiskLevels.URGENT;
            default -> null;
        };
    }

    /** 将 SYS / SCS / DTS 任意合法级别归一化为 DTS 4 档（LOW/MEDIUM/HIGH/CRITICAL）；无法识别返回 null。 */
    public static String toDtsSeverity(String raw) {
        String sys = toSysLevel(raw);
        if (sys == null) {
            return null;
        }
        return switch (sys) {
            case SYS_INFO -> DTS_LOW;
            case SYS_WARNING -> DTS_MEDIUM;
            case SYS_SERIOUS -> DTS_HIGH;
            case SYS_CRITICAL -> DTS_CRITICAL;
            default -> null;
        };
    }

    /** 等级序位（0=INFO/NORMAL/LOW, 1=WARNING/MEDIUM, 2=SERIOUS/SEVERE/HIGH, 3=CRITICAL/URGENT），未知返回 -1。 */
    public static int rank(String raw) {
        String sys = toSysLevel(raw);
        if (sys == null) {
            return -1;
        }
        return switch (sys) {
            case SYS_INFO -> 0;
            case SYS_WARNING -> 1;
            case SYS_SERIOUS -> 2;
            case SYS_CRITICAL -> 3;
            default -> -1;
        };
    }

    /**
     * 判断告警等级是否达到推送/弹窗最低门槛。
     * 门槛配置缺失或非法时默认按 {@code WARNING}（rank 1）兜底；告警等级未知时保守按 {@code WARNING} 处理。
     */
    public static boolean meetsMinLevel(String actualLevel, String minLevel) {
        int minRank = rank(minLevel);
        if (minRank < 0) {
            minRank = 1;
        }
        int actualRank = rank(actualLevel);
        if (actualRank < 0) {
            actualRank = 1;
        }
        return actualRank >= minRank;
    }
}
