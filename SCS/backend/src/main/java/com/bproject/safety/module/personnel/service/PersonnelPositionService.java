package com.bproject.safety.module.personnel.service;

import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventTypes;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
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

    /** 一次上报解析后的位置快照。 */
    public record LivePosition(double x, double y, String area, Integer battery,
                               String quality, String updatedAt, boolean validCoordinates) {
        public LivePosition(double x, double y, String area, Integer battery, String quality, String updatedAt) {
            this(x, y, area, battery, quality, updatedAt, validPoint(x, y));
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
    @Autowired(required = false)
    private RuleRuntimeService ruleRuntime;

    /** 测试/旧调用方兼容构造：不落轨迹。 */
    public PersonnelPositionService(PersonnelRepository repository, DomainLivePublisher publisher, Clock clock) {
        this(repository, publisher, clock, null);
    }

    @Autowired
    public PersonnelPositionService(PersonnelRepository repository, DomainLivePublisher publisher, Clock clock,
                                    PersonnelTrackRepository trackRepository) {
        this.repository = repository;
        this.publisher = publisher;
        this.clock = clock;
        this.trackRepository = trackRepository;
    }

    public LivePosition get(String id) {
        return id == null ? null : positions.get(id);
    }

    /**
     * 应用一次人员位置上报。
     *
     * @return 是否命中已登记人员；未知/已删除人员返回 false，调用方据此回传 ignored。
     *         上报方不能成为第二条人员主数据来源，不允许新建人员。
     */
    @org.springframework.transaction.annotation.Transactional
    public boolean apply(String id, Double x, Double y, Integer battery, Double accuracy) {
        if (id == null || id.isBlank() || x == null || y == null) {
            return false;
        }
        String key = id.trim();
        if(com.bproject.safety.config.ScsMachineRegistry.current()!=null&&(centralReferences==null||!centralReferences.scopedMachineIngestAllowed(com.bproject.safety.config.ScsCentralScope.Root.PERSONNEL,key)))return false;
        var person = repository.findById(key).orElse(null);
        if (person == null || person.isDeleted) {
            return false;
        }
        double px = clampPercent(x);
        double py = clampPercent(y);
        String area = resolveArea(px, py);
        positions.put(key, new LivePosition(
                round(px),
                round(py),
                area,
                battery == null ? null : Math.max(0, Math.min(100, battery)),
                qualityOf(accuracy),
                OffsetDateTime.now(clock.withZone(ZONE)).toString(), validPoint(x, y)));
        appendTrackSample(key, round(px), round(py), area);
        if (ruleRuntime != null) {
            ruleRuntime.evaluateIntrusion(person, round(px), round(py), area);
        }
        return true;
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

    /**
     * 把最新上报坐标覆盖到台账副本上，不改写台账本身。
     * 当前内存态没有 TTL；reportedAt 取接收时刻，不能用台账更新时间或查询时间代替。
     */
    public DemoPersonnel overlay(DemoPersonnel person) {
        if (person == null) {
            return null;
        }
        DemoPersonnel copy = person.copy();
        LivePosition live = get(person.id);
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
        }
        copy.positioningQuality = live.quality();
        copy.coordinate = copy.missingPosition ? null : "UWB / " + trim(live.x()) + ", " + trim(live.y());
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
