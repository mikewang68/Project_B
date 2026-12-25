package com.bproject.safety.module.personnel.service;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.geo.Polygon2D;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.service.AlertClosureListener;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.FenceRepository;
import com.bproject.safety.module.fence.service.EquipmentZoneStatusService;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.personnel.model.PersonRiskLevels;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 人员位置风险状态（地图颜色的唯一来源）。
 *
 * <ul>
 *   <li>红（IN_DANGER）：当前位于已生效「危险区域」围栏内。</li>
 *   <li>黄（IN_BUFFER）：当前位于危险区域隔离带内，或位于「预警区域」围栏及其隔离带内。</li>
 *   <li>黄（PENDING_REVIEW）：进过危险区域后已离开，需值班员复核解除，或关联越界告警关闭后自动解除。</li>
 *   <li>黄（BUFFER_RECOVERING）：只进过缓冲区，离开后观察 {@code recoverSeconds} 秒，期间不再进入则自动恢复。</li>
 *   <li>绿（NORMAL）：没有待处理的位置风险。</li>
 * </ul>
 *
 * <p>与实时位置同一取舍，状态保存在内存：刷新页面不丢，后端重启后由下一次上报重新判定。
 * 低电量、离线不参与位置风险颜色。设备区域围栏只用于设备防碰撞，不给人员着色。</p>
 */
@Service
public class PersonnelZoneRiskService implements AlertClosureListener {

    private static final Logger log = LoggerFactory.getLogger(PersonnelZoneRiskService.class);

    public static final String NORMAL = "NORMAL";
    public static final String IN_DANGER = "IN_DANGER";
    public static final String IN_BUFFER = "IN_BUFFER";
    public static final String PENDING_REVIEW = "PENDING_REVIEW";
    public static final String BUFFER_RECOVERING = "BUFFER_RECOVERING";

    private static final String DANGER_KIND = "危险区域";
    private static final String WARNING_KIND = "预警区域";
    private static final String EQUIPMENT_KIND = EquipmentZoneStatusService.EQUIPMENT_KIND;

    private enum Zone { NONE, BUFFER, DANGER }

    private record Hit(Zone zone, DemoFence fence) {
        static final Hit NONE = new Hit(Zone.NONE, null);
    }

    /** 对外投影：风险码、地图态与说明。 */
    public record ZoneView(String status, String label, String fenceName, Integer recoverInSeconds,
                           boolean reviewRequired, String lastReviewBy, String lastReviewAt) {
        public String riskCode() {
            return switch (status) {
                case IN_DANGER -> PersonRiskLevels.HIGH;
                case NORMAL -> PersonRiskLevels.NORMAL;
                default -> PersonRiskLevels.ATTENTION;
            };
        }

        public String state() {
            return switch (status) {
                case IN_DANGER -> "danger";
                case NORMAL -> "normal";
                default -> "warning";
            };
        }
    }

    public record ReviewResult(String personnelId, String status, String reviewedBy, String reviewedAt, String note) {
    }

    /** 一次位置评估的状态跃迁（供位置上报侧在进入危险区/缓冲区时建单）。 */
    public record Transition(String previousStatus, ZoneView current, DemoFence fence) {
    }

    private static final class Track {
        Zone lastZone = Zone.NONE;
        Instant enteredDangerAt;
        boolean reviewRequired;
        String reviewFenceName;
        Instant bufferLeftAt;
        String bufferFenceName;
        String lastReviewBy;
        OffsetDateTime lastReviewAt;
        String lastReviewNote;
    }

    private final Map<String, Track> tracks = new ConcurrentHashMap<>();
    private final FenceRepository fenceRepository;
    private final Clock clock;
    private final long recoverSeconds;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EquipmentZoneStatusService equipmentZoneStatus;

    public PersonnelZoneRiskService(FenceRepository fenceRepository, Clock clock,
                                    @Value("${app.personnel.zone-risk.buffer-recover-seconds:20}") long recoverSeconds) {
        this.fenceRepository = fenceRepository;
        this.clock = clock;
        this.recoverSeconds = Math.max(0, recoverSeconds);
    }

    /** 注入设备区域动态判定服务（主要供单元测试直连使用）。 */
    public void setEquipmentZoneStatus(EquipmentZoneStatusService equipmentZoneStatus) {
        this.equipmentZoneStatus = equipmentZoneStatus;
    }

    /** 返回已附带设备区域动态激活态的围栏快照，供批量评估复用一次设备查询。 */
    public List<DemoFence> currentFences() {
        List<DemoFence> fences = fenceRepository.findAll();
        return equipmentZoneStatus == null ? fences : equipmentZoneStatus.decorateAll(fences);
    }

    public long recoverSeconds() {
        return recoverSeconds;
    }

    /** 按当前坐标推进状态并返回投影；位置缺失时不推进，只沿用已记录的状态。 */
    public ZoneView evaluate(String personId, double x, double y, boolean positionMissing) {
        return evaluate(personId, x, y, positionMissing, fenceRepository.findAll());
    }

    public ZoneView evaluate(String personId, double x, double y, boolean positionMissing, List<DemoFence> fences) {
        return evaluateTransition(personId, x, y, positionMissing, fences).current();
    }

    /** 按当前坐标推进状态并返回前后跃迁及命中围栏。 */
    public Transition evaluateTransition(String personId, double x, double y, boolean positionMissing) {
        return evaluateTransition(personId, x, y, positionMissing, fenceRepository.findAll());
    }

    public Transition evaluateTransition(String personId, double x, double y, boolean positionMissing,
                                         List<DemoFence> fences) {
        if (personId == null) {
            return new Transition(NORMAL, normalView(), null);
        }
        Hit hit = positionMissing || !validPoint(x, y) ? null : locate(x, y, fences);
        Instant now = clock.instant();
        String[] prev = new String[1];
        ZoneView[] out = new ZoneView[1];
        tracks.compute(personId, (id, current) -> {
            Track t = current == null ? new Track() : current;
            prev[0] = view(t, null, now).status();
            if (hit != null) {
                advance(t, hit, now);
            }
            out[0] = view(t, hit, now);
            return t;
        });
        return new Transition(prev[0], out[0], hit == null ? null : hit.fence());
    }

    /**
     * 纯函数只读查询：仅计算当前坐标几何命中并结合既有 Track 只读生成投影，
     * 绝不写入或推进 {@code tracks} 状态机，杜绝 GET 查询静默吞掉后续真实定位上报的边沿告警（P1-04）。
     */
    public ZoneView peek(String personId, double x, double y, boolean positionMissing) {
        return peek(personId, x, y, positionMissing, currentFences());
    }

    public ZoneView peek(String personId, double x, double y, boolean positionMissing, List<DemoFence> fences) {
        if (personId == null) {
            return normalView();
        }
        Hit hit = positionMissing || !validPoint(x, y) ? null : locate(x, y, fences);
        Track t = tracks.get(personId);
        return peekView(t, hit, clock.instant());
    }

    /** 只读把位置风险投影装饰到人员副本上（供所有 GET 接口调用，零状态机副作用）。 */
    public DemoPersonnel peekApply(DemoPersonnel p, List<DemoFence> fences) {
        if (p == null) {
            return null;
        }
        ZoneView v = peek(p.id, p.x, p.y, p.missingPosition, fences);
        decorate(p, v);
        return p;
    }

    /** 把位置风险投影写到人员副本上（带状态推进，仅供模拟等显式写路径调用）；离线人员保持离线灰色。 */
    public DemoPersonnel apply(DemoPersonnel p, List<DemoFence> fences) {
        if (p == null) {
            return null;
        }
        ZoneView v = evaluate(p.id, p.x, p.y, p.missingPosition, fences);
        decorate(p, v);
        return p;
    }

    public static void decorate(DemoPersonnel p, ZoneView v) {
        p.zoneStatus = v.status();
        p.zoneStatusLabel = v.label();
        p.zoneFence = v.fenceName();
        p.zoneRecoverInSeconds = v.recoverInSeconds();
        p.zoneReviewRequired = v.reviewRequired();
        p.zoneLastReviewBy = v.lastReviewBy();
        p.zoneLastReviewAt = v.lastReviewAt();
        if ("offline".equals(p.state)) {
            return;
        }
        p.riskCode = v.riskCode();
        p.state = v.state();
    }

    /** 值班员复核解除：仍在危险区或缓冲区内、或已处于正常状态时拒绝（先只读判定，拒绝时不空写或推进状态机）。 */
    public ReviewResult review(String personId, double x, double y, boolean positionMissing,
                               String operator, String note) {
        ZoneView current = peek(personId, x, y, positionMissing);
        if (IN_DANGER.equals(current.status()) || IN_BUFFER.equals(current.status())) {
            throw ApiException.unprocessable("人员仍在" + (IN_DANGER.equals(current.status()) ? "危险区" : "缓冲区")
                    + "内，离开后才能复核解除");
        }
        if (NORMAL.equals(current.status())) {
            throw ApiException.unprocessable("当前人员处于正常状态，无需复核解除");
        }
        OffsetDateTime at = OffsetDateTime.now(clock);
        tracks.compute(personId, (id, existing) -> {
            Track t = existing == null ? new Track() : existing;
            t.lastZone = Zone.NONE;
            t.enteredDangerAt = null;
            t.reviewRequired = false;
            t.reviewFenceName = null;
            t.bufferLeftAt = null;
            t.bufferFenceName = null;
            t.lastReviewBy = operator;
            t.lastReviewAt = at;
            t.lastReviewNote = note;
            return t;
        });
        log.info("personnel zone review cleared: person={} operator={} note={}", personId, operator, note);
        return new ReviewResult(personId, NORMAL, operator, at.toString(), note);
    }

    /** 演示恢复：清掉该人员的全部位置风险记录。 */
    public void reset(String personId) {
        if (personId != null) {
            tracks.remove(personId);
        }
    }

    public void resetAll() {
        tracks.clear();
    }

    /** 关联的越界/靠近告警闭环后，等同一次复核解除（人员已离开对应区域时生效）。 */
    @Override
    public void onAlertClosed(DemoAlert alert) {
        String key = alert == null || alert.dedupKey == null ? "" : alert.dedupKey.trim();
        boolean isIntrusion = key.startsWith("PERSON_INTRUSION:");
        boolean isBuffer = key.startsWith("PERSON_BUFFER_WARNING:");
        if (!isIntrusion && !isBuffer) {
            return;
        }
        String[] parts = key.split(":");
        if (parts.length < 2) {
            return;
        }
        String personId = parts[1].trim();
        String reviewer = alert.reviewUser == null || alert.reviewUser.isBlank() ? "告警闭环" : alert.reviewUser;
        tracks.computeIfPresent(personId, (id, t) -> {
            boolean changed = false;
            if (isIntrusion && t.reviewRequired && t.lastZone != Zone.DANGER) {
                t.enteredDangerAt = null;
                t.reviewRequired = false;
                t.reviewFenceName = null;
                t.bufferLeftAt = null;
                t.bufferFenceName = null;
                changed = true;
            }
            if (isBuffer && t.bufferLeftAt != null && t.lastZone == Zone.NONE) {
                t.bufferLeftAt = null;
                t.bufferFenceName = null;
                changed = true;
            }
            if (changed) {
                t.lastReviewBy = reviewer;
                t.lastReviewAt = OffsetDateTime.now(clock);
                t.lastReviewNote = "关联告警 " + alert.id + " 已关闭";
            }
            return t;
        });
    }

    // ---------- 内部 ----------

    private void advance(Track t, Hit hit, Instant now) {
        switch (hit.zone()) {
            case DANGER -> {
                if (t.lastZone != Zone.DANGER || t.enteredDangerAt == null) {
                    t.enteredDangerAt = now;
                }
                t.reviewRequired = true;
                t.reviewFenceName = hit.fence().name;
                t.bufferLeftAt = null;
            }
            case BUFFER -> {
                t.enteredDangerAt = null;
                t.bufferLeftAt = null;
                t.bufferFenceName = hit.fence().name;
            }
            case NONE -> {
                t.enteredDangerAt = null;
                if (t.lastZone == Zone.BUFFER) {
                    t.bufferLeftAt = now;
                }
            }
        }
        t.lastZone = hit.zone();
    }

    private ZoneView peekView(Track t, Hit hit, Instant now) {
        Zone zone = hit != null ? hit.zone() : (t != null ? t.lastZone : Zone.NONE);
        String lastReviewBy = t != null ? t.lastReviewBy : null;
        String reviewAt = (t != null && t.lastReviewAt != null) ? t.lastReviewAt.toString() : null;
        if (zone == Zone.DANGER) {
            String fence = (hit != null && hit.fence() != null)
                    ? hit.fence().name
                    : (t != null ? t.reviewFenceName : null);
            return new ZoneView(IN_DANGER, "危险区内", fence, null, true, lastReviewBy, reviewAt);
        }
        if (zone == Zone.BUFFER) {
            String fence = (hit != null && hit.fence() != null)
                    ? hit.fence().name
                    : (t != null ? t.bufferFenceName : null);
            return new ZoneView(IN_BUFFER, "缓冲区内", fence, null, t != null && t.reviewRequired, lastReviewBy, reviewAt);
        }
        if (t != null && t.reviewRequired) {
            return new ZoneView(PENDING_REVIEW, "离开危险区 · 待复核", t.reviewFenceName, null, true,
                    lastReviewBy, reviewAt);
        }
        if (t != null && t.bufferLeftAt != null) {
            long elapsed = Duration.between(t.bufferLeftAt, now).toSeconds();
            if (elapsed < recoverSeconds) {
                int remaining = (int) (recoverSeconds - elapsed);
                return new ZoneView(BUFFER_RECOVERING, "离开缓冲区 · " + remaining + " 秒后恢复",
                        t.bufferFenceName, remaining, false, lastReviewBy, reviewAt);
            }
        } else if (t != null && t.lastZone == Zone.BUFFER && recoverSeconds > 0) {
            int remaining = (int) recoverSeconds;
            return new ZoneView(BUFFER_RECOVERING, "离开缓冲区 · " + remaining + " 秒后恢复",
                    t.bufferFenceName, remaining, false, lastReviewBy, reviewAt);
        }
        return new ZoneView(NORMAL, "正常", null, null, false, lastReviewBy, reviewAt);
    }

    private ZoneView view(Track t, Hit hit, Instant now) {
        Zone zone = hit != null ? hit.zone() : t.lastZone;
        String reviewAt = t.lastReviewAt == null ? null : t.lastReviewAt.toString();
        if (zone == Zone.DANGER) {
            String fence = hit != null && hit.fence() != null ? hit.fence().name : t.reviewFenceName;
            return new ZoneView(IN_DANGER, "危险区内", fence, null, true, t.lastReviewBy, reviewAt);
        }
        if (zone == Zone.BUFFER) {
            String fence = hit != null && hit.fence() != null ? hit.fence().name : t.bufferFenceName;
            return new ZoneView(IN_BUFFER, "缓冲区内", fence, null, t.reviewRequired, t.lastReviewBy, reviewAt);
        }
        if (t.reviewRequired) {
            return new ZoneView(PENDING_REVIEW, "离开危险区 · 待复核", t.reviewFenceName, null, true,
                    t.lastReviewBy, reviewAt);
        }
        if (t.bufferLeftAt != null) {
            long elapsed = Duration.between(t.bufferLeftAt, now).toSeconds();
            if (elapsed < recoverSeconds) {
                int remaining = (int) (recoverSeconds - elapsed);
                return new ZoneView(BUFFER_RECOVERING, "离开缓冲区 · " + remaining + " 秒后恢复",
                        t.bufferFenceName, remaining, false, t.lastReviewBy, reviewAt);
            }
            t.bufferLeftAt = null;
            t.bufferFenceName = null;
        }
        return new ZoneView(NORMAL, "正常", null, null, false, t.lastReviewBy, reviewAt);
    }

    private ZoneView normalView() {
        return new ZoneView(NORMAL, "正常", null, null, false, null, null);
    }

    private Hit locate(double x, double y, List<DemoFence> fences) {
        if (fences == null) {
            return Hit.NONE;
        }
        List<com.bproject.safety.module.collision.model.DemoCollisionDevice> cachedDevices = null;
        Hit buffer = null;
        for (DemoFence f : fences) {
            if (f == null || f.isDeleted || !FenceStatuses.EFFECTIVE.equals(f.statusCode)
                    || f.polygon == null || f.polygon.size() < 3) {
                continue;
            }
            boolean danger = DANGER_KIND.equals(f.kind);
            if (!danger && EQUIPMENT_KIND.equals(f.kind)) {
                if (Boolean.TRUE.equals(f.dynamicActive)) {
                    danger = true;
                } else if (f.dynamicActive == null && equipmentZoneStatus != null) {
                    if (cachedDevices == null) {
                        cachedDevices = equipmentZoneStatus.currentDevices();
                    }
                    danger = equipmentZoneStatus.evaluate(f, cachedDevices).active();
                }
            }
            boolean warning = WARNING_KIND.equals(f.kind);
            if (!danger && !warning) {
                continue;
            }
            boolean inside = Polygon2D.contains(x, y, f.polygon, f.holes);
            if (inside && danger) {
                return new Hit(Zone.DANGER, f);
            }
            // 注意：isInBufferZone 仅判定外环外侧的隔离带；落在镂空孔洞内（如卫生间/维修间/翻箱室）不算进外环缓冲区
            if (buffer == null && (inside
                    || Polygon2D.isInBufferZone(x, y, f.polygon, Math.max(0, f.bufferDistance)))) {
                buffer = new Hit(Zone.BUFFER, f);
            }
        }
        return buffer != null ? buffer : Hit.NONE;
    }

    private static boolean validPoint(double x, double y) {
        return Double.isFinite(x) && Double.isFinite(y) && x >= 0 && x <= 100 && y >= 0 && y <= 100;
    }
}
