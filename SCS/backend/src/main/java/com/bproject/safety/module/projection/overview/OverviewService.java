package com.bproject.safety.module.projection.overview;

import com.bproject.safety.module.ai.model.AiReviewStatuses;
import com.bproject.safety.module.ai.model.DemoAiEvent;
import com.bproject.safety.module.ai.repository.AiEventRepository;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.TimelineEvent;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.collision.model.CollisionRiskLevels;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.collision.service.CollisionService;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.FenceRepository;
import com.bproject.safety.module.personnel.repository.PersonnelRepository;
import com.bproject.safety.module.personnel.service.PersonnelPositionService;
import com.bproject.safety.module.personnel.service.PersonnelZoneRiskService;
import com.bproject.safety.module.projection.overview.OverviewDtos.DistributionItem;
import com.bproject.safety.module.projection.overview.OverviewDtos.FeedItem;
import com.bproject.safety.module.projection.overview.OverviewDtos.FeedTimeline;
import com.bproject.safety.module.projection.overview.OverviewDtos.MapCollisionPair;
import com.bproject.safety.module.projection.overview.OverviewDtos.MapEquipment;
import com.bproject.safety.module.projection.overview.OverviewDtos.MapFence;
import com.bproject.safety.module.projection.overview.OverviewDtos.MapPerson;
import com.bproject.safety.module.projection.overview.OverviewDtos.MapPoint;
import com.bproject.safety.module.projection.overview.OverviewDtos.OverviewDistribution;
import com.bproject.safety.module.projection.overview.OverviewDtos.OverviewFeed;
import com.bproject.safety.module.projection.overview.OverviewDtos.OverviewMap;
import com.bproject.safety.module.projection.overview.OverviewDtos.OverviewSummary;
import com.bproject.safety.module.projection.overview.OverviewDtos.OverviewTrend;
import com.bproject.safety.module.projection.overview.OverviewDtos.TrendPoint;
import com.bproject.safety.module.projection.shared.SafetyProjectionService;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * 安全态势首页聚合（Projection）：不建独立业务库。
 * 告警口径全部实时聚合 Alert 权威源，AI 待复核来自 AiEventRepository；
 * 人员/设备/围栏坐标为 BASE DEMO MAP DATA，风险状态为 LIVE RISK OVERLAY（未关闭高风险 Alert 动态覆盖）。
 */
@Service
public class OverviewService {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final SafetyProjectionService projection;
    private final AiEventRepository aiEventRepository;
    private final AlertService alertService;
    private final PersonnelRepository personnelRepository;
    private final CollisionRepository collisionRepository;
    private final CollisionService collisionService;
    private final FenceRepository fenceRepository;
    private final PersonnelPositionService personnelPositions;
    private final PersonnelZoneRiskService zoneRiskService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.module.fence.service.EquipmentZoneStatusService equipmentZoneStatus;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.support.demo.DemoFeatureGuard demoGuard;

    public OverviewService(SafetyProjectionService projection,
                           AiEventRepository aiEventRepository,
                           AlertService alertService,
                           PersonnelRepository personnelRepository,
                           CollisionRepository collisionRepository,
                           CollisionService collisionService,
                           FenceRepository fenceRepository,
                           PersonnelPositionService personnelPositions,
                           PersonnelZoneRiskService zoneRiskService) {
        this.projection = projection;
        this.aiEventRepository = aiEventRepository;
        this.alertService = alertService;
        this.personnelRepository = personnelRepository;
        this.collisionRepository = collisionRepository;
        this.collisionService = collisionService;
        this.fenceRepository = fenceRepository;
        this.personnelPositions = personnelPositions;
        this.zoneRiskService = zoneRiskService;
    }

    public OverviewSummary summary() {
        long pendingAi = aiEventRepository.countPendingReview();
        // 复查②：在岗/设备台账改库内聚合（0 台账时后端自动回退演示口径并置 demo 标志）
        long onDuty = projection.onDutyCount();
        boolean onDutyDemo = projection.onDutyIsDemo();
        var health = projection.deviceHealth();
        int deviceOnline = health.stream().mapToInt(h -> h.online()).sum();
        int deviceTotal = health.stream().mapToInt(h -> h.total()).sum();
        boolean deviceDemo = health.stream().anyMatch(h -> h.demo());
        long risky = collisionRepository.findAll().stream()
                .filter(d -> !d.isDeleted && !"NORMAL".equals(d.healthCode)).count();
        boolean riskyDemo = risky == 0;
        if (riskyDemo) risky = SafetyProjectionService.DEMO_RISKY_DEVICES;
        return new OverviewSummary(
                (int) onDuty,
                deviceOnline,
                deviceTotal,
                projection.activeCount(),
                projection.processingCount(),
                projection.countByRiskOpen("紧急"),
                projection.countByRiskOpen("严重"),
                pendingAi,
                (int) risky,
                onDutyDemo, deviceDemo, riskyDemo);
    }

    /** 首页态势地图：实时雷达风险独立于告警单，人员告警按当前位置叠加。 */
    public OverviewMap map() {
        List<DemoAlert> openHighRisks = projection.allAlerts().stream()
                .filter(a -> !AlertStatuses.CLOSED.equals(a.statusCode) && !AlertStatuses.CANCELLED.equals(a.statusCode))
                .filter(a -> com.bproject.safety.module.alert.model.RiskLevels.SEVERE.equals(a.riskCode)
                        || com.bproject.safety.module.alert.model.RiskLevels.URGENT.equals(a.riskCode)
                        || com.bproject.safety.module.alert.model.RiskLevels.WARNING.equals(a.riskCode))
                .toList();

        List<DemoFence> fences = equipmentZoneStatus != null
                ? equipmentZoneStatus.decorateAll(fenceRepository.findAll())
                : fenceRepository.findAll();
        List<MapPerson> people = basePeople(fences);
        List<MapEquipment> devices = baseEquipment();
        var visibleDeviceIds = devices.stream().map(MapEquipment::id).collect(Collectors.toSet());
        // 单次原子快照同时驱动设备着色与地图防碰撞连线，避免跨帧撕裂。
        List<CollisionService.PairSnapshot> pairSnapshots = collisionService.visiblePairs(visibleDeviceIds);
        Map<String, String> risks = new java.util.LinkedHashMap<>();
        for (var p : pairSnapshots) {
            if (p.riskCode() != null) {
                risks.putIfAbsent(p.fromId(), p.riskCode());
                risks.putIfAbsent(p.toId(), p.riskCode());
            }
        }
        List<MapEquipment> equipment = devices.stream()
                .map(e -> overlayEquipment(e, openHighRisks, risks.get(e.id())))
                .toList();
        List<MapCollisionPair> collisionPairs = pairSnapshots.stream()
                .map(p -> new MapCollisionPair(p.id(), p.fromId(), p.toId(), p.distance(), p.relSpeed(),
                        p.direction(), p.risk(), p.state(), p.radarDown(), p.alertId(), p.live(),
                        p.lateralOffset(), p.verticalClearance(), p.hookHeight(), p.vehicleHeight(),
                        p.collinear(), p.ttcSeconds(), p.mitigationCode(), p.mitigationLabel()))
                .toList();
        boolean liveOverlay = people.stream().anyMatch(MapPerson::liveOverlay)
                || equipment.stream().anyMatch(MapEquipment::liveOverlay);
        boolean simEnabled = demoGuard != null && demoGuard.isSimulatorEnabled();
        return new OverviewMap(true, liveOverlay, people, equipment, baseFences(fences), collisionPairs, simEnabled);
    }

    public OverviewFeed feed(int limit) {
        List<FeedItem> list = projection.recent(limit, 20).stream().map(this::toFeedItem).toList();
        return new OverviewFeed(list);
    }

    /** 首页告警详情：直接复用 Alert 权威详情（不复制详情逻辑），只投影为首页 Drawer 结构。 */
    public FeedItem alertDetail(String id) {
        return toFeedItem(alertService.get(id), Integer.MAX_VALUE);
    }

    public OverviewTrend trend(String range) {
        boolean full24 = "24h".equalsIgnoreCase(range);
        List<TrendPoint> points = (full24 ? projection.trend24h() : projection.trend7d()).stream()
                .map(t -> new TrendPoint(t.label(), t.total(), t.highRisk()))
                .toList();
        return new OverviewTrend(true, points);
    }

    public OverviewDistribution distribution() {
        List<DistributionItem> items = projection.riskDistribution().stream()
                .map(c -> new DistributionItem(c.type(), c.count()))
                .toList();
        return new OverviewDistribution(items);
    }

    // ---------- 风险覆盖 ----------

    private MapEquipment overlayEquipment(MapEquipment base, List<DemoAlert> highRisks, String liveRisk) {
        boolean danger = CollisionRiskLevels.SEVERE.equals(liveRisk) || CollisionRiskLevels.URGENT.equals(liveRisk);
        boolean warning = CollisionRiskLevels.WARNING.equals(liveRisk);
        for (DemoAlert a : highRisks) {
            // 实时读数只替代碰撞单的历史等级，其他设备故障仍可提升风险。
            if (liveRisk != null && safe(a.dedupKey).trim().startsWith("COLLISION:")) continue;
            if (!equipmentHit(a, base)) continue;
            if (isDangerRisk(a.riskCode)) {
                danger = true;
                break;
            }
            warning = true;
        }
        String state = danger ? "danger" : warning ? "warning" : base.state();
        return new MapEquipment(base.id(), base.name(), base.type(), state, base.x(), base.y(),
                danger || warning, base.lengthM(), base.widthM(), base.status());
    }

    /**
     * 设备风险覆盖：COLLISION 告警按去重键里的设备对精确覆盖；其余告警匹配具体设备编号/名称。
     * 旧版按“转运车辆”等类型词模糊命中会把同类型所有设备都标红，这里仅对唯一类型做保守兜底。
     */
    private static boolean equipmentHit(DemoAlert a, MapEquipment base) {
        String id = base.id();
        String key = safe(a.dedupKey).trim();
        if (key.startsWith("COLLISION:")) {
            String[] parts = key.split(":");
            return parts.length >= 3
                    && (id.equals(parts[1].trim()) || id.equals(parts[2].trim()));
        }
        if (key.startsWith("PERSON_") || "人员安全".equals(safe(a.source).trim())) {
            return false;
        }
        String target = safe(a.target);
        String title = safe(a.title);
        if (containsAssetId(target, id) || containsAssetId(title, id)) {
            return true;
        }
        if (!base.name().isEmpty() && (target.contains(base.name()) || title.contains(base.name()))) {
            return true;
        }
        String text = target + " " + title;
        if (ASSET_TOKEN.matcher(text).find()) {
            return false;
        }
        return switch (id) {
            case "CRANE-01" -> text.contains("龙门吊") || text.contains("吊装");
            case "TIP-02" -> text.contains("翻箱机");
            default -> false;
        };
    }

    private static boolean containsAssetId(String text, String id) {
        return !text.isEmpty() && Pattern.compile("(?<![A-Za-z0-9-])" + Pattern.quote(id) + "(?![A-Za-z0-9-])")
                .matcher(text).find();
    }

    private static boolean isDangerRisk(String riskCode) {
        return com.bproject.safety.module.alert.model.RiskLevels.SEVERE.equals(riskCode)
                || com.bproject.safety.module.alert.model.RiskLevels.URGENT.equals(riskCode);
    }

    private static final Pattern ASSET_TOKEN = Pattern.compile(
            "(?<![A-Za-z0-9-])(?:G-)?(?:CRANE|TIP|VEH|CAM)-\\d+(?![A-Za-z0-9-])");

    private static String safe(String v) {
        return v == null ? "" : v;
    }

    private static String areaKey(String v) {
        return v == null ? "" : v.replace(" ", "").replace("作业", "");
    }

    // ---------- BASE DEMO MAP DATA（人员/设备/围栏基础坐标来自各感知模块 Demo 台账，真实感知接入后替换） ----------

    /**
     * 底图人员：台账为权威源，坐标优先取 UWB 上报的实时位置。
     * 没有上报过的人员沿用台账坐标（人员名单是全员口径，不存在"未接入"语义）。
     */
    /** 站场地图标点排除测试/演示 fixture：SIM- 前缀为各轮联调与边界测试数据，不上态势地图。 */
    private static final java.util.function.Predicate<String> NON_TEST_ID =
            id -> id == null || !id.startsWith("SIM-");

    private List<MapPerson> basePeople(List<DemoFence> fences) {
        return personnelRepository.findAll().stream()
                .filter(p -> NON_TEST_ID.test(p.id))
                .map(personnelPositions::overlay)
                .filter(p -> !p.missingPosition)
                .map(p -> zoneRiskService.peekApply(p, fences))
                .map(p -> new MapPerson(p.id, p.name, p.team, p.getStatus(), p.battery, p.area,
                        p.getRisk(), p.state, p.x, p.y,
                        !PersonnelZoneRiskService.NORMAL.equals(p.zoneStatus),
                        p.positioningQuality, p.getBraceletStatus(),
                        p.lastUpdated, p.reportedAt, p.positionSource,
                        p.zoneStatus, p.zoneStatusLabel, p.zoneFence,
                        p.zoneRecoverInSeconds, p.zoneReviewRequired,
                        p.zoneLastReviewBy, p.zoneLastReviewAt))
                .toList();
    }

    private List<MapEquipment> baseEquipment() {
        return collisionRepository.findAll().stream()
                .filter(d -> NON_TEST_ID.test(d.id))
                .map(d -> {
                    String typeKey = equipmentTypeKey(d.type);
                    double[] size = defaultEquipmentFootprint(typeKey);
                    return new MapEquipment(d.id, d.name, typeKey,
                            "正常".equals(d.radarStatus) ? "normal" : "warning",
                            d.x, d.y, false, size[0], size[1], d.status);
                })
                .toList();
    }

    /** 按设备类型提供默认俯视轮廓尺寸 [东西向 lengthM, 南北向 widthM]（米），后续可替换为台账字段。 */
    private static double[] defaultEquipmentFootprint(String typeKey) {
        return switch (typeKey) {
            case "crane" -> new double[]{12.0, 30.0};
            case "tipper" -> new double[]{14.0, 11.0};
            case "vehicle" -> new double[]{12.0, 3.0};
            case "camera" -> new double[]{2.0, 2.0};
            default -> new double[]{6.0, 6.0};
        };
    }

    private List<MapFence> baseFences(List<DemoFence> fences) {
        return fences.stream()
                .filter(f -> !f.isDeleted && FenceStatuses.EFFECTIVE.equals(f.statusCode))
                .filter(f -> f.polygon != null && f.polygon.size() >= 3 && f.polygon.stream()
                        .allMatch(pt -> pt != null && pt.x() >= 0 && pt.x() <= 100 && pt.y() >= 0 && pt.y() <= 100))
                .map(f -> new MapFence(f.id, f.name, f.tone, f.area,
                        f.polygon.stream().map(pt -> new MapPoint(pt.x(), pt.y())).toList(),
                        f.kind, f.getStatus(), f.bufferDistance,
                        f.dynamicActive, f.activeReason,
                        f.linkedDeviceIds == null || f.linkedDeviceIds.isEmpty() ? null : List.copyOf(f.linkedDeviceIds),
                        f.holes == null || f.holes.isEmpty() ? null : f.holes.stream()
                                .filter(h -> h != null && h.size() >= 3)
                                .map(h -> h.stream().map(pt -> new MapPoint(pt.x(), pt.y())).toList())
                                .toList()))
                .toList();
    }

    /** 防碰撞设备中文类型 → 地图图标 key。 */
    private static String equipmentTypeKey(String type) {
        return switch (type) {
            case "龙门吊" -> "crane";
            case "翻箱机" -> "tipper";
            case "转运车辆" -> "vehicle";
            default -> "device";
        };
    }

    // ---------- Feed 投影 ----------

    private FeedItem toFeedItem(DemoAlert a) {
        return toFeedItem(a, 3);
    }

    private FeedItem toFeedItem(DemoAlert a, int timelineLimit) {
        List<TimelineEvent> nodes = a.timeline == null ? List.of() : a.timeline;
        List<TimelineEvent> tail = nodes.size() <= timelineLimit
                ? nodes : nodes.subList(nodes.size() - timelineLimit, nodes.size());
        List<FeedTimeline> timeline = tail.stream()
                .map(n -> new FeedTimeline(n.time(), n.text(), timelineDetail(n.state())))
                .toList();
        return new FeedItem(a.id, a.title, a.getRisk(), projection.summaryOf(a),
                a.occurredAt == null ? null : ISO.format(a.occurredAt),
                a.area, a.target, a.getStatus(), timeline);
    }

    private String timelineDetail(String state) {
        return switch (state) {
            case "active" -> "进行中";
            case "pending" -> "待执行";
            default -> "已完成";
        };
    }
}
