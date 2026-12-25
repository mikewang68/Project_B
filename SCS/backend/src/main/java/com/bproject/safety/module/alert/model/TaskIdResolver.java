package com.bproject.safety.module.alert.model;

import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从告警现有字段中兼容解析工单号（TaskID），不新增数据库列、不改变既有落库与契约。
 *
 * <p>解析顺序：去重键 → 标题 → 规则编码 → 时间线首条文本 → 联动步骤明细 → 设备名称。
 * 找不到返回 {@link Optional#empty()}（JSON 透出为 null），绝不臆造工单号。</p>
 */
public final class TaskIdResolver {

    /** 显式 {@code TASK:xxx} 前缀（支持 JSON 字符串边界与空白边界，允许通用工单号字符集）。 */
    private static final Pattern PREFIXED = Pattern.compile(
            "TASK:([A-Za-z0-9][A-Za-z0-9_.-]{1,63})(?::[^\\s,;，；、)\"}\\]']*)?(?:$|[\\s,;，；、)\"}\\]'])");
    /** 默认裸工单号正则（覆盖 TL-GY/WO/GD/PSMS/GY/TASK/ORDER 等常见工单编码，并支持外部配置覆盖）。 */
    public static final String DEFAULT_BARE_PATTERN =
            "\\b((?:TL-GY|WO-|GD-|PSMS-|GY-|TASK-|ORDER-)[A-Za-z0-9_-]{2,64})\\b";
    private static volatile Pattern barePattern = Pattern.compile(DEFAULT_BARE_PATTERN);
    /** 预编译 JSON 键值匹配，支持 task_id / taskId / workOrderId / work_order_id / orderNo。 */
    private static final Pattern KEYED = Pattern.compile(
            "\"(?:task_?[iI]d|work_?[oO]rder_?[iI]d|order_?[nN]o)\"\\s*:\\s*\"([^\"]+)\"");

    private TaskIdResolver() {
    }

    /** 配置自定义裸工单号正则（空或非法正则自动回退默认规则）。 */
    public static void configureBarePattern(String regex) {
        if (regex == null || regex.isBlank()) {
            barePattern = Pattern.compile(DEFAULT_BARE_PATTERN);
            return;
        }
        try {
            Pattern compiled = Pattern.compile(regex.trim());
            if (compiled.matcher("").groupCount() >= 1) {
                barePattern = compiled;
            } else {
                barePattern = Pattern.compile("(" + regex.trim() + ")");
            }
        } catch (Exception ignored) {
            barePattern = Pattern.compile(DEFAULT_BARE_PATTERN);
        }
    }

    /** 解析告警关联的工单号；未关联返回空。 */
    public static Optional<String> resolve(DemoAlert alert) {
        if (alert == null) {
            return Optional.empty();
        }
        String firstDetail = alert.timeline != null && !alert.timeline.isEmpty()
                ? nonNull(alert.timeline.get(0).text()) : "";
        for (String candidate : List.of(
                nonNull(alert.dedupKey),
                nonNull(alert.title),
                nonNull(alert.ruleId),
                firstDetail,
                nonNull(alert.target))) {
            Optional<String> hit = parse(candidate);
            if (hit.isPresent()) {
                return hit;
            }
        }
        if (alert.linkage != null) {
            for (LinkageStep step : alert.linkage) {
                Optional<String> hit = parse(nonNull(step.detail()));
                if (hit.isPresent()) {
                    return hit;
                }
            }
        }
        return Optional.empty();
    }

    /** 从任意文本中解析工单号。 */
    public static Optional<String> parse(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        Matcher prefixed = PREFIXED.matcher(text);
        if (prefixed.find()) {
            String value = prefixed.group(1).trim();
            if (!value.isEmpty()) {
                return Optional.of(value);
            }
        }
        Matcher bare = barePattern.matcher(text);
        if (bare.find()) {
            String value = bare.group(1).trim();
            if (!value.isEmpty()) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }

    /** 从审计/时间轴明细文本中解析工单号（优先 {@code task_id} / {@code taskId} 键，忽略纯空白值）。 */
    public static Optional<String> parseFromJsonText(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) {
            return Optional.empty();
        }
        Matcher keyed = KEYED.matcher(jsonText);
        while (keyed.find()) {
            String value = keyed.group(1).trim();
            if (!value.isEmpty()) {
                return Optional.of(value);
            }
        }
        return parse(jsonText);
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
