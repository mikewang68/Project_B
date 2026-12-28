package com.bproject.safety.module.alert.model;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 归一化告警目标中的设备编码，供 SYS 任务事件上报、DTS 告警/回放视图、复盘与视频反查使用。
 *
 * <p>仅当原始值形如「纯 ASCII 设备编码 + 括号展示后缀」（例如 {@code CRANE-01（检修联锁）}、
 * {@code CRANE-01(检修联锁)}、{@code CRANE-01 （风速联锁）}）时剥离展示后缀，还原纯设备编码
 * {@code CRANE-01}；既有纯编码（{@code CRANE-01} / {@code CR-01} / {@code CAM-01}）及
 * 中文人员/复合对象展示文案（例如 {@code 赵磊（P-1003）}、{@code 作业人员 P-1042}、
 * {@code 转运车辆 07 / 翻箱机 02}）原样保留。</p>
 */
public final class DeviceCodeNormalizer {

    private static final Pattern CODE_WITH_PAREN_SUFFIX = Pattern.compile(
            "^([A-Za-z0-9][A-Za-z0-9_.:-]{0,63})(?:\\s*[（(][^）)]*[）)])+\\s*$");

    private DeviceCodeNormalizer() {
    }

    /** 剥离纯设备编码末尾括号展示后缀；null/空白返回 null，其余保持原语义（去首尾空白）。 */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        Matcher matcher = CODE_WITH_PAREN_SUFFIX.matcher(trimmed);
        if (matcher.matches()) {
            return matcher.group(1);
        }
        return trimmed;
    }
}
