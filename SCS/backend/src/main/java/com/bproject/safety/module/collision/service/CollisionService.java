package com.bproject.safety.module.collision.service;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsMachineRegistry;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.LiveEventTypes;
import com.bproject.safety.module.alert.dto.AlertRequests.LinkageRequest;
import com.bproject.safety.module.alert.dto.AlertRequests.TakeoverRequest;
import com.bproject.safety.module.alert.model.AlertEvidence.CollisionEvidence;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.collision.model.CollisionRiskLevels;
import com.bproject.safety.module.collision.model.CollisionStep;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.model.DistancePoint;
import com.bproject.safety.module.collision.model.PairState;
import com.bproject.safety.module.collision.model.SensorHealth;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.rule.service.RuleRuntimeService;
import com.bproject.safety.module.rule.service.RuleRuntimeService.MatchedRule;
import jakarta.annotation.PostConstruct;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 设备防碰撞业务服务（Backend Demo）：设备台账、配对距离、风险计算、接近模拟、联动、人工接管。
 *
 * <p>风险阈值沿用前端旧 Mock：≥10m 安全 / 6~10m 预警 / 3~6m 严重 / &lt;3m 紧急（雷达断数为待确认）。
 * 严重首次经 {@link AlertService#createRiskAlert} 建单，紧急升级同一 Alert（去重键 COLLISION:a:b），
 * 不建立第二套碰撞告警库；联动 / 接管复用 Alert 主链能力，三端共享同一 Timeline。</p>
 */
@Service
public class CollisionService {

    private static final double[] APPROACH_SEQUENCE = {9.2, 7.1, 5.4, 3.8, 2.8};
    private static final double INIT_DISTANCE = 12.6;

    private final CollisionRepository repository;
    private final AlertService alertService;
    private final DomainLivePublisher publisher;
    private final Clock clock;
    private final LiveEventGate gate;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RuleRuntimeService ruleRuntime;
    /** 未注入时按“模拟关闭”处理。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.support.demo.DemoFeatureGuard demoGuard;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.module.platform.SysEffectiveConfigClient sysEffectiveConfigClient;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.bproject.safety.module.personnel.service.PersonnelPositionService> personnelPositions;
    private final Map<String, PairState> pairs = new LinkedHashMap<>();
    /** 演示/人工切换的设备运行状态覆盖，防止外部 1Hz 模拟器心跳把「待机」刷回「作业中」。 */
    private final java.util.concurrent.ConcurrentHashMap<String, String> manualStatusOverrides =
            new java.util.concurrent.ConcurrentHashMap<>();

    public CollisionService(CollisionRepository repository, AlertService alertService,
                            DomainLivePublisher publisher, Clock clock, LiveEventGate gate) {
        this.repository = repository;
        this.alertService = alertService;
        this.publisher = publisher;
        this.clock = clock;
        this.gate = gate;
    }

    @PostConstruct
    void initPairs() {
        resetAllPairs();
    }

    /** 重置全部配对运行态（测试隔离 / 演示复位用，不删除已生成的 Alert）。 */
    public synchronized void resetAllPairs() {
        manualStatusOverrides.clear();
        var registered = pairs.values().stream().filter(pair -> pair.pairId != null).toList();
        pairs.clear();
        pairs.put("VEH-07", new PairState("VEH-07", "TIP-02", INIT_DISTANCE, initialTrend(INIT_DISTANCE)));
        pairs.put("VEH-08", new PairState("VEH-08", "CRANE-01", 14.0, initialTrend(14.0)));
        for (PairState pair : registered) {
            pairs.put(pair.currentId, new PairState(pair.currentId, pair.relatedId, pair.pairId,
                    INIT_DISTANCE, initialTrend(INIT_DISTANCE)));
        }
    }

    public synchronized void registerSimulationPair(String pairId, DemoCollisionDevice first, DemoCollisionDevice second) {
        if (repository.findById(first.id).isEmpty()) repository.save(first);
        if (repository.findById(second.id).isEmpty()) repository.save(second);
        pairs.put(first.id, new PairState(first.id, second.id, pairId, INIT_DISTANCE, initialTrend(INIT_DISTANCE)));
    }

    private List<DistancePoint> initialTrend(double end) {
        double[] seed = {15.4, 14.8, 15.1, 14.4, 13.9, 14.2, 13.5, 13.1, 12.9};
        List<DistancePoint> points = new ArrayList<>();
        int base = -27;
        for (double v : seed) {
            points.add(new DistancePoint(base + "s", v));
            base += 3;
        }
        points.add(new DistancePoint("现在", end));
        return points;
    }

    // ---------- 查询（review-#3：与写方法共用人服务监视器，pairs 为 LinkedHashMap，
    //     无锁读曾与 resetAllPairs 并发可抛 ConcurrentModificationException）----------

    public synchronized List<DemoCollisionDevice> devices(String type) {
        return repository.findAll().stream()
                .filter(d -> type == null || type.isBlank() || type.equals(d.type))
                .map(this::decorate)
                .toList();
    }

    public synchronized DemoCollisionDevice get(String id) {
        return decorate(requireDevice(id));
    }

    public synchronized PairView pair(String currentId, String relatedId) {
        PairState pair = resolvePair(currentId != null ? currentId : relatedId);
        return PairView.of(pair, OffsetDateTime.now(clock).toString(), receiptSteps(pair));
    }

    /** 同一帧只读取一次配对状态，双方都在可见台账中才投影。初始距离不能作为安全读数。 */
    public synchronized Map<String, String> currentRiskCodes(Set<String> visibleIds) {
        Map<String, String> risks = new LinkedHashMap<>();
        for (PairState pair : pairs.values()) {
            if (!visibleIds.contains(pair.currentId) || !visibleIds.contains(pair.relatedId)) continue;
            if (pair.radarDown || !SensorHealth.NORMAL.equals(pair.healthCode) || pair.updatedAt == null) continue;
            risks.putIfAbsent(pair.currentId, pair.riskCode);
            risks.putIfAbsent(pair.relatedId, pair.riskCode);
        }
        return Map.copyOf(risks);
    }

    /** 态势地图使用的配对测距只读快照（与 currentRiskCodes 共享同一服务监视器，保证同帧一致）。 */
    public record PairSnapshot(String id, String fromId, String toId, Double distance, Double relSpeed,
                               String direction, String riskCode, String risk, String state,
                               boolean radarDown, String alertId, boolean live,
                               Double lateralOffset, Double verticalClearance, Double hookHeight,
                               Double vehicleHeight, Boolean collinear, Double ttcSeconds,
                               String mitigationCode, String mitigationLabel) {}

    public List<PairSnapshot> visiblePairs(Set<String> visibleIds) {
        // 阈值读取放到 synchronized 锁外，避免 SYS 抖动阻塞热路径监视器
        double[] visThresholds = collisionThresholds();
        synchronized (this) {
            List<PairSnapshot> list = new ArrayList<>();
            for (PairState pair : pairs.values()) {
                if (!visibleIds.contains(pair.currentId) || !visibleIds.contains(pair.relatedId)) continue;
                boolean uncertain = pair.radarDown || !SensorHealth.NORMAL.equals(pair.healthCode);
                boolean live = pair.updatedAt != null;
                String riskCode;
                String risk;
                String state;
                Double distance;
                if (uncertain) {
                    distance = null;
                    riskCode = null;
                    risk = "待确认";
                    state = "uncertain";
                } else {
                    distance = pair.distance;
                    riskCode = live ? pair.riskCode : null;
                    boolean spatialMitigated = live && distance < visThresholds[0]
                            && ("HEIGHT_CLEAR".equals(pair.mitigationCode) || "PARALLEL_PASS".equals(pair.mitigationCode));
                    if (spatialMitigated) {
                        risk = pair.mitigationLabel != null ? pair.mitigationLabel : "空间安全";
                        state = "mitigated";
                    } else {
                        String code = live ? pair.riskCode : CollisionRiskLevels.SAFE;
                        String label = CollisionRiskLevels.label(code);
                        risk = label != null ? label : "安全";
                        state = (CollisionRiskLevels.URGENT.equals(code) || CollisionRiskLevels.SEVERE.equals(code))
                                ? "danger"
                                : CollisionRiskLevels.WARNING.equals(code) ? "warning" : "normal";
                    }
                }
                list.add(new PairSnapshot(
                        pair.currentId + ":" + pair.relatedId,
                        pair.currentId,
                        pair.relatedId,
                        distance,
                        uncertain ? null : pair.relSpeed,
                        pair.direction,
                        riskCode,
                        risk,
                        state,
                        pair.radarDown,
                        pair.activeAlertId,
                        live,
                        uncertain ? null : pair.lateralOffset,
                        uncertain ? null : pair.verticalClearance,
                        uncertain ? null : pair.hookHeight,
                        uncertain ? null : pair.vehicleHeight,
                        uncertain ? null : pair.collinear,
                        uncertain ? null : pair.ttcSeconds,
                        uncertain ? null : pair.mitigationCode,
                        uncertain ? null : pair.mitigationLabel));
            }
            return List.copyOf(list);
        }
    }

    /** 趋势返回快照副本：可变 List 不得逃逸服务监视器。 */
    public synchronized List<DistancePoint> trend(String id) {
        return List.copyOf(resolvePair(id).trend);
    }

    private DemoCollisionDevice decorate(DemoCollisionDevice d) {
        PairState pair = pairOfDevice(d.id);
        if (pair == null) {
            return d;
        }
        d.riskCode = pair.riskCode;
        d.healthCode = pair.healthCode;
        // 健康三态与设备端口径一致：断数 / 数据异常 / 正常，避免 degrade 被显示成正常
        d.radarStatus = pair.radarDown ? "数据中断"
                : SensorHealth.UNCERTAIN.equals(pair.healthCode) ? "数据异常" : "正常";
        if (pair.deviceStopped && d.id.equals(pair.currentId)) {
            d.status = "已停止";
            d.speed = 0;
        }
        d.controlStatus = pair.controlFailure ? "状态未确认"
                : pair.deviceStopped ? "停机已确认" : d.controlStatus;
        d.latestAlertId = pair.activeAlertId;
        if (pair.activeAlertId != null) {
            d.latestAlert = "未处理碰撞告警 " + pair.activeAlertId;
        }
        return d;
    }

    // ---------- 模拟器（SIMULATED） ----------

    @Transactional
    public SimulateResult simulate(String deviceId, String scenario) {
        // 阈值读取放在 synchronized 锁外，避免 SYS 外呼阻塞监视器
        ThresholdSnapshot thresholds = snapshotThresholds();
        synchronized (this) {
            PairState pair = resolvePair(deviceId);
            String s = scenario == null ? "approach" : scenario;
            // Phase B：建单 / 升级 / 设备 save 全部完成后再统一广播（含中途的 risk_changed）。
            gate.buffer(() -> {
                switch (s) {
                    case "approach" -> advanceApproach(pair, thresholds);
                    case "radarDown" -> toggleRadar(pair, true, thresholds);
                    case "radarRecover", "reset" -> resetPair(pair);
                    case "linkageFail" -> linkageFail(pair);
                    default -> throw ApiException.unprocessable("不支持的模拟场景: " + s);
                }
                broadcastPair(pair, "collision.changed");
            });
            return SimulateResult.of(pair, decorate(requireDevice(pair.currentId)),
                    decorate(requireDevice(pair.relatedId)), receiptSteps(pair));
        }
    }

    private void advanceApproach(PairState pair, ThresholdSnapshot thresholds) {
        if (pair.radarDown) {
            resetPair(pair);
        }
        if (pair.approachIndex >= APPROACH_SEQUENCE.length) {
            pair.approachIndex = 0;
            resetPair(pair);
        }
        double value = APPROACH_SEQUENCE[pair.approachIndex++];
        applyDistance(pair, value, 1.8, pair.direction, null, thresholds);
    }

    private static final double LATERAL_SAFE_METRES = 2.5;
    private static final double VERTICAL_SAFE_CLEARANCE_METRES = 1.5;

    private void applyDistance(PairState pair, double value, double relSpeed, String direction,
                               ExternalRadarReading reading, ThresholdSnapshot thresholds) {
        String before = pair.riskCode;
        String priorAlertId = pair.activeAlertId;
        pair.distance = value;
        pair.relSpeed = relSpeed;
        if (direction != null && !direction.isBlank()) {
            pair.direction = direction;
        }
        pair.trend = new ArrayList<>(pair.trend.subList(Math.max(0, pair.trend.size() - 13), pair.trend.size()));
        pair.trend.add(new DistancePoint("现在", value));

        // 多维空间与运动因子计算（缺失或越界非有限值时保持 null，退回传统距离口径，防极值误触发缓解洗白）
        Double lateral = sanitizeBounded(reading != null ? reading.lateralOffset() : null, 0.0, 200.0);
        if (lateral != null) {
            lateral = Math.round(lateral * 100.0) / 100.0;
        }
        Double hookH = sanitizeBounded(reading != null ? reading.hookHeight() : null, 0.0, 60.0);
        Double vehH = sanitizeBounded(reading != null ? reading.vehicleHeight() : null, 0.5, 25.0);
        Double rawClearance = sanitizeBounded(reading != null ? reading.heightClearance() : null, -25.0, 60.0);
        Double clearance = null;
        if (rawClearance != null) {
            clearance = Math.round(rawClearance * 100.0) / 100.0;
        } else if (hookH != null && vehH != null) {
            clearance = Math.round((hookH - vehH) * 100.0) / 100.0;
        }
        Boolean collinear = reading != null ? reading.collinear() : null;
        if (collinear == null && lateral != null) {
            collinear = lateral <= LATERAL_SAFE_METRES;
        }
        pair.lateralOffset = lateral;
        pair.hookHeight = hookH;
        pair.vehicleHeight = vehH;
        pair.verticalClearance = clearance;
        pair.collinear = collinear;
        pair.ttcSeconds = relSpeed > 0.05 ? Math.round((value / relSpeed) * 10.0) / 10.0 : null;

        String mitigationCode = null;
        String mitigationLabel = null;
        double warningM = thresholds.warningM(), severeM = thresholds.severeM(), urgentM = thresholds.urgentM();
        if (value < warningM) {
            if (Boolean.FALSE.equals(collinear) || (lateral != null && lateral > LATERAL_SAFE_METRES)) {
                mitigationCode = "PARALLEL_PASS";
                mitigationLabel = "平行错车";
            } else if (clearance != null && clearance > VERTICAL_SAFE_CLEARANCE_METRES) {
                mitigationCode = "HEIGHT_CLEAR";
                mitigationLabel = "高空错层";
            } else if (relSpeed < -0.15) {
                mitigationCode = "RECEDING";
                mitigationLabel = "正在远离";
            }
        }
        pair.mitigationCode = mitigationCode;
        pair.mitigationLabel = mitigationLabel;

        pair.riskCode = mitigationCode != null ? CollisionRiskLevels.SAFE : riskCodeOf(value, thresholds);
        pair.healthCode = SensorHealth.NORMAL;
        pair.updatedAt = OffsetDateTime.now(clock);

        if (mitigationCode != null) {
            step(pair, "detect", "success", "多维判定为" + mitigationLabel + "，无碰撞干涉");
            if (!before.equals(pair.riskCode)) {
                broadcastPair(pair, LiveEventTypes.COLLISION_RISK_CHANGED);
            }
            return;
        }

        if (value < warningM) {
            step(pair, "detect", "success", "识别到设备持续接近");
            if (pair.pairId == null) {
                if (scriptedLinkage()) {
                    step(pair, "alarm", "success", "现场声光提醒已触发");
                    step(pair, "driver", "success", "司机终端安全提醒已推送");
                } else {
                    step(pair, "alarm", "waiting", "未收到现场声光设备回执");
                    step(pair, "driver", "waiting", "未收到车载终端回执");
                }
            }
        }
        var matchedRule = ruleRuntime == null
                ? java.util.Optional.<MatchedRule>empty()
                : ruleRuntime.matchCollision(value);
        if (matchedRule.isPresent()) {
            step(pair, "slow", "success", scriptedLinkage()
                    ? "规则阈值命中，减速与避让建议已推送设备控制层" : "规则阈值命中，建议减速避让，请现场通知司机");
            ensureCollisionAlert(pair, CollisionRiskLevels.SEVERE, matchedRule.get());
        } else if (value <= Math.min(severeM, thresholds.severeAlertM())) {
            step(pair, "slow", "success", scriptedLinkage()
                    ? "减速与避让建议已推送设备控制层" : "建议减速避让，请现场通知司机");
            ensureCollisionAlert(pair, CollisionRiskLevels.SEVERE, null);
        }
        if (value < urgentM) {
            step(pair, "stop", pair.deviceStopped ? "success" : "running",
                    pair.deviceStopped ? "已接收本体安全停机状态回执"
                            : scriptedLinkage() ? "已向设备控制层推送紧急防护告警（非停机指令），本体保护由本地 PLC 独立执行"
                            : "等待设备上报停机状态，本体保护由本地 PLC 独立执行");
            ensureCollisionAlert(pair, CollisionRiskLevels.SEVERE, matchedRule.orElse(null));
            if (pair.activeAlertId != null) {
                // 持续处于 <3m 时每个轮询周期都会走到这里；已 URGENT 的告警不重复升级，
                // 避免每 2 秒追加一条 ESCALATED 时间线/广播。
                DemoAlert current = alertService.get(pair.activeAlertId);
                if (!RiskLevels.URGENT.equals(current.riskCode)) {
                    DemoAlert upgraded = alertService.upgradeRisk(pair.activeAlertId, RiskLevels.URGENT,
                            "相对距离降至 " + value + "m，达到紧急碰撞阈值");
                    pair.activeAlertId = upgraded.id;
                }
            }
        }
        boolean riskChanged = !before.equals(pair.riskCode);
        if (pair.pairId != null && pair.activeAlertId != null
                && (riskChanged || !pair.activeAlertId.equals(priorAlertId))
                && RiskLevels.isHigh(CollisionRiskLevels.toAlertRiskCode(pair.riskCode))) {
            DemoAlert alert = alertService.get(pair.activeAlertId);
            alertService.linkage(alert.id, null, "sound-light:" + alert.id + ":" + alert.riskCode);
        }
        if (riskChanged) {
            broadcastPair(pair, LiveEventTypes.COLLISION_RISK_CHANGED);
        }
    }

    /** 未配对设备没有声光 / 车载终端 / 控制层回执，“已触发、已推送”只在模拟开启时作为演示脚本出现。 */
    private boolean scriptedLinkage() {
        return demoGuard != null && demoGuard.isSimulatorEnabled();
    }

    private List<CollisionStep> receiptSteps(PairState pair) {
        if (pair.pairId == null || pair.activeAlertId == null) return List.copyOf(pair.steps);
        var receipt = alertService.get(pair.activeAlertId).linkage.stream()
                .filter(step -> "sound-light".equals(step.id()) && !"wait".equals(step.state()))
                .findFirst();
        return pair.steps.stream().map(step -> "alarm".equals(step.id()) && receipt.isPresent()
                ? step.with(receipt.get().state(), receipt.get().detail()) : step).toList();
    }

    /** 严重风险首次建单；同一设备对存在未关闭告警时复用（去重），紧急阶段只升级不新建。 */
    private void ensureCollisionAlert(PairState pair, String collisionRiskCode) {
        ensureCollisionAlert(pair, collisionRiskCode, null);
    }

    private void ensureCollisionAlert(PairState pair, String collisionRiskCode, MatchedRule matchedRule) {
        var machine = ScsMachineRegistry.current();
        boolean pairOwned = machine != null
                && machine.owns(ScsCentralScope.Root.COLLISION, pair.currentId);
        // 命名机器来源首次接管时，把旧共享 key/公共底座留下的无范围戳未关闭告警
        // 认领到当前来源的元组后复用（否则 scoped 查询看不到它，会重复建单）。
        DemoAlert open = pairOwned
                ? alertService.findOpenByDedupKeyForMachine(dedupKey(pair), machine.scope())
                : alertService.findOpenByDedupKey(dedupKey(pair));
        if (open != null) {
            pair.activeAlertId = open.id;
            return;
        }
        if (pair.activeAlertId != null) {
            pair.activeAlertId = null;
        }
        var allowedMachine = pairOwned ? machine : null;
        DemoCollisionDevice cur = resolvePairDevice(pair.currentId, allowedMachine);
        DemoCollisionDevice rel = resolvePairDevice(pair.relatedId, allowedMachine);
        String alertRiskCode = CollisionRiskLevels.toAlertRiskCode(collisionRiskCode);
        // 防碰撞仍由实时距离判定；有匹配规则时把规则编号/版本写入 ruleCode/ruleVersion。
        DemoAlert alert = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                "设备防碰撞", dedupKey(pair),
                cur.name + "距离" + rel.name + "过近", "设备距离风险", alertRiskCode,
                firstArea(cur.area, rel.area), cur.name + " / " + rel.name,
                matchedRule != null ? matchedRule.code() : null,
                matchedRule != null ? matchedRule.version() : null,
                DecisionSources.COLLISION, pair.pairId, null, 0,
                CollisionEvidence.of(pair.distance, pair.relSpeed,
                        pair.trend.stream().map(DistancePoint::value).toList(),
                        pair.radarDown ? "数据中断" : "正常", "预测制动距离 2.4m"),
                "毫米波雷达检测到设备持续接近，当前距离 " + pair.distance + "m",
                "防碰撞风险计算命中" + CollisionRiskLevels.label(collisionRiskCode) + "阈值，生成设备防碰撞告警"));
        pair.activeAlertId = alert.id;
        // Phase B：显式持久化当前设备的 latestAlertId（copy-on-write 后不再有内部引用魔法）。
        cur.latestAlertId = alert.id;
        repository.save(cur);
    }

    /**
     * 命名机器来源只登记了配对设备，但历史台账行可能仍是无范围戳的 legacy 行。
     * 先走常规（按当前会话范围）读取；读不到时，仅在“当前机器来源确实拥有该设备”的前提下
     * 做一次无范围读取，用于生成告警所需的设备名/区域。普通用户会话与 legacy 通道行为不变。
     */
    private DemoCollisionDevice resolvePairDevice(String id, ScsMachineRegistry.Binding machine) {
        var scoped = repository.findById(id);
        if (scoped.isPresent()) return scoped.get();
        // 对端设备由服务端固定配对关系确定，不需要出现在来源对象清单里；
        // 只要来源确实拥有上报的当前设备，就允许读同一配对的对端（仍限制为
        // 无范围 legacy 行或来源自己的元组，见 findByIdUnscoped）。
        if (machine != null) return repository.findByIdUnscoped(id, machine.scope()).orElseThrow();
        return scoped.orElseThrow();
    }

    private void toggleRadar(PairState pair, boolean down, ThresholdSnapshot thresholds) {
        pair.radarDown = down;
        pair.radarQuality = down ? 0 : 97;
        // “待确认”是感知健康态，不再写入风险等级（F-01 语义拆分）。
        pair.healthCode = down ? SensorHealth.UNCERTAIN : SensorHealth.NORMAL;
        if (!down) {
            pair.riskCode = riskCodeOf(pair.distance, thresholds);
        }
        if (down) {
            step(pair, "detect", "failed", "雷达数据中断，无法确认安全距离");
            pair.plcStatus = "保守限制运行";
        }
    }

    private void resetPair(PairState pair) {
        pair.distance = INIT_DISTANCE;
        pair.relSpeed = 1.2;
        pair.radarQuality = 97;
        pair.radarDown = false;
        pair.deviceStopped = false;
        pair.controlFailure = false;
        pair.approachIndex = 0;
        pair.plcStatus = "待命";
        pair.riskCode = CollisionRiskLevels.SAFE;
        pair.healthCode = SensorHealth.NORMAL;
        pair.steps = pair.initialSteps();
        pair.trend = initialTrend(INIT_DISTANCE);
        pair.activeAlertId = null;
        pair.lateralOffset = null;
        pair.verticalClearance = null;
        pair.hookHeight = null;
        pair.vehicleHeight = null;
        pair.collinear = null;
        pair.ttcSeconds = null;
        pair.mitigationCode = null;
        pair.mitigationLabel = null;
        pair.updatedAt = OffsetDateTime.now(clock);
    }

    // ---------- 外部设备状态接入（网关 / 边缘节点经 X-API-Key 上报） ----------

    private static final double MAX_SPEED_KMH = 60.0;
    private static final int MAX_TEXT_LEN = 48;

    /** 单台设备的上报状态；字段均可选，未提供的保持原值。 */
    public record ExternalDeviceState(String code, String status, Double speed, String direction,
                                      String controlStatus, String communication, String radarStatus,
                                      Double x, Double y) {}

    public record ExternalRadarReading(String pairDevice, Double distance, Double relSpeed,
                                       Double radarQuality, String health,
                                       Double lateralOffset, Double heightClearance, Double hookHeight,
                                       Double vehicleHeight, Boolean collinear) {
        public ExternalRadarReading(String pairDevice, Double distance, Double relSpeed,
                                    Double radarQuality, String health) {
            this(pairDevice, distance, relSpeed, radarQuality, health, null, null, null, null, null);
        }
    }

    /** @param applied 成功应用的设备数；@param ignored 未知或空编码，原样回传便于网关排查 */
    public record IngestResult(int applied, List<String> ignored) {}

    /**
     * 应用外部上报的设备运行状态。
     *
     * <p>与 {@link #simulate} 的区别：本方法只反映设备自身的运行状态（来自设备协议采集），
     * <b>不推进碰撞距离、不建告警</b>；碰撞风险仍由配对距离决定。未知设备编码一律忽略，
     * 不新建设备、不写入任意字段，避免上报方成为第二条设备主数据来源。</p>
     */
    @Transactional
    public synchronized IngestResult applyExternalState(List<ExternalDeviceState> states) {
        if (states == null || states.isEmpty()) {
            return new IngestResult(0, List.of());
        }
        List<String> ignored = new ArrayList<>();
        List<String> reportedDevices = new ArrayList<>();
        int[] applied = {0};
        boolean[] runningChanged = {false};
        gate.buffer(() -> {
            for (ExternalDeviceState s : states) {
                if (s == null || s.code() == null || s.code().isBlank()) {
                    ignored.add("<empty>");
                    continue;
                }
                String code = s.code().trim();
                var existing = repository.findById(code);
                if (existing.isEmpty()) {
                    ignored.add(code);
                    continue;
                }
                DemoCollisionDevice d = existing.get();
                boolean wasRunning = com.bproject.safety.module.fence.service.EquipmentZoneStatusService.isRunning(d);
                String override = manualStatusOverrides.get(d.id);
                boolean realActiveTelemetry = (hasText(s.status())
                        && !com.bproject.safety.module.fence.service.EquipmentZoneStatusService.isIdleStatus(s.status().trim()))
                        || (s.speed() != null && Double.isFinite(s.speed()) && s.speed() > 0.0);
                if (override != null && realActiveTelemetry) {
                    manualStatusOverrides.remove(d.id);
                    override = null;
                }
                if (override != null) {
                    d.status = override;
                } else if (hasText(s.status())) {
                    d.status = clip(s.status());
                }
                if (s.speed() != null) d.speed = clampSpeed(s.speed());
                if (override != null && com.bproject.safety.module.fence.service.EquipmentZoneStatusService.isIdleStatus(override)) {
                    d.speed = 0;
                }
                if (hasText(s.direction())) d.direction = clip(s.direction());
                if (hasText(s.controlStatus())) d.controlStatus = clip(s.controlStatus());
                if (hasText(s.communication())) d.communication = clip(s.communication());
                if (s.x() != null && Double.isFinite(s.x())) d.x = Math.max(0, Math.min(100, s.x()));
                if (s.y() != null && Double.isFinite(s.y())) d.y = Math.max(0, Math.min(100, s.y()));
                applyHealth(d, s.radarStatus());
                if (isBodyStopStatus(d.status)) {
                    PairState pair = pairOfDevice(d.id);
                    if (pair != null) {
                        pair.deviceStopped = true;
                        pair.controlFailure = false;
                        pair.plcStatus = "设备上报已停机";
                        step(pair, "stop", "success", "已接收本体安全停机状态回执（" + d.status + "）");
                        step(pair, "plc", "success", "设备侧上报停机状态：" + d.status);
                    }
                }
                d.lastUpdated = OffsetDateTime.now(clock).toString();
                repository.save(d);
                if (wasRunning != com.bproject.safety.module.fence.service.EquipmentZoneStatusService.isRunning(d)) {
                    runningChanged[0] = true;
                }
                reportedDevices.add(d.id);
                applied[0]++;
            }
            if (runningChanged[0]) {
                reEvaluateOnlinePersonnelInCurrentScope();
                Map<String, Object> fenceData = new LinkedHashMap<>();
                fenceData.put("source", "device-status");
                fenceData.put("deviceIds", reportedDevices);
                publisher.publish(LiveEventTypes.FENCE_CHANGED, fenceData);
            }
            if (applied[0] > 0) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("source", "device-ingest");
                data.put("deviceIds", reportedDevices);
                data.put("applied", applied[0]);
                publisher.publish("collision.changed", data);
            }
        });
        return new IngestResult(applied[0], List.copyOf(ignored));
    }

    private void reEvaluateOnlinePersonnelInCurrentScope() {
        if (personnelPositions == null) {
            return;
        }
        var scope = ScsCentralScope.currentSingleScopeOrNull();
        if (scope != null) {
            ScsCentralScope.callInBackgroundScope(scope, () -> {
                personnelPositions.ifAvailable(
                        com.bproject.safety.module.personnel.service.PersonnelPositionService::reEvaluateAllOnline);
                return null;
            });
        } else {
            personnelPositions.ifAvailable(
                    com.bproject.safety.module.personnel.service.PersonnelPositionService::reEvaluateAllOnline);
        }
    }

    private static final Set<String> ALLOWED_MANUAL_STATUSES =
            Set.of("作业中", "运行中", "待机", "停机", "检修", "已停止");

    /** 切换设备运行状态（供演示/人工确认联动「设备区域」动态禁区；传 auto 清除人工覆盖）。 */
    @Transactional
    public synchronized DemoCollisionDevice setDeviceStatus(String id, String status) {
        DemoCollisionDevice d = requireDevice(id);
        String normalized = status == null ? "" : status.trim();
        boolean clearOverride = normalized.isEmpty() || "auto".equalsIgnoreCase(normalized);
        if (!clearOverride && !ALLOWED_MANUAL_STATUSES.contains(normalized)) {
            throw ApiException.unprocessable("不支持的设备状态: " + normalized);
        }
        Runnable work = () -> {
            if (clearOverride) {
                manualStatusOverrides.remove(d.id);
            } else {
                manualStatusOverrides.put(d.id, normalized);
                d.status = normalized;
                if (com.bproject.safety.module.fence.service.EquipmentZoneStatusService.isIdleStatus(normalized)) {
                    d.speed = 0;
                }
                d.lastUpdated = OffsetDateTime.now(clock).toString();
                repository.save(d);
            }
            reEvaluateOnlinePersonnelInCurrentScope();
            Map<String, Object> collisionData = new LinkedHashMap<>();
            collisionData.put("source", "manual-status");
            collisionData.put("deviceId", d.id);
            collisionData.put("status", d.status);
            publisher.publish("collision.changed", collisionData);
            Map<String, Object> fenceData = new LinkedHashMap<>();
            fenceData.put("source", "device-status");
            fenceData.put("deviceIds", List.of(d.id));
            publisher.publish(LiveEventTypes.FENCE_CHANGED, fenceData);
        };
        if (gate != null) {
            gate.buffer(work);
        } else {
            work.run();
        }
        return decorate(requireDevice(d.id));
    }

    /** Retains the deployed machine-ingest contract; unknown pairs are not created. */
    @Transactional
    public IngestResult applyExternalRadar(List<ExternalRadarReading> readings) {
        if (readings == null || readings.isEmpty()) {
            return new IngestResult(0, List.of());
        }
        // 在 synchronized 监视器外一次性读取当前阈值快照，杜绝 1~5Hz 雷达热路径持锁等待 SYS
        ThresholdSnapshot thresholds = snapshotThresholds();
        synchronized (this) {
            List<String> ignored = new ArrayList<>();
            java.util.Set<String> reportedDevices = new java.util.LinkedHashSet<>();
            int[] applied = {0};
            gate.buffer(() -> {
                for (ExternalRadarReading reading : readings) {
                    if (reading == null || !hasText(reading.pairDevice())) {
                        ignored.add("<empty>");
                        continue;
                    }
                    String code = reading.pairDevice().trim();
                    PairState pair = pairs.get(code);
                    if (pair == null || reading.distance() == null) {
                        ignored.add(code);
                        continue;
                    }
                    if(com.bproject.safety.config.ScsCentralScope.legacyMachineIngress()
                        &&(repository.findById(pair.currentId).isEmpty()||repository.findById(pair.relatedId).isEmpty())){
                        ignored.add(code);continue;
                    }
                    double rawDistance = reading.distance();
                    if (!Double.isFinite(rawDistance) || rawDistance < 0.0 || rawDistance > 500.0) {
                        pair.radarDown = false;
                        pair.healthCode = SensorHealth.UNCERTAIN;
                        pair.updatedAt = OffsetDateTime.now(clock);
                        step(pair, "detect", "failed", "雷达测距读数异常（非有限值或超出 0~500m 量程），转入待确认态");
                        ignored.add(code);
                        broadcastPair(pair, LiveEventTypes.COLLISION_RISK_CHANGED);
                        continue;
                    }
                    double distance = rawDistance;
                    double speed = sanitizeRelSpeed(reading.relSpeed(), pair.relSpeed);
                    String direction = speed > 0.05 ? "接近" : speed < -0.05 ? "远离" : "保持";
                    var machine = ScsMachineRegistry.current();
                    if (machine != null) {
                        // 雷达来源只登记了 COLLISION 对象；按阈值派生新建/升级的 ALERT 走窄授权，
                        // 归属仍校验当前配对设备，且只允许 ALERT 根。
                        ScsCentralScope.bindDerivedMachineAuth(
                                ScsCentralScope.Root.COLLISION, pair.currentId, ScsCentralScope.Root.ALERT);
                    }
                    try {
                        applyDistance(pair, distance, speed, direction, reading, thresholds);
                        applyRadarHealth(pair, reading.health());
                        if (reading.radarQuality() != null && Double.isFinite(reading.radarQuality())) {
                            pair.radarQuality = (int) Math.round(Math.max(0, Math.min(100, reading.radarQuality())));
                        }
                        pair.updatedAt = OffsetDateTime.now(clock);
                        reportedDevices.add(pair.currentId);reportedDevices.add(pair.relatedId);
                        applied[0]++;
                    } finally {
                        if (machine != null) ScsCentralScope.clearDerivedMachineAuth();
                    }
                }
                if (applied[0] > 0) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("source", "radar-ingest");
                    data.put("deviceIds", reportedDevices);
                    data.put("applied", applied[0]);
                    publisher.publish("collision.changed", data);
                }
            });
            return new IngestResult(applied[0], List.copyOf(ignored));
        }
    }

    private void applyRadarHealth(PairState pair, String health) {
        String value = health == null ? "" : health.trim().toUpperCase(java.util.Locale.ROOT);
        switch (value) {
            case "DOWN", "RADAR_DOWN" -> {
                pair.radarDown = true;
                pair.healthCode = SensorHealth.RADAR_DOWN;
            }
            case "DEGRADED", "UNCERTAIN" -> {
                pair.radarDown = false;
                pair.healthCode = SensorHealth.UNCERTAIN;
            }
            default -> {
                pair.radarDown = false;
                pair.healthCode = SensorHealth.NORMAL;
            }
        }
    }

    /** 外部健康状态同步到配对运行态：中断→断数，异常→待确认，其余→正常。 */
    private void applyHealth(DemoCollisionDevice device, String radarStatus) {
        if (!hasText(radarStatus)) {
            return;
        }
        String text = radarStatus.trim();
        device.radarStatus = clip(text);
        PairState pair = pairOfDevice(device.id);
        if (pair == null) {
            return;
        }
        if (text.contains("中断")) {
            pair.healthCode = SensorHealth.RADAR_DOWN;
            pair.radarDown = true;
        } else if (text.contains("异常")) {
            pair.healthCode = SensorHealth.UNCERTAIN;
            pair.radarDown = false;
        } else {
            pair.healthCode = SensorHealth.NORMAL;
            pair.radarDown = false;
        }
    }

    private static boolean isBodyStopStatus(String status) {
        if (status == null) return false;
        String st = status.trim();
        return st.contains("停机") || st.contains("已停止") || st.equalsIgnoreCase("STOPPED") || st.equalsIgnoreCase("E_STOP");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String clip(String value) {
        String t = value.trim();
        return t.length() <= MAX_TEXT_LEN ? t : t.substring(0, MAX_TEXT_LEN);
    }

    private static final double MAX_REL_SPEED_MPS = 30.0;

    private static double clampSpeed(double value) {
        if (!Double.isFinite(value) || value < 0) {
            return 0;
        }
        return Math.min(value, MAX_SPEED_KMH);
    }

    private static double sanitizeRelSpeed(Double raw, double fallback) {
        if (raw == null) {
            return Double.isFinite(fallback) ? fallback : 0.0;
        }
        if (!Double.isFinite(raw)) {
            return 0.0;
        }
        return Math.max(-MAX_REL_SPEED_MPS, Math.min(MAX_REL_SPEED_MPS, raw));
    }

    private static Double sanitizeBounded(Double raw, double min, double max) {
        if (raw == null || !Double.isFinite(raw) || raw < min || raw > max) {
            return null;
        }
        return raw;
    }

    // ---------- 联动 ----------

    @Transactional
    public synchronized List<CollisionStep> linkage(String deviceId, String mode) {
        PairState pair = resolvePair(deviceId);
        if (pair.pairId != null) {
            if (pair.activeAlertId == null) throw ApiException.conflict("当前防撞对没有关联告警");
            alertService.linkage(pair.activeAlertId, new LinkageRequest(mode), null);
            broadcastPair(pair, LiveEventTypes.COLLISION_LINKAGE_CHANGED);
            return receiptSteps(pair);
        }
        if (!scriptedLinkage()) {
            throw ApiException.unprocessable("该设备对未接入声光设备，无法发起联动，请通知现场人员处置");
        }
        boolean fail = "fail".equalsIgnoreCase(mode);
        // ★1.3.1 边界：SCS 属业务管控层，只向设备控制层推送防护通知/作业条件建议，不直接下发停机指令。
        // 本体是否停机完全由本地 PLC 状态回执（device-state 上报）或人工现场确认（takeover）决定。
        gate.buffer(() -> {
            step(pair, "detect", "success", "识别设备持续接近风险");
            step(pair, "alarm", "success", "现场声光提醒已触发");
            step(pair, "driver", "success", "司机终端安全提醒已推送");
            step(pair, "slow", "success", fail ? "减速与避让建议已推送设备控制层" : "减速与避让建议已推送设备控制层");
            if (fail) {
                linkageFail(pair);
            } else {
                step(pair, "stop", pair.deviceStopped ? "success" : "running",
                        pair.deviceStopped ? "已接收本体安全停机状态回执" : "防护告警已推送设备控制层，本体保护由本地 PLC 独立执行");
                step(pair, "plc", pair.deviceStopped ? "success" : "running",
                        pair.deviceStopped ? "设备侧 PLC 停机状态回执已确认" : "等待设备侧 PLC 本体安全状态回执（平台不下发停机指令）");
                pair.plcStatus = pair.deviceStopped ? "设备上报已停机" : "已推送防护通知，等待本体回执";
            }
            broadcastPair(pair, LiveEventTypes.COLLISION_LINKAGE_CHANGED);
        });
        return pair.steps;
    }

    private void linkageFail(PairState pair) {
        if (pair.pairId != null) throw ApiException.unprocessable("声光示警状态由设备回读确认");
        pair.distance = 2.8;
        pair.riskCode = CollisionRiskLevels.URGENT;
        ensureCollisionAlert(pair, CollisionRiskLevels.SEVERE);
        if (pair.activeAlertId != null) {
            DemoAlert a = alertService.findOpenByDedupKey(dedupKey(pair));
            if (a != null && !RiskLevels.URGENT.equals(a.riskCode)) {
                DemoAlert up = alertService.upgradeRisk(a.id, RiskLevels.URGENT, "联动失败前距离持续下降");
                pair.activeAlertId = up.id;
            }
        }
        for (String id : List.of("detect", "alarm", "driver", "slow")) {
            step(pair, id, "success", id.equals("slow") ? "减速与避让建议已推送设备控制层" : "现场提醒与告警通知已触发");
        }
        step(pair, "stop", "running", "本体安全保护由本地 PLC 执行，平台持续监视");
        step(pair, "plc", "failed", "本体 PLC 安全停机回执超时，需现场确认");
        pair.controlFailure = true;
        pair.plcStatus = "PLC 回执超时";
        if (pair.activeAlertId != null) {
            alertService.linkage(pair.activeAlertId, new LinkageRequest("fail"), null);
        }
    }

    // ---------- 人工接管 / 解除申请（复用 Alert 主链） ----------

    @Transactional
    public synchronized TakeoverResult takeover(String deviceId, String operator, String note) {
        // 空操作人交给 AlertService 的审计兜底（会话主体），不要在这里写死演示人名
        PairState pair = resolvePair(deviceId);
        if (pair.pairId != null) throw ApiException.unprocessable("请在关联告警中记录人工确认");
        // Phase B：Alert 接管写 + 广播缓冲，save 全部成功后统一发布。
        gate.buffer(() -> {
            if (pair.activeAlertId != null) {
                alertService.takeover(pair.activeAlertId,
                        new TakeoverRequest(operator, "PLC 回执超时，现场人工确认停机", note, "设备已停止"), null);
            }
            pair.controlFailure = false;
            pair.deviceStopped = true;
            pair.plcStatus = "人工确认停机";
            step(pair, "stop", "success", "现场人工已确认本地安全保护到位");
            step(pair, "plc", "success", "现场人工已确认设备安全状态");
            broadcastPair(pair, LiveEventTypes.COLLISION_LINKAGE_CHANGED);
        });
        return new TakeoverResult("人工确认停机", "stopped",
                OffsetDateTime.now(clock).toString(), pair.activeAlertId);
    }

    public ReleaseResult releaseRequest(String deviceId, List<String> checks, String operator) {
        requireDevice(deviceId);
        String requestId = "REL-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        // 申请人：显式指定优先，否则取当前会话主体（真实登录人）
        String applicant = operator != null && !operator.isBlank()
                ? operator
                : com.bproject.safety.config.ScsRequestActor.displayName().orElse("安全员");
        return new ReleaseResult(requestId, "待审批", deviceId,
                applicant, checks == null ? List.of() : checks,
                OffsetDateTime.now(clock).toString());
    }

    // ---------- 内部 ----------

    private void step(PairState pair, String id, String state, String detail) {
        pair.steps = pair.steps.stream().map(s -> s.id().equals(id) ? s.with(state, detail) : s).toList();
        // toList 返回不可变，转回可变以便后续继续改
        pair.steps = new ArrayList<>(pair.steps);
    }

    private record ScopeTuple(String projectId, String regionId) {}

    /** 当前请求/机器来源业务作用域元组（无上下文时返回 null 以使用全局/本地默认）。 */
    private ScopeTuple scopeRef() {
        var ctx = com.bproject.safety.config.ScsCentralScope.current();
        if (ctx == null || ctx.projectId() == null || ctx.regionId() == null) return null;
        return new ScopeTuple(ctx.projectId(), ctx.regionId());
    }

    /** 碰撞距离分级阈值 [warning, severe, urgent]（米）：SYS 动态配置优先，未配置/异常时回退 10/6/3。 */
    private double[] collisionThresholds() {
        if (sysEffectiveConfigClient == null) {
            return new double[]{10.0, 6.0, 3.0};
        }
        var ref = scopeRef();
        return sysEffectiveConfigClient.collisionDistanceThresholds(ref == null ? null : ref.projectId(), ref == null ? null : ref.regionId());
    }

    private double severeAlertThreshold() {
        if (sysEffectiveConfigClient == null) {
            return 5.4;
        }
        var ref = scopeRef();
        return sysEffectiveConfigClient.collisionSevereAlertThresholdM(ref == null ? null : ref.projectId(), ref == null ? null : ref.regionId());
    }

    private record ThresholdSnapshot(double warningM, double severeM, double urgentM, double severeAlertM) {}

    private ThresholdSnapshot snapshotThresholds() {
        double[] d = collisionThresholds();
        double severeAlert = Math.max(d[2], Math.min(d[1], severeAlertThreshold()));
        return new ThresholdSnapshot(d[0], d[1], d[2], severeAlert);
    }

    /** 距离 → 碰撞风险机器 code；雷达断数不产出风险等级（由 healthCode=UNCERTAIN 表达）。阈值从 SYS 动态拉取并缓存。 */
    private String riskCodeOf(double distance) {
        return riskCodeOf(distance, snapshotThresholds());
    }

    private String riskCodeOf(double distance, ThresholdSnapshot t) {
        if (!Double.isFinite(distance) || distance < 0.0) {
            return CollisionRiskLevels.URGENT;
        }
        if (distance < t.urgentM()) {
            return CollisionRiskLevels.URGENT;
        }
        if (distance < t.severeM()) {
            return CollisionRiskLevels.SEVERE;
        }
        if (distance < t.warningM()) {
            return CollisionRiskLevels.WARNING;
        }
        return CollisionRiskLevels.SAFE;
    }

    /** 配对对外展示风险：感知不确定时为“待确认”，否则为碰撞风险中文等级。 */
    private static String displayRisk(PairState pair) {
        if (SensorHealth.UNCERTAIN.equals(pair.healthCode)
                || SensorHealth.RADAR_DOWN.equals(pair.healthCode)) {
            return SensorHealth.label(pair.healthCode);
        }
        return CollisionRiskLevels.label(pair.riskCode);
    }

    private static String successDetail(String id) {
        return switch (id) {
            case "detect" -> "识别到设备持续接近";
            case "alarm" -> "现场声光提醒已触发";
            case "driver" -> "司机终端安全提醒已推送";
            case "slow" -> "减速与避让建议已推送设备控制层";
            case "stop" -> "本体安全保护状态已确认";
            case "plc" -> "已接收设备侧 PLC 状态回执";
            default -> "已完成";
        };
    }

    private static String dedupKey(PairState pair) {
        return "COLLISION:" + pair.currentId + ":" + pair.relatedId;
    }

    private static String firstArea(String a, String b) {
        return a != null ? a : b;
    }

    private PairState pairOfDevice(String id) {
        for (PairState p : pairs.values()) {
            if (p.currentId.equals(id) || p.relatedId.equals(id)) {
                if((com.bproject.safety.config.ScsCentralScope.current()!=null||com.bproject.safety.config.ScsCentralScope.legacyMachineIngress())
                    &&(repository.findById(p.currentId).isEmpty()||repository.findById(p.relatedId).isEmpty()))return null;
                return p;
            }
        }
        return null;
    }

    private PairState resolvePair(String id) {
        PairState p = pairOfDevice(id);
        if (p == null) {
            throw ApiException.notFound("设备不存在或无配对关系: " + id);
        }
        return p;
    }

    private DemoCollisionDevice requireDevice(String id) {
        return repository.findById(id).orElseThrow(() -> ApiException.notFound("设备不存在: " + id));
    }

    private void broadcastPair(PairState pair, String type) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deviceId", pair.currentId);
        data.put("relatedDeviceId", pair.relatedId);
        if (pair.pairId != null) data.put("pairId", pair.pairId);
        data.put("distance", pair.distance);
        data.put("risk", displayRisk(pair));
        data.put("riskCode", pair.riskCode);
        data.put("healthCode", pair.healthCode);
        data.put("controlStatus", pair.plcStatus);
        data.put("alertId", pair.activeAlertId);
        publisher.publish(type, data);
    }

    // ---------- DTO ----------

    public record PairView(double distance, double relSpeed, String direction, int radarQuality,
                           String risk, boolean radarDown, String ts, String alertId, String pairId,
                           List<CollisionStep> steps,
                           Double lateralOffset, Double verticalClearance, Double hookHeight,
                           Double vehicleHeight, Boolean collinear, Double ttcSeconds,
                           String mitigationCode, String mitigationLabel) {
        static PairView of(PairState p, String ts, List<CollisionStep> steps) {
            return new PairView(p.distance, p.relSpeed, p.direction, p.radarQuality, displayRisk(p),
                    p.radarDown, ts, p.activeAlertId, p.pairId, steps,
                    p.lateralOffset, p.verticalClearance, p.hookHeight, p.vehicleHeight,
                    p.collinear, p.ttcSeconds, p.mitigationCode, p.mitigationLabel);
        }
    }

    public record SimulateResult(double distance, String risk, boolean radarDown, boolean deviceStopped,
                                 boolean controlFailure, String plcStatus, List<CollisionStep> steps,
                                 DemoCollisionDevice device, DemoCollisionDevice related, String alertId, String pairId) {
        static SimulateResult of(PairState p, DemoCollisionDevice cur, DemoCollisionDevice rel, List<CollisionStep> steps) {
            return new SimulateResult(p.distance, displayRisk(p), p.radarDown, p.deviceStopped, p.controlFailure,
                    p.plcStatus, steps, cur, rel, p.activeAlertId, p.pairId);
        }
    }

    public record TakeoverResult(String plcStatus, String state, String time, String alertId) {
    }

    public record ReleaseResult(String requestId, String status, String deviceId, String operator,
                                List<String> checks, String time) {
    }
}
