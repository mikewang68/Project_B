package com.bproject.safety.module.ai.model;

import java.util.List;
import java.util.Map;

/**
 * AI 模型管理目录与 AI 事件运行模型名之间的映射。
 *
 * <p>模型管理台账使用稳定模型编号（MODEL-*），AI 识别事件记录的是边缘推理运行时模型名
 * （如 PPE-Detection-v2.4.1 / Zone-Intrusion-v2.1.0）。这里集中维护两边对应关系，
 * 供 AI 事件按模型筛选与前端模型互跳复用。</p>
 */
public final class AiModelMapping {

    private static final Map<String, List<String>> MODEL_TO_RUNTIME_PREFIXES = Map.of(
            "MODEL-YOLO-PPE-01", List.of("PPE-Detection"),
            "YOLOv8-SafetyHelmet-v2.3", List.of("PPE-Detection"),
            "MODEL-YOLO-DANGER-02", List.of("Zone-Intrusion", "Fence-Guard"),
            "YOLOv11-DangerZone-v1.2", List.of("Zone-Intrusion", "Fence-Guard"));

    private AiModelMapping() {
    }

    /** 将模型编号/名称/运行时模型名转换为可匹配事件的运行时模型前缀。 */
    public static List<String> runtimePrefixes(String modelFilter) {
        if (modelFilter == null || modelFilter.isBlank()) {
            return List.of();
        }
        String key = modelFilter.trim();
        List<String> mapped = MODEL_TO_RUNTIME_PREFIXES.get(key);
        if (mapped != null) {
            return mapped;
        }
        return List.of();
    }

    public static boolean matches(String modelFilter, String eventModel) {
        if (modelFilter == null || modelFilter.isBlank()) {
            return true;
        }
        if (eventModel == null || eventModel.isBlank()) {
            return false;
        }
        String query = modelFilter.trim();
        if (eventModel.equalsIgnoreCase(query)) {
            return true;
        }
        for (String prefix : runtimePrefixes(query)) {
            if (eventModel.regionMatches(true, 0, prefix, 0, prefix.length())) {
                return true;
            }
        }
        // 也允许前端直接传运行时模型名前缀（如 PPE-Detection）
        return eventModel.regionMatches(true, 0, query, 0, query.length());
    }

    /** 运行时模型名 → 模型管理目录编号；无法归类时返回 null。 */
    public static String canonicalModelId(String runtimeModel) {
        if (runtimeModel == null || runtimeModel.isBlank()) {
            return null;
        }
        String name = runtimeModel.trim();
        for (Map.Entry<String, List<String>> entry : MODEL_TO_RUNTIME_PREFIXES.entrySet()) {
            if (!entry.getKey().startsWith("MODEL-")) {
                continue;
            }
            for (String prefix : entry.getValue()) {
                if (name.regionMatches(true, 0, prefix, 0, prefix.length())) {
                    return entry.getKey();
                }
            }
        }
        return null;
    }
}
