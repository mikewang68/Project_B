package com.bproject.safety.module.personnel.service;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.geo.Polygon2D;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.LiveEventTypes;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertEvidence.PersonnelEvidence;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.FenceRepository;
import com.bproject.safety.module.personnel.model.BraceletStatuses;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.personnel.model.PersonRiskLevels;
import com.bproject.safety.module.personnel.model.PersonStatuses;
import com.bproject.safety.module.personnel.model.TrackPoint;
import com.bproject.safety.module.personnel.repository.PersonnelRepository;
import com.bproject.safety.module.personnel.repository.PersonnelTrackRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 人员定位业务服务（Backend Demo）：列表筛选 / 详情 / 轨迹 / 实时位置 / 手环提醒 / 异常模拟。
 *
 * <p>人员属于“感知输入”，真正需要处置的越界风险统一通过 {@link AlertService#createRiskAlert}
 * 进入 Alert 主链，不建立人员独立告警库；同一人员+同一围栏的未关闭风险按去重键不重复建单。</p>
 */
@Service
public class PersonnelService {

    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");
    private static final int MAX_TRACK_POINTS = 5000;

    private final PersonnelRepository repository;
    private final FenceRepository fenceRepository;
    private final AlertRepository alertRepository;
    private final AlertService alertService;
    private final DomainLivePublisher publisher;
    private final Clock clock;
    private final LiveEventGate gate;
    private final PersonnelPositionService positions;
    private final PersonnelTrackRepository trackRepository;
    private final PersonnelZoneRiskService zoneRisk;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.support.demo.DemoUserProperties demoUser;

    private volatile int refreshIntervalMs = 1000;
    private volatile double defaultBufferDistance = 5.0;

    /** 测试/旧调用方兼容构造：无历史轨迹存储。 */
    public PersonnelService(PersonnelRepository repository, FenceRepository fenceRepository,
                            AlertRepository alertRepository, AlertService alertService,
                            DomainLivePublisher publisher, Clock clock, LiveEventGate gate,
                            PersonnelPositionService positions) {
        this(repository, fenceRepository, alertRepository, alertService, publisher, clock, gate,
                positions, null, new PersonnelZoneRiskService(fenceRepository, clock, 20));
    }

    /** 测试/旧调用方兼容构造：使用默认位置风险状态机。 */
    public PersonnelService(PersonnelRepository repository, FenceRepository fenceRepository,
                            AlertRepository alertRepository, AlertService alertService,
                            DomainLivePublisher publisher, Clock clock, LiveEventGate gate,
                            PersonnelPositionService positions,
                            PersonnelTrackRepository trackRepository) {
        this(repository, fenceRepository, alertRepository, alertService, publisher, clock, gate,
                positions, trackRepository, new PersonnelZoneRiskService(fenceRepository, clock, 20));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PersonnelService(PersonnelRepository repository, FenceRepository fenceRepository,
                            AlertRepository alertRepository, AlertService alertService,
                            DomainLivePublisher publisher, Clock clock, LiveEventGate gate,
                            PersonnelPositionService positions,
                            PersonnelTrackRepository trackRepository,
                            PersonnelZoneRiskService zoneRisk) {
        this.repository = repository;
        this.fenceRepository = fenceRepository;
        this.alertRepository = alertRepository;
        this.alertService = alertService;
        this.publisher = publisher;
        this.clock = clock;
        this.gate = gate;
        this.positions = positions;
        this.trackRepository = trackRepository;
        this.zoneRisk = zoneRisk;
    }

    public PersonnelConfig getConfig() {
        return new PersonnelConfig(
                refreshIntervalMs,
                Math.round((1000.0 / refreshIntervalMs) * 10.0) / 10.0,
                defaultBufferDistance,
                "良好",
                List.of(500, 1000, 2000, 3000, 5000));
    }

    public PersonnelConfig updateConfig(UpdatePersonnelConfigRequest req) {
        if (req != null) {
            if (req.refreshIntervalMs() != null) {
                if (req.refreshIntervalMs() < 200 || req.refreshIntervalMs() > 60000) {
                    throw ApiException.unprocessable("刷新间隔必须在 200ms ~ 60000ms 范围内");
                }
                this.refreshIntervalMs = req.refreshIntervalMs();
            }
            if (req.defaultBufferDistance() != null) {
                if (req.defaultBufferDistance() < 0.5 || req.defaultBufferDistance() > 50.0) {
                    throw ApiException.unprocessable("默认缓冲区距离必须在 0.5 ~ 50 范围内");
                }
                this.defaultBufferDistance = req.defaultBufferDistance();
            }
        }
        PersonnelConfig cfg = getConfig();
        publisher.publish(LiveEventTypes.PERSON_CONFIG_CHANGED, Map.of(
                "refreshIntervalMs", cfg.refreshIntervalMs(),
                "frequencyHz", cfg.frequencyHz(),
                "defaultBufferDistance", cfg.defaultBufferDistance()
        ));
        return cfg;
    }

    // ---------- 查询 ----------

    public PersonnelList list(String keyword, String team, String area, String state,
                              String bracelet, Boolean onlyAbnormal) {
        String kw = keyword == null ? "" : keyword.trim().toLowerCase();
        List<DemoAlert> openAlerts = alertRepository.findAll().stream()
                .filter(a -> !AlertStatuses.CLOSED.equals(a.statusCode)
                        && !AlertStatuses.CANCELLED.equals(a.statusCode))
                .toList();
        // 坐标/区域优先取 UWB 实时位置；风险叠加未关闭且在当前围栏范围内的告警，筛选与统计都基于同一份投影。
        List<DemoFence> fences = fenceRepository.findAll();
        List<DemoPersonnel> all = repository.findAll().stream()
                .map(positions::overlay)
                .map(p -> withActiveAlertRisk(p, openAlerts, fences))
                .toList();
        List<DemoPersonnel> filtered = all.stream()
                .filter(p -> {
                    boolean kwOk = kw.isEmpty() || (p.name + p.jobNo).toLowerCase().contains(kw);
                    boolean teamOk = team == null || team.isBlank() || team.equals(p.team);
                    boolean areaOk = area == null || area.isBlank() || area.equals(p.area);
                    boolean stateOk = state == null || state.isBlank()
                            || ("异常".equals(state)
                                ? !PersonRiskLevels.NORMAL.equals(p.riskCode)
                                : PersonRiskLevels.NORMAL.equals(p.riskCode));
                    boolean bandOk = bracelet == null || bracelet.isBlank()
                            || BraceletStatuses.normalize(bracelet).equals(p.braceletStatusCode);
                    boolean abnormalOk = onlyAbnormal == null || !onlyAbnormal
                            || !PersonRiskLevels.NORMAL.equals(p.riskCode);
                    return kwOk && teamOk && areaOk && stateOk && bandOk && abnormalOk;
                }).toList();
        return new PersonnelList(statsOf(all), filtered);
    }

    public DemoPersonnel get(String id) {
        List<DemoAlert> openAlerts = alertRepository.findAll().stream()
                .filter(a -> !AlertStatuses.CLOSED.equals(a.statusCode)
                        && !AlertStatuses.CANCELLED.equals(a.statusCode))
                .toList();
        DemoPersonnel p = withActiveAlertRisk(positions.overlay(require(id)), openAlerts, fenceRepository.findAll());
        if (p.activeAlertIds == null) {
            p.activeAlertIds = List.of();
        }
        return p;
    }

    /**
     * 人员风险与未关闭告警统一口径：关联的未关闭告警仍归集到 activeAlertIds 供查看，
     * 但人员风险颜色/等级只由 {@link PersonnelZoneRiskService} 的位置风险状态决定。
     */
    private DemoPersonnel withActiveAlertRisk(DemoPersonnel p, List<DemoAlert> openAlerts, List<DemoFence> fences) {
        List<DemoAlert> hits = openAlerts.stream()
                .filter(a -> matchesPersonAlert(a, p))
                .toList();
        if (!hits.isEmpty()) {
            p.activeAlertIds = hits.stream().map(a -> a.id).toList();
        }
        return zoneRisk.peekApply(p, fences);
    }

    private static boolean matchesPersonAlert(DemoAlert a, DemoPersonnel p) {
        return PersonnelAlertScope.matchesPerson(a, p.id, p.name);
    }

    private static Stats statsOf(List<DemoPersonnel> all) {
        long online = all.stream().filter(p -> PersonStatuses.ONLINE.equals(p.statusCode)).count();
        long abnormal = all.stream().filter(p -> !PersonRiskLevels.NORMAL.equals(p.riskCode)).count();
        long bandOffline = all.stream()
                .filter(p -> BraceletStatuses.OFFLINE.equals(p.braceletStatusCode)).count();
        long lowBattery = all.stream()
                .filter(p -> BraceletStatuses.LOW_BATTERY.equals(p.braceletStatusCode) || p.battery < 20).count();
        return new Stats((int) online, (int) abnormal, (int) bandOffline, (int) lowBattery);
    }

    public List<TrackPoint> track(String id) {
        return track(id, 30);
    }

    /**
     * 人员历史轨迹：查询落库的低频采样点，不再按当前位置现编固定 9 点。
     * 没有数据时返回空列表，前端显示“暂无历史轨迹”——不把模拟样本当成真实历史。
     */
    public List<TrackPoint> track(String id, Integer minutes) {
        DemoPersonnel p = require(id);
        if (trackRepository == null) return List.of();
        int window = minutes == null ? 30 : Math.max(1, Math.min(1440, minutes));
        OffsetDateTime end = OffsetDateTime.now(clock);
        OffsetDateTime start = end.minusMinutes(window);
        return trackRepository.query(p.id, start, end, MAX_TRACK_POINTS);
    }

    public List<LivePosition> live(String area) {
        List<DemoFence> fences = fenceRepository.findAll();
        return repository.findAll().stream()
                .map(positions::overlay)
                .filter(p -> PersonStatuses.ONLINE.equals(p.statusCode) && !p.missingPosition)
                .filter(p -> area == null || area.isBlank() || area.equals(p.area))
                .map(p -> zoneRisk.peekApply(p, fences))
                .map(p -> new LivePosition(p.id, p.x, p.y, p.area, p.battery, p.getRisk(), p.state,
                        OffsetDateTime.now(clock).toString()))
                .toList();
    }

    public List<DemoAlert> alerts(String id, Integer limit) {
        DemoPersonnel p = require(id);
        int size = limit == null || limit <= 0 ? 10 : Math.min(limit, 50);
        return alertRepository.findAll().stream()
                .filter(a -> !AlertStatuses.CANCELLED.equals(a.statusCode))
                .filter(a -> matchesPersonAlert(a, p))
                .limit(size).toList();
    }

    public RemindResult remind(String id, String message) {
        DemoPersonnel p = require(id);
        return new RemindResult(true, OffsetDateTime.now(clock).toString(),
                "【模拟回执，未下发现场设备】向 " + p.name + " 的手环 " + p.braceletId + " 发送震动提醒"
                        + (message == null || message.isBlank() ? "" : "：" + message));
    }

    /**
     * 值班员复核解除人员位置风险：仍在危险区或缓冲区内时拒绝（422）；
     * 解除后同步关闭该人员未关闭的越界/靠近告警，避免两处重复确认。
     */
    public ZoneReviewResult reviewZoneRisk(String id, String operator, String note) {
        DemoPersonnel p = positions.overlay(require(id));
        String resolvedOperator = firstNonBlank(
                operator,
                com.bproject.safety.config.ScsRequestActor.displayName().orElse(null),
                demoUser != null ? demoUser.name() : null,
                "值班员");
        String trimmedNote = note == null || note.isBlank() ? null : note.trim();
        PersonnelZoneRiskService.ReviewResult result = zoneRisk.review(
                p.id, p.x, p.y, p.missingPosition, resolvedOperator, trimmedNote);
        List<String> closedAlertIds = new ArrayList<>();
        if (alertService != null) {
            String intrusionPrefix = "PERSON_INTRUSION:" + p.id + ":";
            String bufferPrefix = "PERSON_BUFFER_WARNING:" + p.id + ":";
            List<DemoAlert> openAlerts = alertRepository.findAll().stream()
                    .filter(a -> !AlertStatuses.CLOSED.equals(a.statusCode)
                            && !AlertStatuses.CANCELLED.equals(a.statusCode))
                    .filter(a -> {
                        String key = a.dedupKey == null ? "" : a.dedupKey.trim();
                        return key.startsWith(intrusionPrefix) || key.startsWith(bufferPrefix);
                    })
                    .toList();
            for (DemoAlert alert : openAlerts) {
                try {
                    alertService.closeByPersonnelZoneReview(alert.id, resolvedOperator, trimmedNote);
                    closedAlertIds.add(alert.id);
                } catch (ApiException ignored) {
                    // 并发已被关闭或取消时跳过，保持幂等
                }
            }
        }
        zoneRisk.peekApply(p, fenceRepository.findAll());
        publishMoved(p);
        return new ZoneReviewResult(result.personnelId(), result.status(), result.reviewedBy(),
                result.reviewedAt(), result.note(), closedAlertIds);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    // ---------- 异常模拟（SIMULATED） ----------

    public DemoPersonnel simulateAbnormal(String id, String kind) {
        String targetId = (id == null || id.isBlank()) ? "P-ZHAO" : id;
        DemoPersonnel p = require(targetId);
        String k = kind == null ? "lowBattery" : kind;
        // Phase B：越界建单（Alert save + alert.new）与人员 save + person.moved 全部成功后统一广播。
        return gate.buffer(() -> {
            switch (k) {
                case "restore" -> restore(p);
                case "offline" -> {
                    p.statusCode = PersonStatuses.OFFLINE;
                    p.braceletStatusCode = BraceletStatuses.OFFLINE;
                    p.positioningQuality = "无信号";
                    p.riskCode = PersonRiskLevels.NORMAL;
                    p.state = "offline";
                    p.battery = 0;
                    p.lastUpdated = "刚刚";
                }
                case "lowBattery" -> {
                    p.battery = 8;
                    p.braceletStatusCode = BraceletStatuses.LOW_BATTERY;
                    p.lastUpdated = "刚刚";
                }
                case "approach", "buffer" -> approach(p);
                case "intrusion" -> intrude(p);
                default -> throw ApiException.unprocessable("不支持的模拟类型: " + k);
            }
            p.updatedAt = OffsetDateTime.now(clock);
            zoneRisk.apply(p, fenceRepository.findAll());
            repository.save(p);
            publishMoved(p);
            return p;
        });
    }

    /** 人员进入已生效危险围栏：Point-In-Polygon 命中后经 AlertService 建单（带去重）。 */
    private void intrude(DemoPersonnel p) {
        DemoFence fence = fenceRepository.findAll().stream()
                .filter(f -> FenceStatuses.EFFECTIVE.equals(f.statusCode))
                .filter(f -> "危险区域".equals(f.kind))
                .findFirst()
                .or(() -> fenceRepository.findAll().stream()
                        .filter(f -> FenceStatuses.EFFECTIVE.equals(f.statusCode))
                        .filter(f -> "预警区域".equals(f.kind))
                        .findFirst())
                .orElseThrow(() -> ApiException.unprocessable("当前没有已生效的危险围栏可供越界演示"));
        double[] inside = interiorPoint(fence.polygon);
        p.x = inside[0];
        p.y = inside[1];
        p.area = fence.area;
        p.riskCode = PersonRiskLevels.HIGH;
        p.state = "danger";
        p.alertsToday += 1;
        p.lastUpdated = "刚刚";
        String dedup = "PERSON_INTRUSION:" + p.id + ":" + fence.id;
        // 越界由围栏空间判定产生：provenance 标记 FENCE，不再把围栏版本伪装成规则版本（F-07）。
        String riskCode = "危险区域".equals(fence.kind)
                ? RiskLevels.normalize(fence.riskCode) : RiskLevels.WARNING;
        DemoAlert alert = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                "人员安全", dedup,
                p.name + "进入" + fence.name, "人员越界", riskCode, fence.area,
                p.name + "（" + p.jobNo + "）", null, null,
                DecisionSources.FENCE, fence.id, fence.version, 0,
                PersonnelEvidence.of(List.of(new AlertEvidence.Point((int) p.x, (int) p.y)),
                        fence.area + " · 围栏内", fence.name, p.braceletId, "在线 · 持续震动提醒中", "—"),
                p.name + " 进入电子围栏 " + fence.name + " 范围",
                "Point-In-Polygon 判定命中（围栏 " + fence.id + " v" + fence.version + "），生成人员越界告警"));
        p.activeAlertIds = List.of(alert.id);
    }

    /** 人员靠近已生效危险围栏外围逻辑缓冲区（隔离带）：预警建单，手环提前提醒，不等到红线才报警。 */
    private void approach(DemoPersonnel p) {
        DemoFence fence = fenceRepository.findAll().stream()
                .filter(f -> FenceStatuses.EFFECTIVE.equals(f.statusCode))
                .filter(f -> "危险区域".equals(f.kind))
                .findFirst()
                .or(() -> fenceRepository.findAll().stream()
                        .filter(f -> FenceStatuses.EFFECTIVE.equals(f.statusCode))
                        .filter(f -> "预警区域".equals(f.kind))
                        .findFirst())
                .orElseThrow(() -> ApiException.unprocessable("当前没有已生效的危险围栏可供隔离带演示"));
        FencePoint bufferPoint = com.bproject.safety.common.geo.Polygon2D.bufferApproachPoint(fence.polygon, fence.bufferDistance);
        p.x = bufferPoint.x();
        p.y = bufferPoint.y();
        p.area = fence.area;
        p.riskCode = PersonRiskLevels.ATTENTION;
        p.state = "warning";
        p.lastUpdated = "刚刚";
        double dist = com.bproject.safety.common.geo.Polygon2D.distanceToPolygon(p.x, p.y, fence.polygon);
        String dedup = "PERSON_BUFFER_WARNING:" + p.id + ":" + fence.id;
        DemoAlert alert = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                "人员安全", dedup,
                p.name + "靠近" + fence.name + "隔离带", "靠近禁区", RiskLevels.WARNING, fence.area,
                p.name + "（" + p.jobNo + "）", null, null,
                DecisionSources.FENCE, fence.id, fence.version, 0,
                PersonnelEvidence.of(List.of(new AlertEvidence.Point((int) p.x, (int) p.y)),
                        fence.area + " · 隔离缓冲带", fence.name, p.braceletId, "在线 · 预警震动提醒中", "—"),
                p.name + " 进入外围逻辑缓冲区（距禁区红线约 " + dist + "m）",
                "逻辑缓冲隔离带空间判定触发（围栏 " + fence.id + " 缓冲区 " + fence.bufferDistance + "m），提前预警拦截"));
        p.activeAlertIds = List.of(alert.id);
    }

    private void restore(DemoPersonnel p) {
        p.battery = p.baseBattery;
        p.braceletStatusCode = p.baseBraceletStatusCode;
        p.positioningQuality = p.basePositioningQuality;
        p.statusCode = p.baseStatusCode;
        p.riskCode = p.baseRiskCode;
        p.state = p.baseState;
        p.area = p.baseArea;
        p.x = p.baseX;
        p.y = p.baseY;
        p.lastUpdated = "刚刚";
        zoneRisk.reset(p.id);
    }

    private void publishMoved(DemoPersonnel p) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("personnelId", p.id);
        data.put("x", round(p.x));
        data.put("y", round(p.y));
        data.put("area", p.area);
        data.put("battery", p.battery);
        data.put("risk", p.getRisk());
        data.put("riskCode", p.riskCode);
        data.put("state", p.state);
        publisher.publish(LiveEventTypes.PERSON_MOVED, data);
    }

    private DemoPersonnel require(String id) {
        return repository.findById(id).orElseThrow(() -> ApiException.notFound("人员不存在: " + id));
    }

    /** 取多边形包围盒中心并向内部微移，保证落在围栏内（矩形围栏足够；Demo 不做复杂凹多边形）。 */
    private double[] interiorPoint(List<FencePoint> polygon) {
        double minX = polygon.stream().mapToDouble(FencePoint::x).min().orElse(50);
        double maxX = polygon.stream().mapToDouble(FencePoint::x).max().orElse(50);
        double minY = polygon.stream().mapToDouble(FencePoint::y).min().orElse(50);
        double maxY = polygon.stream().mapToDouble(FencePoint::y).max().orElse(50);
        double cx = (minX + maxX) / 2;
        double cy = (minY + maxY) / 2;
        List<double[]> coords = polygon.stream().map(FencePoint::xy).toList();
        if (Polygon2D.contains(cx, cy, coords)) {
            return new double[]{round(cx), round(cy)};
        }
        // 兜底：网格搜索第一个内部点
        for (double gx = minX; gx <= maxX; gx += 2) {
            for (double gy = minY; gy <= maxY; gy += 2) {
                if (Polygon2D.contains(gx, gy, coords)) {
                    return new double[]{round(gx), round(gy)};
                }
            }
        }
        return new double[]{round(cx), round(cy)};
    }

    private static double round(double v) {
        return Math.round(v * 10) / 10.0;
    }

    // ---------- DTO ----------

    public record Stats(int online, int abnormal, int bandOffline, int lowBattery) {
    }

    public record PersonnelList(Stats stats, List<DemoPersonnel> list) {
    }

    public record LivePosition(String id, double x, double y, String area, int battery,
                               String risk, String state, String ts) {
    }

    public record RemindResult(boolean sent, String time, String message) {
    }

    public record ZoneReviewResult(String personnelId, String status, String reviewedBy,
                                   String reviewedAt, String note, List<String> closedAlertIds) {
    }

    public record PersonnelConfig(int refreshIntervalMs, double frequencyHz,
                                  double defaultBufferDistance, String qualityThreshold,
                                  List<Integer> supportedIntervals) {
    }

    public record UpdatePersonnelConfigRequest(Integer refreshIntervalMs,
                                               Double defaultBufferDistance) {
    }
}
