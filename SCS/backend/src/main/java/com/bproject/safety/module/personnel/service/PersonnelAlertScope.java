package com.bproject.safety.module.personnel.service;

import com.bproject.safety.common.geo.Polygon2D;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.module.fence.model.FenceStatuses;
import java.util.List;

/**
 * 人员告警的空间有效性判定：告警单继续保留在告警中心闭环处置，
 * 但地图/人员页的"当前风险"只在人员仍处于对应围栏或隔离带内时叠加。
 * 人员离开围栏后颜色自动恢复，不依赖人工复核关闭告警。
 */
public final class PersonnelAlertScope {

    private PersonnelAlertScope() {
    }

    /** 人员越界 / 隔离带预警使用结构化去重键；其他告警仍按对象文本匹配。 */
    public static boolean isStructuredPersonAlert(DemoAlert alert) {
        String key = alert == null || alert.dedupKey == null ? "" : alert.dedupKey.trim();
        return key.startsWith("PERSON_INTRUSION:") || key.startsWith("PERSON_BUFFER_WARNING:");
    }

    /** 告警对象是否为该人员（不看当前位置，用于历史告警与 activeAlertIds 归集）。 */
    public static boolean matchesPerson(DemoAlert alert, String personId, String personName) {
        if (alert == null) {
            return false;
        }
        String key = alert.dedupKey == null ? "" : alert.dedupKey.trim();
        if (key.startsWith("PERSON_INTRUSION:") || key.startsWith("PERSON_BUFFER_WARNING:")) {
            String[] parts = key.split(":");
            return parts.length >= 2 && personId != null && personId.equals(parts[1].trim());
        }
        return alert.target != null && (alert.target.contains(personName) || alert.target.contains(personId));
    }

    /**
     * 该告警当前是否仍然生效：结构化人员告警按当前坐标与围栏几何实时判定；
     * 规则区域类告警（去重键末段不是围栏编号）或缺少坐标时保持保守命中，避免误清安全风险。
     */
    public static boolean isCurrentlyApplicable(DemoAlert alert, String personId, String personName,
                                                double x, double y, boolean positionMissing,
                                                List<DemoFence> fences) {
        if (!isStructuredPersonAlert(alert)) {
            return matchesPerson(alert, personId, personName);
        }
        String key = alert.dedupKey.trim();
        String[] parts = key.split(":");
        if (parts.length < 2 || personId == null || !personId.equals(parts[1].trim())) {
            return false;
        }
        if (parts.length < 3) {
            return true;
        }
        String scope = parts[2].trim();
        DemoFence fence = fences == null ? null : fences.stream()
                .filter(f -> !f.isDeleted && scope.equals(f.id))
                .findFirst()
                .orElse(null);
        if (fence == null) {
            return true;
        }
        if (FenceStatuses.DISABLED.equals(fence.statusCode)) {
            return false;
        }
        if (fence.polygon == null || fence.polygon.size() < 3) {
            return true;
        }
        if (!validPoint(x, y) || positionMissing) {
            return true;
        }
        List<double[]> coords = fence.polygon.stream().map(FencePoint::xy).toList();
        boolean inside = Polygon2D.contains(x, y, coords);
        if (key.startsWith("PERSON_INTRUSION:")) {
            return inside;
        }
        double buffer = Math.max(0, fence.bufferDistance);
        return inside || Polygon2D.isInBufferZone(x, y, fence.polygon, buffer);
    }

    private static boolean validPoint(double x, double y) {
        return Double.isFinite(x) && Double.isFinite(y) && x >= 0 && x <= 100 && y >= 0 && y <= 100;
    }
}
