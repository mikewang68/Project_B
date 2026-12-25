package com.bproject.safety.module.video;

import com.bproject.safety.common.error.ApiException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

/**
 * 公共视频函数入参的值对象（规格书 5.5 / 8.2 / 议题四）。
 *
 * <p>统一入参：系统码 + 摄像头编号 + 起止时间段，可选设备编码 / 区域编码。
 * 雷文的公共视频函数签名尚未发布，本对象只做入参归一化与校验，不绑定任何外部签名。</p>
 */
public record VideoSegmentQuery(String systemCode, String cameraCode, String deviceCode, String areaCode,
                                OffsetDateTime startTime, OffsetDateTime endTime) {

    /** SCS 侧默认系统码。 */
    public static final String DEFAULT_SYSTEM_CODE = "SCS";
    public static final Duration MAX_QUERY_SPAN = Duration.ofHours(24);
    private static final String CODE_PATTERN = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}";
    private static final String AREA_PATTERN = "[A-Za-z0-9\\u4e00-\\u9fa5][A-Za-z0-9\\u4e00-\\u9fa5 #_.:/-]{0,63}";

    /** 由原始字符串构造；cameraCode 与 deviceCode 至少要有一个。 */
    public static VideoSegmentQuery of(String systemCode, String cameraCode, String deviceCode, String areaCode,
                                       String startTime, String endTime) {
        String sys = (systemCode == null || systemCode.isBlank()) ? DEFAULT_SYSTEM_CODE : systemCode.trim();
        if (!sys.matches(CODE_PATTERN)) {
            throw ApiException.badRequest("系统码格式不合法（仅允许字母、数字与 _ . : -）: " + systemCode);
        }
        String camera = blankToNull(cameraCode);
        String device = blankToNull(deviceCode);
        String area = blankToNull(areaCode);
        if (camera == null && device == null) {
            throw ApiException.badRequest("必须提供摄像头编号 cameraCode 或设备编码 deviceCode");
        }
        if (camera != null && !camera.matches(CODE_PATTERN)) {
            throw ApiException.badRequest("摄像头编号格式不合法: " + cameraCode);
        }
        if (device != null && !device.matches(CODE_PATTERN)) {
            throw ApiException.badRequest("设备编码格式不合法: " + deviceCode);
        }
        if (area != null && !area.matches(AREA_PATTERN)) {
            throw ApiException.badRequest("区域编码格式不合法: " + areaCode);
        }
        OffsetDateTime from = parse(startTime, "startTime");
        OffsetDateTime to = parse(endTime, "endTime");
        if (from != null && to != null) {
            if (from.isAfter(to)) {
                throw ApiException.badRequest("开始时间 startTime 不能晚于结束时间 endTime");
            }
            if (Duration.between(from, to).compareTo(MAX_QUERY_SPAN) > 0) {
                throw ApiException.badRequest("单次查询时间跨度不能超过 24 小时");
            }
        }
        return new VideoSegmentQuery(sys, camera, device, area, from, to);
    }

    /** 时间窗是否与给定区间重叠（任一侧为空视为无界，重叠成立）。 */
    public boolean overlaps(OffsetDateTime otherStart, OffsetDateTime otherEnd) {
        if (startTime != null && otherEnd != null && startTime.isAfter(otherEnd)) return false;
        if (endTime != null && otherStart != null && endTime.isBefore(otherStart)) return false;
        return true;
    }

    private static OffsetDateTime parse(String value, String name) {
        if (value == null || value.isBlank()) return null;
        try {
            return OffsetDateTime.parse(value.trim());
        } catch (DateTimeParseException ex) {
            throw ApiException.badRequest("时间参数 " + name + " 需为 ISO-8601（如 2026-12-25T00:00:00+08:00）: " + value);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
