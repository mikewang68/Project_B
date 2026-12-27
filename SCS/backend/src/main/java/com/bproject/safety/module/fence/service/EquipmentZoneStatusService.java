package com.bproject.safety.module.fence.service;

import com.bproject.safety.common.geo.Polygon2D;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.module.fence.model.FenceStatuses;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 设备区域动态禁区判定：当「设备区域」围栏已生效，且显式关联的设备正在运行
 * 或围栏多边形内存在正在运行的设备时，将其临时升级为动态禁区（dynamicActive=true）。
 *
 * <p>放在 fence 模块并只依赖 {@link CollisionRepository}，避免与 collision 服务形成循环依赖。</p>
 */
@Service
public class EquipmentZoneStatusService {

    public static final String EQUIPMENT_KIND = "设备区域";
    private static final double RUNNING_SPEED_THRESHOLD = 0.2;

    public record ActiveStatus(boolean active, String reason, List<String> activeDeviceIds) {
        public static final ActiveStatus INACTIVE = new ActiveStatus(false, null, List.of());
    }

    private final CollisionRepository collisionRepository;

    public EquipmentZoneStatusService(CollisionRepository collisionRepository) {
        this.collisionRepository = collisionRepository;
    }

    public static boolean isIdleStatus(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        String st = status.trim();
        return st.contains("待机") || st.contains("停机") || st.contains("已停止")
                || st.contains("停止") || st.contains("检修") || st.contains("离线")
                || st.contains("休眠");
    }

    public static boolean isRunning(DemoCollisionDevice d) {
        if (d == null || d.isDeleted) {
            return false;
        }
        String st = d.status == null ? "" : d.status.trim();
        if (isIdleStatus(st)) {
            return false;
        }
        if (st.contains("运行") || st.contains("作业") || st.contains("吊具") || st.contains("启动")) {
            return true;
        }
        return Double.isFinite(d.speed) && d.speed > RUNNING_SPEED_THRESHOLD;
    }

    public List<DemoCollisionDevice> currentDevices() {
        var scope = com.bproject.safety.config.ScsCentralScope.currentSingleScopeOrNull();
        if (scope != null) {
            return com.bproject.safety.config.ScsCentralScope.callInBackgroundScope(
                    scope, collisionRepository::findAll);
        }
        return collisionRepository.findAll();
    }

    public boolean isActive(DemoFence fence) {
        if (fence == null || !EQUIPMENT_KIND.equals(fence.kind)) {
            return false;
        }
        if (fence.dynamicActive != null) {
            return fence.dynamicActive;
        }
        return evaluate(fence, currentDevices()).active();
    }

    public DemoFence decorate(DemoFence fence) {
        if (fence == null) {
            return null;
        }
        if (!EQUIPMENT_KIND.equals(fence.kind)) {
            fence.dynamicActive = null;
            fence.activeReason = null;
            return fence;
        }
        applyStatus(fence, evaluate(fence, currentDevices()));
        return fence;
    }

    public List<DemoFence> decorateAll(List<DemoFence> fences) {
        if (fences == null || fences.isEmpty()) {
            return fences == null ? List.of() : fences;
        }
        boolean hasEquipmentZone = fences.stream()
                .anyMatch(f -> f != null && EQUIPMENT_KIND.equals(f.kind));
        if (!hasEquipmentZone) {
            return fences;
        }
        List<DemoCollisionDevice> devices = currentDevices();
        for (DemoFence f : fences) {
            if (f == null) {
                continue;
            }
            if (!EQUIPMENT_KIND.equals(f.kind)) {
                f.dynamicActive = null;
                f.activeReason = null;
            } else {
                applyStatus(f, evaluate(f, devices));
            }
        }
        return fences;
    }

    private static void applyStatus(DemoFence fence, ActiveStatus status) {
        fence.dynamicActive = status.active();
        fence.activeReason = status.reason();
    }

    public ActiveStatus evaluate(DemoFence fence, List<DemoCollisionDevice> devices) {
        if (fence == null || fence.isDeleted || !EQUIPMENT_KIND.equals(fence.kind)
                || !FenceStatuses.EFFECTIVE.equals(fence.statusCode)) {
            return ActiveStatus.INACTIVE;
        }
        if (devices == null || devices.isEmpty()) {
            return ActiveStatus.INACTIVE;
        }
        Map<String, DemoCollisionDevice> byId = new LinkedHashMap<>();
        for (DemoCollisionDevice d : devices) {
            if (d != null && !d.isDeleted && d.id != null) {
                byId.put(d.id, d);
            }
        }

        List<String> matchedIds = new ArrayList<>();
        List<String> matchedLabels = new ArrayList<>();

        // 1. 显式关联设备优先检查
        if (fence.linkedDeviceIds != null) {
            for (String rawId : fence.linkedDeviceIds) {
                if (rawId == null || rawId.isBlank()) {
                    continue;
                }
                DemoCollisionDevice d = byId.get(rawId.trim());
                if (d != null && isRunning(d) && !matchedIds.contains(d.id)) {
                    matchedIds.add(d.id);
                    matchedLabels.add(displayName(d));
                }
            }
        }

        // 2. 空间兜底：围栏多边形内存在正在运行的设备（扣除镂空内环，避免翻箱室内部设备误激活散料门吊跨区）
        if (fence.polygon != null && fence.polygon.size() >= 3) {
            for (DemoCollisionDevice d : byId.values()) {
                if (matchedIds.contains(d.id) || !isRunning(d)) {
                    continue;
                }
                if (validPoint(d.x, d.y) && Polygon2D.contains(d.x, d.y, fence.polygon, fence.holes)) {
                    matchedIds.add(d.id);
                    matchedLabels.add(displayName(d) + "（区域内）");
                }
            }
        }

        if (matchedIds.isEmpty()) {
            return ActiveStatus.INACTIVE;
        }
        String reason = String.join("、", matchedLabels) + " 运行中";
        return new ActiveStatus(true, reason, List.copyOf(matchedIds));
    }

    private static String displayName(DemoCollisionDevice d) {
        return (d.name != null && !d.name.isBlank()) ? d.name.trim() : d.id;
    }

    private static boolean validPoint(double x, double y) {
        return Double.isFinite(x) && Double.isFinite(y) && x >= 0 && x <= 100 && y >= 0 && y <= 100;
    }
}
