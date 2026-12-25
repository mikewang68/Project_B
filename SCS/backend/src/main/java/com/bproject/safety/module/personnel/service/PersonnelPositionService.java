package com.bproject.safety.module.personnel.service;

import com.bproject.safety.common.geo.Polygon2D;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventTypes;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsMachineRegistry;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertEvidence.PersonnelEvidence;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.personnel.model.BraceletStatuses;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.personnel.model.PersonStatuses;
import com.bproject.safety.module.personnel.repository.PersonnelRepository;
import com.bproject.safety.module.personnel.repository.PersonnelTrackRepository;
import com.bproject.safety.module.rule.service.RuleRuntimeService;
import com.bproject.safety.support.siteplan.SitePlan;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 人员实时位置（内存态，由 UWB 定位引擎经网关上报驱动）。
 *
 * <p><b>为什么不落库</b>：位置是 1~5Hz 的实时量，每秒写一次 {@code safety_personnel} 既没有
 * 查询价值，还会把"最后一次上报"误当成当前状态——与 {@link com.bproject.safety.module.zone.service.ZoneStateService}
 * 同一取舍。这里只保留每个人员的最新坐标，重启后由网关在数秒内重新上报。</p>
 *
 * <p><b>与台账的关系</b>：人员台账（姓名/班组/手环）仍是权威源，上报只覆盖坐标、区域、
 * 电量与定位质量这几个由定位系统产生的字段。没上报过的人员沿用台账坐标，页面不需要
 * 区分"未接入"——人员名单本来就是全员口径，不像区域状态需要表达"未接入"。</p>
 */
@Service
public class PersonnelPositionService {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bproject.safety.config.ScsScopedReferenceData centralReferences;

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 定位精度 → 定位质量档位（米）。阈值是我方构造，现场按 UWB 引擎标称精度调整。 */
    private static final double QUALITY_EXCELLENT_M = 0.30;
    private static final double QUALITY_GOOD_M = 0.80;

    /** 一次上报解析后的位置快照（receivedAtMs 为本地接收时刻毫秒，用于 TTL 判定）。 */
    public record LivePosition(double x, double y, String area, Integer battery,
                               String quality, String updatedAt, boolean validCoordinates,
                               long receivedAtMs, String sourceKey) {
        public LivePosition(double x, double y, String area, Integer battery, String quality, String updatedAt) {
            this(x, y, area, battery, quality, updatedAt, validPoint(x, y),
                    OffsetDateTime.parse(updatedAt).toInstant().toEpochMilli(), "default");
        }

        public LivePosition(double x, double y, String area, Integer battery,
                            String quality, String updatedAt, boolean validCoordinates) {
            this(x, y, area, battery, quality, updatedAt, validCoordinates,
                    OffsetDateTime.parse(updatedAt).toInstant().toEpochMilli(), "default");
        }
    }

    private static final Logger log = LoggerFactory.getLogger(PersonnelPositionService.class);
    /** 历史轨迹降采样间隔：1Hz 原始定位不逐点落库，按 10 秒保留低频样本。 */
    private static final long TRACK_INTERVAL_MS = 10_000L;

    private final Map<String, LivePosition> positions = new ConcurrentHashMap<>();
    private final Map<String, Long> lastTrackAt = new ConcurrentHashMap<>();
    private final Map<String, String> lastTrackArea = new ConcurrentHashMap<>();
    private final PersonnelRepository repository;
    private final DomainLivePublisher publisher;
    private final Clock clock;
    private final PersonnelTrackRepository trackRepository;
    /** 本地默认实时位置有效期（毫秒）；当配置 app.personnel.position-ttl-seconds 与 SYS 未给值时使用。 */
    private final long positionTtlMillis;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.module.platform.SysEffectiveConfigClient sysEffectiveConfigClient;

    /** 动态读取当前项目/区域的人员位置有效期（毫秒），SYS 可达优先，回退本地默认。 */
    private long effectiveTtlMillis() {
        if (sysEffectiveConfigClient == null || !sysEffectiveConfigClient.isConfigured()) {
            return positionTtlMillis;
        }
        var ctx = com.bproject.safety.config.ScsCentralScope.current();
        String pid = ctx != null ? ctx.projectId() : null;
        String rid = ctx != null ? ctx.regionId() : null;
        return sysEffectiveConfigClient.personnelPositionTtlSeconds(pid, rid, positionTtlMillis / 1000L) * 1000L;
    }
    /** 已接受上报的采集时间（毫秒），用于拒绝乱序迟到的旧位置帧。 */
    private final Map<String, Long> lastObservedAtMs = new ConcurrentHashMap<>();
    @Autowired(required = false)
    private RuleRuntimeService ruleRuntime;
    @Autowired(required = false)
    private PersonnelZoneRiskService zoneRisk;
    @Autowired(required = false)
    private AlertService alertService;

    /** 测试/旧调用方兼容构造：不落轨迹。 */
    public PersonnelPositionService(PersonnelRepository repository, DomainLivePublisher publisher, Clock clock) {
        this(repository, publisher, clock, null);
    }

    @Autowired
    public PersonnelPositionService(PersonnelRepository repository, DomainLivePublisher publisher, Clock clock,
                                    PersonnelTrackRepository trackRepository,
                                    @org.springframework.beans.factory.annotation.Value("${app.personnel.position-ttl-seconds:30}") long positionTtlSeconds) {
        this.repository = repository;
        this.publisher = publisher;
        this.clock = clock;
        this.trackRepository = trackRepository;
        this.positionTtlMillis = Math.max(5L, positionTtlSeconds) * 1000L;
    }

    public PersonnelPositionService(PersonnelRepository repository, DomainLivePublisher publisher, Clock clock,
                                    PersonnelTrackRepository trackRepository) {
        this(repository, publisher, clock, trackRepository, 30L);
    }

    public LivePosition get(String id) {
        return id == null ? null : positions.get(id);
    }

    /**
     * 上报坐标归一化为底图百分比：显式 coordUnit 为 m/米（或未指定单位但数值明显落在 CAD 米制窗口内）时
     * 按站场米制窗口换算百分比，防止米制值（如 x≈3800）被当作百分比钳到 100 飞到画布右下角。
     */
    public static double[] normalizePercent(double x, double y, String coordUnit) {
        String unit = coordUnit == null ? "" : coordUnit.trim().toLowerCase(java.util.Locale.ROOT);
        boolean explicitMetres = unit.equals("m") || unit.equals("meter") || unit.equals("meters")
                || unit.equals("metre") || unit.equals("metres") || unit.equals("米");
        SitePlan.Window w = SitePlan.get().window();
        boolean looksMetres = (x < -50.0 || x > 150.0 || y < -50.0 || y > 150.0)
                && x >= w.xMin() - 100.0 && x <= w.xMax() + 100.0
                && y >= w.yMin() - 50.0 && y <= w.yMax() + 50.0;
        if (explicitMetres || (unit.isEmpty() && looksMetres)) {
            return SitePlan.get().toPercent(x, y);
        }
        return new double[]{x, y};
    }

    private static OffsetDateTime parseObservedAt(String observedAtIso) {
        if (observedAtIso == null || observedAtIso.isBlank()) return null;
        try {
            return OffsetDateTime.parse(observedAtIso.trim());
        } catch (Exception ex) {
            return null;
        }
    }

    private static String positionSourceName(String sourceKey) {
        if (sourceKey == null || sourceKey.isBlank() || "default".equals(sourceKey)) return "UWB";
        return "UWB·" + sourceKey;
    }

    /**
     * 应用一次人员位置上报。
     *
     * @return 是否命中已登记人员；未知/已删除人员返回 false，调用方据此回传 ignored。
     *         上报方不能成为第二条人员主数据来源，不允许新建人员。
     */
    @org.springframework.transaction.annotation.Transactional
    public boolean apply(String id, Double x, Double y, Integer battery, Double accuracy) {
        return apply(id, x, y, battery, accuracy, null, null, null);
    }

    /**
     * 应用一次带来源与采集时间的位置上报：单位归一 + 迟到帧拒绝 + 多源防互踩。
     * @return true 表示该帧被接受并生效；false 表示人员未知、越权或被防跳规则丢弃。
     */
    @org.springframework.transaction.annotation.Transactional
    public boolean apply(String id, Double x, Double y, Integer battery, Double accuracy,
                         String coordUnit, String observedAtIso, String sourceKey) {
        if (id == null || id.isBlank() || x == null || y == null) {
            return false;
        }
        String key = id.trim();
        if(com.bproject.safety.config.ScsMachineRegistry.current()!=null&&(centralReferences==null||!centralReferences.scopedMachineIngestAllowed(com.bproject.safety.config.ScsCentralScope.Root.PERSONNEL,key)))return false;
        var person = repository.findById(key).orElse(null);
        if (person == null || person.isDeleted) {
            return false;
        }
        double[] pct = normalizePercent(x, y, coordUnit);
        double px = round(clampPercent(pct[0]));
        double py = round(clampPercent(pct[1]));
        String area = resolveArea(px, py);
        long nowMs = clock.millis();
        OffsetDateTime observedDt = parseObservedAt(observedAtIso);
        long rawObservedMs = observedDt != null ? observedDt.toInstant().toEpochMilli() : nowMs;
        long effectiveObservedMs = Math.min(rawObservedMs, nowMs + 5_000L);
        // 在 synchronized(positions) 锁外读取 TTL，杜绝 1~5Hz 定位热路径持锁等待 SYS
        long ttlMs = effectiveTtlMillis();

        synchronized (positions) {
            LivePosition current = positions.get(key);
            Long prevObserved = lastObservedAtMs.get(key);
            if (prevObserved != null && effectiveObservedMs < prevObserved - 1L) {
                return false;
            }
            String incomingSrc = srcKeyOrDefault(sourceKey);
            if (current != null && current.sourceKey() != null && !incomingSrc.equals(current.sourceKey())) {
                long sinceLastReceive = nowMs - current.receivedAtMs();
                // TTL 内已由另一命名来源持续驱动：其他命名来源写入忽略，防止多通道交叉抢点
                if (sinceLastReceive < ttlMs
                        && !"default".equals(current.sourceKey()) && !"default".equals(incomingSrc)) {
                    return false;
                }
            }
            OffsetDateTime displayTime = observedDt != null && observedDt.toInstant().toEpochMilli() <= nowMs + 5_000L
                    ? observedDt : OffsetDateTime.now(clock.withZone(ZONE));
            lastObservedAtMs.put(key, effectiveObservedMs);
            positions.put(key, new LivePosition(
                    px, py, area,
                    battery == null ? null : Math.max(0, Math.min(100, battery)),
                    qualityOf(accuracy),
                    displayTime.toInstant().atZone(ZONE).toOffsetDateTime().toString(),
                    validPoint(pct[0], pct[1]),
                    nowMs,
                    incomingSrc));
        }
        appendTrackSample(key, px, py, area);
        if (zoneRisk != null) {
            boolean valid = validPoint(pct[0], pct[1]);
            var transition = zoneRisk.evaluateTransition(key, px, py, !valid);
            if (valid) {
                emitZoneAlertIfEntered(person, px, py, transition);
            }
        }
        if (ruleRuntime != null) {
            ruleRuntime.evaluateIntrusion(person, px, py, area);
        }
        return true;
    }

    private static String srcKeyOrDefault(String src) {
        return (src == null || src.isBlank()) ? "default" : src.trim();
    }

    /**
     * 按 10 秒/人或区域变化保留一个低频轨迹点；写入失败只记日志，不影响实时位置。
     * 这是“历史轨迹”演示的数据来源，不代表把 1Hz 原始流写进了关系库。
     */
    private void appendTrackSample(String key, double x, double y, String area) {
        if (trackRepository == null) return;
        long now = clock.millis();
        Long last = lastTrackAt.get(key);
        String lastArea = lastTrackArea.get(key);
        boolean due = last == null || now - last >= TRACK_INTERVAL_MS
                || (area != null && !area.equals(lastArea));
        if (!due) return;
        try {
            trackRepository.append(key, x, y, area, OffsetDateTime.now(clock.withZone(ZONE)));
            lastTrackAt.put(key, now);
            if (area != null) lastTrackArea.put(key, area);
        } catch (RuntimeException ex) {
            log.warn("personnel track append failed for {}: {}", key, ex.getMessage());
        }
    }

    /** 实时上报首次进入危险区/缓冲区时自动生成去重告警，便于与「复核解除」闭环联动。 */
    private void emitZoneAlertIfEntered(DemoPersonnel person, double x, double y,
                                        PersonnelZoneRiskService.Transition transition) {
        if (alertService == null || transition == null || transition.fence() == null) {
            return;
        }
        String prev = transition.previousStatus();
        String curr = transition.current().status();
        boolean enteredDanger = !PersonnelZoneRiskService.IN_DANGER.equals(prev)
                && PersonnelZoneRiskService.IN_DANGER.equals(curr);
        boolean enteredBuffer = (PersonnelZoneRiskService.NORMAL.equals(prev)
                || PersonnelZoneRiskService.BUFFER_RECOVERING.equals(prev))
                && PersonnelZoneRiskService.IN_BUFFER.equals(curr);
        if (!enteredDanger && !enteredBuffer) {
            return;
        }
        var machine = ScsMachineRegistry.current();
        if (enteredBuffer && machine != null) {
            return;
        }
        DemoFence fence = transition.fence();
        if (machine != null) {
            ScsCentralScope.bindDerivedMachineAuth(
                    ScsCentralScope.Root.PERSONNEL, person.id, ScsCentralScope.Root.ALERT);
        }
        try {
            if (enteredDanger) {
                String dedup = "PERSON_INTRUSION:" + person.id + ":" + fence.id;
                String riskCode = RiskLevels.normalize(fence.riskCode);
                if (riskCode == null) riskCode = RiskLevels.SEVERE;
                alertService.createRiskAlert(new AlertService.NewRiskAlert(
                        "人员安全", dedup,
                        person.name + "进入" + fence.name, "人员越界", riskCode, fence.area,
                        person.name + "（" + person.jobNo + "）", null, null,
                        DecisionSources.FENCE, fence.id, fence.version, 0,
                        PersonnelEvidence.of(List.of(new AlertEvidence.Point((int) x, (int) y)),
                                fence.area + " · 围栏内", fence.name, person.braceletId, "在线 · 持续震动提醒中", "—"),
                        person.name + " 进入电子围栏 " + fence.name + " 范围",
                        "实时定位空间判定命中（围栏 " + fence.id + " v" + fence.version + "），生成人员越界告警"));
            } else {
                String dedup = "PERSON_BUFFER_WARNING:" + person.id + ":" + fence.id;
                double dist = Polygon2D.distanceToPolygon(x, y, fence.polygon);
                alertService.createRiskAlert(new AlertService.NewRiskAlert(
                        "人员安全", dedup,
                        person.name + "靠近" + fence.name + "隔离带", "靠近禁区", RiskLevels.WARNING, fence.area,
                        person.name + "（" + person.jobNo + "）", null, null,
                        DecisionSources.FENCE, fence.id, fence.version, 0,
                        PersonnelEvidence.of(List.of(new AlertEvidence.Point((int) x, (int) y)),
                                fence.area + " · 隔离缓冲带", fence.name, person.braceletId, "在线 · 预警震动提醒中", "—"),
                        person.name + " 进入外围逻辑缓冲区（距禁区红线约 " + dist + "m）",
                        "实时定位缓冲判定命中（围栏 " + fence.id + " 缓冲区 " + fence.bufferDistance + "m），生成预警告警"));
            }
        } catch (RuntimeException ex) {
            log.warn("zone alert emit failed for {} ({}): {}", person.id, curr, ex.getMessage());
        } finally {
            if (machine != null) ScsCentralScope.clearDerivedMachineAuth();
        }
    }

    /** 一批上报应用完成后统一广播一次，避免 1~5Hz × N 人把 WS 打成事件风暴。 */
    public void announceMoved(List<String> appliedIds) {
        if (appliedIds == null || appliedIds.isEmpty()) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("count", appliedIds.size());
        data.put("personnelIds", new ArrayList<>(appliedIds));
        data.put("source", "ingest");
        publisher.publish(LiveEventTypes.PERSON_MOVED, data);
    }

    /** 当设备运行状态或围栏动态联动状态变化时，重评全部在线人员的位置风险。 */
    public void reEvaluateAllOnline() {
        if (zoneRisk == null) {
            return;
        }
        List<DemoFence> fences = zoneRisk.currentFences();
        // 全员重评循环外仅读取一次 TTL，杜绝 N 人 × SYS 超时雪崩
        long ttlMs = effectiveTtlMillis();
        List<String> changedIds = new ArrayList<>();
        for (DemoPersonnel raw : repository.findAll()) {
            if (raw == null || raw.isDeleted || PersonStatuses.OFFLINE.equals(raw.statusCode)) {
                continue;
            }
            DemoPersonnel p = overlay(raw, ttlMs);
            boolean valid = !p.missingPosition && validPoint(p.x, p.y);
            var transition = zoneRisk.evaluateTransition(p.id, p.x, p.y, !valid, fences);
            if (valid) {
                emitZoneAlertIfEntered(p, p.x, p.y, transition);
            }
            if (!java.util.Objects.equals(transition.previousStatus(), transition.current().status())) {
                changedIds.add(p.id);
            }
        }
        if (!changedIds.isEmpty()) {
            announceMoved(changedIds);
        }
    }

    /**
     * 把最新上报坐标覆盖到台账副本上，不改写台账本身。
     * 内存态按 positionTtlMillis（默认 30s）过期；reportedAt 取数据包采集时间（未传则为接收时刻），不用查询时间代替。
     */
    public DemoPersonnel overlay(DemoPersonnel person) {
        if (person == null) {
            return null;
        }
        LivePosition live = get(person.id);
        long ttlMs = live == null ? positionTtlMillis : effectiveTtlMillis();
        return overlay(person, ttlMs);
    }

    private DemoPersonnel overlay(DemoPersonnel person, long ttlMs) {
        if (person == null) {
            return null;
        }
        DemoPersonnel copy = person.copy();
        LivePosition live = get(person.id);
        if (live != null && clock.millis() - live.receivedAtMs() >= ttlMs) {
            // 上报已过期：不再拿旧内存位置覆盖台账，回到台账基准坐标并标记 expired（前端不计入实时在场）
            synchronized (positions) {
                if (positions.get(person.id) == live) {
                    positions.remove(person.id);
                    lastObservedAtMs.remove(person.id);
                }
            }
            live = null;
            copy.reportedAt = null;
            copy.missingPosition |= !validPoint(copy.x, copy.y);
            copy.positionSource = copy.missingPosition ? "unknown" : "expired";
            copy.lastUpdated = "上报已过期";
            return copy;
        }
        if (live == null) {
            copy.reportedAt = null;
            copy.missingPosition |= !validPoint(copy.x, copy.y);
            copy.positionSource = copy.missingPosition ? "unknown" : "snapshot";
            return copy;
        }
        // 保留原有钳制和轨迹处理，投影不把修正前无效的点当成有效上报。
        copy.missingPosition = !live.validCoordinates();
        copy.x = live.x();
        copy.y = live.y();
        copy.area = live.area();
        if (live.battery() != null) {
            copy.battery = live.battery();
            if (!PersonStatuses.OFFLINE.equals(copy.statusCode)
                    && !BraceletStatuses.OFFLINE.equals(copy.braceletStatusCode)) {
                copy.braceletStatusCode = live.battery() < 20
                        ? BraceletStatuses.LOW_BATTERY
                        : BraceletStatuses.ONLINE;
            }
        }
        copy.positioningQuality = live.quality();
        copy.coordinate = copy.missingPosition ? null : positionSourceName(live.sourceKey()) + " / " + trim(live.x()) + ", " + trim(live.y());
        copy.lastUpdated = copy.missingPosition ? null : "实时";
        copy.reportedAt = live.updatedAt();
        copy.positionSource = copy.missingPosition ? "unknown" : "live";
        return copy;
    }

    private static boolean validPoint(double x, double y) {
        return x >= 0 && x <= 100 && y >= 0 && y <= 100;
    }


    /**
     * 区域判定按 {@link SitePlan} 里 8 大分区的真实轮廓（来自 CAD 图纸）。返回的仍是旧版区域名
     * （"装卸区 A"等），因为字典、告警、分析还在用那套名字；没落在任何分区里的位置归入兜底的"车辆通道"。
     */
    private static String resolveArea(double x, double y) {
        return SitePlan.get().legacyAreaOf(x, y);
    }

    /** 固定作业区名称列表（按改造前的顺序，含兜底的"车辆通道"），供区域在场人数统计等只读消费方使用。 */
    public static List<String> areaNames() {
        return SitePlan.get().legacyAreaNames();
    }

    /** 按百分比坐标解析所属固定作业区的旧版区域名（与人员上报的归属口径一致）。 */
    public static String areaOf(double x, double y) {
        return resolveArea(clampPercent(x), clampPercent(y));
    }

    /** 当前全部实时位置快照（personnel_code → 位置），只读副本。 */
    public Map<String, LivePosition> liveSnapshot() {
        return Map.copyOf(positions);
    }

    private static String qualityOf(Double accuracy) {
        if (accuracy == null || !Double.isFinite(accuracy) || accuracy <= 0) {
            return null;
        }
        if (accuracy <= QUALITY_EXCELLENT_M) {
            return "优秀";
        }
        if (accuracy <= QUALITY_GOOD_M) {
            return "良好";
        }
        return "较低";
    }

    private static double clampPercent(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return 50;
        }
        return Math.max(0, Math.min(100, value));
    }

    private static double round(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static String trim(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }
}
