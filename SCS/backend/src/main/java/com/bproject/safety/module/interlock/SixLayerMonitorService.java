package com.bproject.safety.module.interlock;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsMachineRegistry;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.ops.model.OpsEventLog;
import com.bproject.safety.module.ops.repository.OpsEventLogRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 六层安全联锁节点在线监视服务（规格书 5.2 / 5.6）。
 *
 * <p>严格边界（★1.3.1 / ★1.3.2）：本服务只做状态归一化、在线监视、异常告警与留痕记录，
 * 不提供任何关闭、旁路、延时屏蔽或复位设备联锁的接口。所有联锁逻辑由本地 PLC / 设备控制层独立执行。</p>
 */
@Service
public class SixLayerMonitorService {

    private static final Logger log = LoggerFactory.getLogger(SixLayerMonitorService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String LIVE_EVENT_TYPE = "interlock.nodes.changed";
    private static final String UNSCOPED_KEY = "UNSCOPED";
    private static final String SCOPE_SEP = "::";
    private static final int MAX_ENTRIES = 2000;

    /** 单节点最新监视快照。 */
    public record NodeView(
            String nodeCode,
            String deviceCode,
            String layerCode,
            int layerNo,
            String layerName,
            String state,
            String stateLabel,
            boolean shielded,
            String detail,
            String source,
            String lastReportAt,
            String offlineSince,
            String alertId,
            String lastChangeAt) {}

    public record LayerSummary(
            String layerCode, int layerNo, String name, String description,
            int total, int normal, int abnormal, int offline, int shielded,
            List<NodeView> nodes) {}

    public record Overview(
            String boundaryNote,
            int totalNodes, int normal, int abnormal, int offline, int shielded,
            int openAlerts,
            List<LayerSummary> layers) {}

    public record NodeReport(
            String nodeCode, String deviceCode, String layer, String state,
            Boolean shielded, String detail, String source, String reportedAt) {}

    public record EventItem(String time, String nodeCode, String layerName, String fromState, String toState,
                            String riskCode, String message, String alertId) {}

    private record Entry(
            String nodeCode, String deviceCode, String layerCode, String reportedState,
            boolean shieldedFlag, String detail, String source, String lastReportAt,
            String lastChangeAt, long lastSeenAtMs, String offlineSince, String alertId) {}

    private record ScopedEvent(String scopeKey, EventItem item) {}

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final List<ScopedEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Clock clock;
    private final AlertService alertService;
    private final OpsEventLogRepository opsLogRepository;
    private final DomainLivePublisher publisher;
    private final CollisionRepository collisionRepository;
    @Autowired(required = false)
    private com.bproject.safety.module.platform.SysTaskEventReporter taskEventReporter;
    private final long nodeTimeoutMillis;
    private final long watchdogScanMillis;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate attributionJdbc;
    private long lastWatchdogScanAt;

    @Autowired
    public SixLayerMonitorService(Clock clock, AlertService alertService,
                                  OpsEventLogRepository opsLogRepository, DomainLivePublisher publisher,
                                  CollisionRepository collisionRepository,
                                  @Value("${app.interlock.monitor.node-timeout-seconds:30}") long nodeTimeoutSeconds) {
        this.clock = clock;
        this.alertService = alertService;
        this.opsLogRepository = opsLogRepository;
        this.publisher = publisher;
        this.collisionRepository = collisionRepository;
        this.nodeTimeoutMillis = Math.max(5L, nodeTimeoutSeconds) * 1000L;
        this.watchdogScanMillis = Math.max(1_000L, Math.min(this.nodeTimeoutMillis / 3, 10_000L));
    }

    /** 当前项目/区域默认节点心跳超时（秒），便于页面提示。 */
    public long nodeTimeoutSeconds() {
        return nodeTimeoutMillis / 1000L;
    }

    /**
     * 应用一批设备控制层 / PLC 网关上报的联锁节点状态。
     * 命名机器来源必须拥有对应 deviceCode 的 COLLISION 对象权限。
     */
    public ApplyResult apply(List<NodeReport> reports, String transportSource) {
        if (reports == null || reports.isEmpty()) return new ApplyResult(0, List.of());
        int applied = 0;
        List<String> ignored = new ArrayList<>();
        var machine = ScsMachineRegistry.current();
        var ctx = ScsCentralScope.current();
        if (machine == null && ctx != null && !ctx.global()) {
            // 校验登录用户写作用域（拒绝只读或多范围非 L1 越权写入）
            ScsCentralScope.writeScope();
        }
        String scopeKey = resolveWriteScopeKey(machine, ctx);
        Map<String, Optional<ScopeTriple>> inferredScopeByDevice = UNSCOPED_KEY.equals(scopeKey)
                ? new java.util.HashMap<>() : Map.of();
        boolean changed = false;
        java.util.Set<String> changedDevices = new java.util.LinkedHashSet<>();

        for (NodeReport r : reports) {
            if (r == null) { ignored.add("<empty>"); continue; }
            String deviceCode = normalizeCode(r.deviceCode() != null && !r.deviceCode().isBlank() ? r.deviceCode() : r.nodeCode());
            String explicitNodeCode = normalizeCode(r.nodeCode());
            var layer = SixLayerInterlock.findLayer(r.layer());
            String rawState = r.state();
            boolean explicitShielded = Boolean.TRUE.equals(r.shielded());

            if (deviceCode == null || !deviceCode.matches("[A-Za-z0-9_-]{1,64}")) {
                ignored.add(r.nodeCode() == null ? "<empty>" : r.nodeCode());
                continue;
            }
            if (layer == null) {
                ignored.add(deviceCode + ":layer-invalid");
                continue;
            }
            // 显式 shielded=true 或状态字段为 SHIELDED / 联锁被屏蔽 均视为被屏蔽（最高优先异常）
            String state = explicitShielded ? SixLayerInterlock.SHIELDED : SixLayerInterlock.normalizeState(rawState);
            if (state == null && explicitShielded) state = SixLayerInterlock.SHIELDED;
            if (state == null) {
                ignored.add(deviceCode + ":state-invalid");
                continue;
            }

            // 命名来源鉴权：必须拥有该设备 COLLISION 对象权限
            if (machine != null && !machine.owns(ScsCentralScope.Root.COLLISION, deviceCode)) {
                ignored.add(deviceCode);
                continue;
            }
            // 受限租户登录态上报：必须命中当前租户可见设备台账，防止跨租户注入节点状态
            if (machine == null && ctx != null && !ctx.global() && !isDeviceOwnedInCurrentScope(deviceCode)) {
                ignored.add(deviceCode);
                continue;
            }

            String nodeCode = explicitNodeCode != null && explicitNodeCode.matches("[A-Za-z0-9_:.-]{1,128}")
                    ? explicitNodeCode : deviceCode + ":" + shortLayerCode(layer.code());
            String src = r.source() != null && !r.source().isBlank() ? r.source().trim()
                    : (machine != null ? machine.id() : (transportSource != null && !transportSource.isBlank() ? transportSource.trim() : "plc-gateway"));
            ScopeTriple inferredDeviceScope = UNSCOPED_KEY.equals(scopeKey)
                    ? inferredScopeByDevice.computeIfAbsent(deviceCode,
                            code -> Optional.ofNullable(inferDeviceWriteTuple(code, ctx))).orElse(null)
                    : null;
            String effectiveScopeKey = inferredDeviceScope != null ? tupleKey(inferredDeviceScope) : scopeKey;
            String mapKey = scopedEntryKey(effectiveScopeKey, nodeCode);

            synchronized (this) {
                Entry prev = entries.get(mapKey);
                Entry next = buildEntry(prev, nodeCode, deviceCode, layer.code(), state,
                        explicitShielded || SixLayerInterlock.SHIELDED.equals(state),
                        clip(r.detail(), 200), src);
                String effectiveState = effectiveState(next, clock.millis());
                // 先执行告警建单/升级与台账留痕；若告警侧异常（如鉴权或存储失败），绝不提前脏写 entries
                Entry finalized = inferredDeviceScope != null
                        ? ScsCentralScope.callInBackgroundScope(inferredDeviceScope,
                                () -> handleAlertAndLog(effectiveScopeKey, prev, next, effectiveState, false))
                        : handleAlertAndLog(effectiveScopeKey, prev, next, effectiveState, false);
                if (entries.size() < MAX_ENTRIES || entries.containsKey(mapKey)) {
                    entries.put(mapKey, finalized);
                }
                com.bproject.safety.module.alert.model.TaskIdResolver.parse(finalized.detail())
                        .or(() -> com.bproject.safety.module.alert.model.TaskIdResolver.parse(finalized.nodeCode()))
                        .ifPresent(com.bproject.safety.module.ops.service.AuditWriteInterceptor::bindTaskId);
                applied++;
                changed = true;
                changedDevices.add(deviceCode);
            }
        }
        if (changed) broadcastChanged(changedDevices);
        return new ApplyResult(applied, ignored);
    }

    /** 查询当前监视总览（严格纯只读：按 effectiveState 实时呈现超时离线态，绝不在 GET 线程触发写库，按租户作用域过滤）。 */
    public Overview overview(String layerFilter, String stateFilter) {
        var ctx = ScsCentralScope.current();
        Map<String, List<NodeView>> byLayer = new LinkedHashMap<>();
        for (var layer : SixLayerInterlock.LAYERS) {
            byLayer.put(layer.code(), new ArrayList<>());
        }

        // 基础可见设备：严格从租户隔离的 CollisionRepository 读取，绝不向生产/其他租户注入硬编码 Demo 设备
        Map<String, String> deviceMap = visibleDevices(ctx);
        Map<String, Entry> visibleEntries = visibleEntriesMap(ctx);
        long nowMs = clock.millis();

        for (Entry e : visibleEntries.values()) {
            if (!deviceMap.containsKey(e.deviceCode())) {
                var view = viewOf(e, effectiveState(e, nowMs));
                if (matchesFilter(view, layerFilter, stateFilter)) byLayer.get(view.layerCode()).add(view);
            }
        }

        // 当前作用域已知设备的六层节点默认补全（未上报的层显示 OFFLINE，提示未接入而非正常）
        for (var devCode : deviceMap.keySet()) {
            for (var layer : SixLayerInterlock.LAYERS) {
                String nodeCode = devCode + ":" + shortLayerCode(layer.code());
                Entry e = findVisibleEntryByNodeCode(visibleEntries, nodeCode);
                NodeView view = e != null ? viewOf(e, effectiveState(e, nowMs)) : placeholderNode(devCode, layer);
                if (matchesFilter(view, layerFilter, stateFilter)) {
                    byLayer.get(layer.code()).add(view);
                }
            }
        }
        // 已上报的已知设备显式节点补充（非默认 nodeCode 命名的额外子节点）
        for (Entry e : visibleEntries.values()) {
            if (!deviceMap.containsKey(e.deviceCode())) continue;
            boolean already = byLayer.values().stream().flatMap(List::stream).anyMatch(v -> v.nodeCode().equals(e.nodeCode()));
            if (!already) {
                NodeView view = viewOf(e, effectiveState(e, nowMs));
                if (matchesFilter(view, layerFilter, stateFilter)) byLayer.get(view.layerCode()).add(view);
            }
        }

        List<LayerSummary> summaries = new ArrayList<>();
        int total = 0, normal = 0, abnormal = 0, offline = 0, shielded = 0;
        for (var layer : SixLayerInterlock.LAYERS) {
            List<NodeView> nodes = byLayer.get(layer.code()).stream()
                    .sorted(Comparator.comparing(NodeView::deviceCode).thenComparing(NodeView::nodeCode)).toList();
            int nNormal = (int) nodes.stream().filter(n -> SixLayerInterlock.ACTIVE.equals(n.state()) || SixLayerInterlock.TRIPPED.equals(n.state())).count();
            int nOffline = (int) nodes.stream().filter(n -> SixLayerInterlock.OFFLINE.equals(n.state())).count();
            int nShielded = (int) nodes.stream().filter(NodeView::shielded).count();
            int nAbnormal = (int) nodes.stream().filter(n -> SixLayerInterlock.FAULT.equals(n.state()) || n.shielded()).count();
            total += nodes.size(); normal += nNormal; offline += nOffline; shielded += nShielded; abnormal += nAbnormal;
            summaries.add(new LayerSummary(layer.code(), layer.layerNo(), layer.name(), layer.description(),
                    nodes.size(), nNormal, nAbnormal, nOffline, nShielded, nodes));
        }
        int openAlerts = countOpenInterlockAlerts(visibleEntries);
        return new Overview(
                "只读监视：六层联锁由设备本地 PLC 独立执行，本平台仅做状态归一化、告警与记录，不关闭、不旁路任何联锁",
                total, normal, abnormal, offline, shielded, openAlerts, summaries);
    }

    public List<NodeView> list(String layerFilter, String stateFilter, String deviceCode) {
        Overview ov = overview(layerFilter, stateFilter);
        return ov.layers().stream().flatMap(l -> l.nodes().stream())
                .filter(n -> deviceCode == null || deviceCode.isBlank() || n.deviceCode().equalsIgnoreCase(deviceCode.trim()))
                .toList();
    }

    public List<EventItem> recentEvents(Integer limit) {
        var ctx = ScsCentralScope.current();
        int max = limit == null || limit <= 0 ? 50 : Math.min(limit, 200);
        return events.stream()
                .filter(ev -> isScopeVisible(ev.scopeKey(), ctx))
                .map(ScopedEvent::item)
                .limit(max)
                .toList();
    }

    /** 后台定期心跳离线扫描（按条目归属元组逐条隔离建单、留痕并按租户分组广播，绝不跨租户串戳或写全 NULL 归属列）。 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${app.interlock.monitor.watchdog-ms:5000}")
    public void scheduledWatchdog() {
        runWatchdogIfDue();
    }

    private void runWatchdogIfDue() {
        long now = clock.millis();
        Map<String, java.util.Set<String>> changedDevicesByScope = new LinkedHashMap<>();
        synchronized (this) {
            if (now - lastWatchdogScanAt < watchdogScanMillis) return;
            lastWatchdogScanAt = now;
            for (Map.Entry<String, Entry> entrySet : entries.entrySet()) {
                String mapKey = entrySet.getKey();
                Entry e = entrySet.getValue();
                if (!SixLayerInterlock.OFFLINE.equals(e.reportedState()) && (now - e.lastSeenAtMs()) >= nodeTimeoutMillis) {
                    String nowIso = nowIso();
                    String entryScopeKey = scopeKeyOf(mapKey);
                    ScopeTriple entryScope = parseScopeKey(entryScopeKey);
                    Entry off = new Entry(e.nodeCode(), e.deviceCode(), e.layerCode(), SixLayerInterlock.OFFLINE,
                            e.shieldedFlag(), "超过 " + (nodeTimeoutMillis / 1000L) + "s 未收到节点心跳，判定离线", e.source(),
                            e.lastReportAt(), nowIso, e.lastSeenAtMs(), nowIso, e.alertId());
                    try {
                        Entry finalized = ScsCentralScope.callInBackgroundScope(entryScope,
                                () -> handleAlertAndLog(entryScopeKey, e, off, SixLayerInterlock.OFFLINE, true));
                        entries.put(mapKey, finalized);
                        changedDevicesByScope.computeIfAbsent(entryScopeKey, k -> new java.util.LinkedHashSet<>())
                                .add(e.deviceCode());
                    } catch (RuntimeException ex) {
                        log.warn("联锁节点超时告警处理失败 node={} scope={}: {}", e.nodeCode(), entryScopeKey, ex.getMessage());
                    }
                } else if (SixLayerInterlock.OFFLINE.equals(e.reportedState()) && e.offlineSince() == null) {
                    // 上报明确离线但尚未记 offlineSince 的补齐
                    Entry updated = new Entry(e.nodeCode(), e.deviceCode(), e.layerCode(), e.reportedState(),
                            e.shieldedFlag(), e.detail(), e.source(), e.lastReportAt(), e.lastChangeAt(), e.lastSeenAtMs(),
                            nowIso(), e.alertId());
                    entries.put(mapKey, updated);
                }
            }
        }
        // 按租户作用域分别广播，绝不将跨租户设备混入同一次 WS 推送导致单租户会话丢弃
        for (var scopedChange : changedDevicesByScope.entrySet()) {
            broadcastChanged(scopedChange.getValue());
        }
    }

    private Entry buildEntry(Entry prev, String nodeCode, String deviceCode, String layerCode, String state,
                             boolean shieldedFlag, String detail, String source) {
        long now = clock.millis();
        String nowIso = nowIso();
        String lastChange = prev == null || !prev.reportedState().equals(state) ? nowIso : prev.lastChangeAt();
        String offlineSince = SixLayerInterlock.OFFLINE.equals(state)
                ? (prev != null && prev.offlineSince() != null ? prev.offlineSince() : nowIso) : null;
        return new Entry(nodeCode, deviceCode, layerCode, state, shieldedFlag, detail, source,
                nowIso, lastChange, now, offlineSince, prev == null ? null : prev.alertId());
    }

    private String effectiveState(Entry e, long nowMs) {
        if (e.shieldedFlag() || SixLayerInterlock.SHIELDED.equals(e.reportedState())) return SixLayerInterlock.SHIELDED;
        if (SixLayerInterlock.OFFLINE.equals(e.reportedState()) || nowMs - e.lastSeenAtMs() >= nodeTimeoutMillis) return SixLayerInterlock.OFFLINE;
        if (SixLayerInterlock.FAULT.equals(e.reportedState())) return SixLayerInterlock.FAULT;
        if (SixLayerInterlock.TRIPPED.equals(e.reportedState())) return SixLayerInterlock.TRIPPED;
        return SixLayerInterlock.ACTIVE;
    }

    private NodeView viewOf(Entry e, String effectiveState) {
        var layer = SixLayerInterlock.findLayer(e.layerCode());
        return new NodeView(e.nodeCode(), e.deviceCode(), e.layerCode(), layer.layerNo(), layer.name(),
                effectiveState, SixLayerInterlock.label(effectiveState),
                SixLayerInterlock.SHIELDED.equals(effectiveState) || e.shieldedFlag(),
                e.detail(), e.source(), e.lastReportAt(), e.offlineSince(), e.alertId(), e.lastChangeAt());
    }

    private NodeView placeholderNode(String deviceCode, SixLayerInterlock.LayerDef layer) {
        String nodeCode = deviceCode + ":" + shortLayerCode(layer.code());
        return new NodeView(nodeCode, deviceCode, layer.code(), layer.layerNo(), layer.name(),
                SixLayerInterlock.OFFLINE, "未接入/离线", false, "尚未收到该联锁层节点上报", "none",
                null, null, null, null);
    }

    private static boolean matchesFilter(NodeView n, String layerFilter, String stateFilter) {
        if (layerFilter != null && !layerFilter.isBlank()) {
            var lf = SixLayerInterlock.findLayer(layerFilter);
            if (lf == null || !lf.code().equals(n.layerCode())) return false;
        }
        if (stateFilter != null && !stateFilter.isBlank()) {
            String sf = stateFilter.trim().toUpperCase(java.util.Locale.ROOT);
            if ("ABNORMAL".equals(sf)) {
                if (SixLayerInterlock.ACTIVE.equals(n.state()) || SixLayerInterlock.TRIPPED.equals(n.state())) return false;
            } else if ("OFFLINE".equals(sf)) {
                if (!SixLayerInterlock.OFFLINE.equals(n.state())) return false;
            } else if ("SHIELDED".equals(sf)) {
                if (!n.shielded()) return false;
            } else {
                String norm = SixLayerInterlock.normalizeState(stateFilter);
                if (norm != null) {
                    if (!norm.equals(n.state())) return false;
                } else return false;
            }
        }
        return true;
    }

    /** 告警与留痕：异常或恢复均记录台账；异常复用未关闭 dedup 告警，恢复不自动关单（人工复核闭环）。 */
    private Entry handleAlertAndLog(String scopeKey, Entry prev, Entry current, String effectiveState, boolean timeoutTriggered) {
        String prevEffective = prev == null
                ? SixLayerInterlock.OFFLINE
                : (timeoutTriggered
                        ? (prev.shieldedFlag() ? SixLayerInterlock.SHIELDED : prev.reportedState())
                        : effectiveState(prev, clock.millis()));
        boolean stateTransition = !prevEffective.equals(effectiveState);
        boolean seriousNow = isAbnormal(effectiveState);
        String alertId = current.alertId();
        Entry finalized = current;

        if (seriousNow) {
            String riskCode = riskFor(effectiveState);
            String layerName = SixLayerInterlock.findLayer(current.layerCode()).name();
            String reason = current.detail() != null && !current.detail().isBlank()
                    ? current.detail() : "节点状态为 " + SixLayerInterlock.label(effectiveState);
            String dedup = "COLLISION:" + current.deviceCode() + ":INTERLOCK:" + current.layerCode();
            var machine = ScsMachineRegistry.current();
            if (machine != null) {
                // 命名机器来源只登记了 COLLISION 对象；联锁节点异常派生的 ALERT 走窄授权，仅限当前设备
                ScsCentralScope.bindDerivedMachineAuth(
                        ScsCentralScope.Root.COLLISION, current.deviceCode(), ScsCentralScope.Root.ALERT);
            }
            try {
                // 去重：先查当前开放告警；存在且状态属于同一异常或升级为更高风险时复用/升级
                var existing = machine != null
                        ? alertService.findOpenByDedupKeyForMachine(dedup, machine.scope())
                        : alertService.findOpenByDedupKey(dedup);
                if (existing != null) {
                    alertId = existing.id;
                    String oldRisk = existing.riskCode;
                    if (RiskLevels.isHigh(riskCode) && (!RiskLevels.isHigh(oldRisk) || riskRank(riskCode) > riskRank(oldRisk))) {
                        var upgraded = alertService.upgradeRisk(existing.id, riskCode, reason);
                        alertId = upgraded.id;
                    }
                } else {
                    AlertService.NewRiskAlert draft = new AlertService.NewRiskAlert(
                            "联锁监视", dedup,
                            current.deviceCode() + layerName + SixLayerInterlock.label(effectiveState),
                            "六层联锁节点异常", riskCode, null, current.deviceCode() + "（" + layerName + "）",
                            null, null, DecisionSources.FENCE, null, "5.6",
                            0,
                            AlertEvidence.MetricEvidence.device(List.of(
                                    new AlertEvidence.MetricItem("联锁层级", current.layerCode(), "ok"),
                                    new AlertEvidence.MetricItem("节点状态", SixLayerInterlock.label(effectiveState),
                                            SixLayerInterlock.SHIELDED.equals(effectiveState) || SixLayerInterlock.FAULT.equals(effectiveState) ? "danger" : "warn"),
                                    new AlertEvidence.MetricItem("节点编号", current.nodeCode(), "ok"),
                                    new AlertEvidence.MetricItem("最近上报", current.lastReportAt() == null ? "无" : current.lastReportAt(), "ok")
                            ), reason),
                            "联锁节点 " + current.nodeCode() + " 状态异常：" + SixLayerInterlock.label(effectiveState),
                            reason + "（仅记录与告警，不下发停机或复位指令）");
                    ScopeTriple entryScope = timeoutTriggered ? parseScopeKey(scopeKey) : null;
                    var created = entryScope != null
                            ? alertService.createRiskAlert(draft, entryScope)
                            : alertService.createRiskAlert(draft);
                    alertId = created.id;
                }
            } finally {
                if (machine != null) {
                    ScsCentralScope.clearDerivedMachineAuth();
                }
            }
            if (!SixLayerInterlock.OFFLINE.equals(effectiveState) || prevEffective == null
                    || !SixLayerInterlock.OFFLINE.equals(prevEffective) || timeoutTriggered || stateTransition) {
                appendEvent(scopeKey, current, prevEffective, effectiveState, riskCode, reason, alertId);
                reportInterlockTaskEvent(scopeKey, current, prevEffective, effectiveState,
                        com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_EXCEPTION,
                        "INTERLOCK_ABNORMAL_TRIGGERED", riskCode, reason, alertId, timeoutTriggered);
            }
            finalized = withAlertId(current, alertId);
        } else {
            // 恢复正常：不自动关闭未闭环告警，只记录状态恢复台账并清理关联 openAlertId 的归属标记（保留历史 alertId 展示）
            if (stateTransition || SixLayerInterlock.ACTIVE.equals(effectiveState)) {
                appendEvent(scopeKey, current, prevEffective, effectiveState, RiskLevels.NORMAL,
                        current.detail() != null && !current.detail().isBlank() ? current.detail() : "联锁节点恢复正常状态（待人工确认处置闭环）", alertId);
            }
            if (stateTransition) {
                reportInterlockTaskEvent(scopeKey, current, prevEffective, effectiveState,
                        com.bproject.safety.module.platform.SysTaskEventReporter.ACTION_TYPE_BIZ_STEP,
                        "INTERLOCK_NODE_RECOVERED", RiskLevels.NORMAL,
                        current.detail() != null && !current.detail().isBlank() ? current.detail() : "联锁节点恢复正常状态（待人工复核闭环）",
                        alertId, false);
            }
        }

        if (stateTransition) {
            try {
                OpsEventLog opsLog = new OpsEventLog();
                opsLog.ts = OffsetDateTime.now(clock.withZone(ZONE));
                opsLog.nodeId = current.deviceCode();
                opsLog.level = isAbnormal(effectiveState) ? (SixLayerInterlock.SHIELDED.equals(effectiveState) ? "error" : "warning") : "info";
                opsLog.type = isAbnormal(effectiveState) ? "INTERLOCK_NODE_ABNORMAL" : "INTERLOCK_NODE_RECOVER";
                opsLog.text = "[" + current.layerCode() + "] 节点 " + current.nodeCode() + " 状态由 "
                        + SixLayerInterlock.label(prevEffective) + " 变为 " + SixLayerInterlock.label(effectiveState)
                        + "（" + (current.detail() == null ? "" : current.detail()) + "）";
                opsLogRepository.append(opsLog);
            } catch (RuntimeException ex) {
                log.warn("联锁节点运维日志写入失败 node={}: {}", current.nodeCode(), ex.getMessage());
            }
        }
        return finalized;
    }

    private void appendEvent(String scopeKey, Entry e, String fromState, String toState, String riskCode, String message, String alertId) {
        var layer = SixLayerInterlock.findLayer(e.layerCode());
        events.add(0, new ScopedEvent(scopeKey,
                new EventItem(nowIso(), e.nodeCode(), layer.name(), fromState, toState, riskCode, message, alertId)));
        while (events.size() > 200) {
            events.remove(events.size() - 1);
        }
    }

    private Entry withAlertId(Entry e, String alertId) {
        return new Entry(e.nodeCode(), e.deviceCode(), e.layerCode(), e.reportedState(), e.shieldedFlag(),
                e.detail(), e.source(), e.lastReportAt(), e.lastChangeAt(), e.lastSeenAtMs(), e.offlineSince(), alertId);
    }

    private int countOpenInterlockAlerts(Map<String, Entry> visibleEntries) {
        if (visibleEntries == null || visibleEntries.isEmpty()) {
            return 0;
        }
        java.util.Set<String> dedupKeys = new java.util.LinkedHashSet<>(visibleEntries.size());
        for (Entry e : visibleEntries.values()) {
            dedupKeys.add("COLLISION:" + e.deviceCode() + ":INTERLOCK:" + e.layerCode());
        }
        try {
            return alertService.countOpenByDedupKeys(dedupKeys);
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    private Map<String, String> visibleDevices(UserContext ctx) {
        Map<String, String> map = new LinkedHashMap<>();
        if (collisionRepository == null) return map;
        if (ctx != null && ctx.scopeMode() == ScopeSql.Mode.DENY) return map;
        // 内存仓储无数据库租户列：仅在无作用域（本地 dev/test）或全局管理员下返回；受限租户绝不混入无归属演示设备
        if (collisionRepository instanceof InMemoryCollisionRepository && ctx != null && !ctx.global()) {
            return map;
        }
        for (DemoCollisionDevice d : collisionRepository.findAll()) {
            if (d != null && d.id != null && !d.id.isBlank() && !d.id.startsWith("SIM-")) {
                map.put(d.id, d.name != null ? d.name : d.id);
            }
        }
        return map;
    }

    private boolean isDeviceOwnedInCurrentScope(String deviceCode) {
        if (collisionRepository == null || deviceCode == null || deviceCode.isBlank()) return false;
        if (collisionRepository instanceof InMemoryCollisionRepository) {
            return false;
        }
        return collisionRepository.findById(deviceCode).isPresent();
    }

    private Map<String, Entry> visibleEntriesMap(UserContext ctx) {
        Map<String, Entry> out = new LinkedHashMap<>();
        for (var entry : entries.entrySet()) {
            if (isScopeVisible(scopeKeyOf(entry.getKey()), ctx)) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        return out;
    }

    private static Entry findVisibleEntryByNodeCode(Map<String, Entry> visibleEntries, String nodeCode) {
        for (Entry e : visibleEntries.values()) {
            if (nodeCode.equals(e.nodeCode())) return e;
        }
        return null;
    }

    private static String resolveWriteScopeKey(ScsMachineRegistry.Binding machine, UserContext ctx) {
        if (machine != null && machine.scope() != null) {
            return tupleKey(machine.scope());
        }
        if (ctx != null && ctx.activeScope() != null && ctx.activeScope().size() == 1) {
            return tupleKey(ctx.activeScope().get(0));
        }
        return UNSCOPED_KEY;
    }

    /**
     * P2-01：当遗留 X-API-Key 或 L1_SUPER 全局模拟未携带单一 activeScope 时，
     * 优先从设备台账表反查该 deviceCode 唯一租户三元组（或 L1 当前选定项目/区域），避免落入 UNSCOPED/NULL。
     */
    private ScopeTriple inferDeviceWriteTuple(String deviceCode, UserContext ctx) {
        if (ctx == null && !ScsCentralScope.legacyMachineIngress()) {
            return null;
        }
        if (attributionJdbc != null && deviceCode != null && !deviceCode.isBlank()) {
            try {
                String sql = "SELECT project_id, region_id, subsystem_code FROM "
                        + com.bproject.safety.config.ScsDatabaseSchemas.legacyTable("collision_device")
                        + " WHERE device_code = :code LIMIT 1";
                List<Map<String, Object>> rows = attributionJdbc.queryForList(sql, Map.of("code", deviceCode));
                if (!rows.isEmpty()) {
                    Object p = rows.get(0).get("project_id");
                    Object r = rows.get(0).get("region_id");
                    Object s = rows.get(0).get("subsystem_code");
                    if (p instanceof String ps && r instanceof String rs && s instanceof String ss
                            && !ps.isBlank() && !rs.isBlank() && !ss.isBlank()
                            && !"LEGACY".equalsIgnoreCase(ps) && !"UNASSIGNED".equalsIgnoreCase(rs)) {
                        return new ScopeTriple(ps.trim(), rs.trim(), ss.trim());
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (ctx != null && ctx.global()
                && ctx.projectId() != null && !ctx.projectId().isBlank()
                && !"LEGACY".equalsIgnoreCase(ctx.projectId()) && !"*".equals(ctx.projectId().trim())
                && ctx.regionId() != null && !ctx.regionId().isBlank()
                && !"UNASSIGNED".equalsIgnoreCase(ctx.regionId()) && !"*".equals(ctx.regionId().trim())) {
            String sys = (ctx.subsystemCode() == null || ctx.subsystemCode().isBlank()) ? "SCS" : ctx.subsystemCode();
            return new ScopeTriple(ctx.projectId().trim(), ctx.regionId().trim(), sys.trim());
        }
        return null;
    }

    private static String tupleKey(ScopeTriple t) {
        return t.projectId() + "|" + t.regionId() + "|" + t.subsystemCode();
    }

    private static String scopedEntryKey(String scopeKey, String nodeCode) {
        return (scopeKey == null || UNSCOPED_KEY.equals(scopeKey)) ? nodeCode : scopeKey + SCOPE_SEP + nodeCode;
    }

    private static String scopeKeyOf(String mapKey) {
        if (mapKey == null) return UNSCOPED_KEY;
        int idx = mapKey.indexOf(SCOPE_SEP);
        return idx < 0 ? UNSCOPED_KEY : mapKey.substring(0, idx);
    }

    private static ScopeTriple parseScopeKey(String scopeKey) {
        if (scopeKey == null || scopeKey.isBlank() || UNSCOPED_KEY.equals(scopeKey)) {
            return null;
        }
        String[] parts = scopeKey.split("\\|", -1);
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
            return null;
        }
        return new ScopeTriple(parts[0], parts[1], parts[2]);
    }

    private static boolean isScopeVisible(String entryScopeKey, UserContext ctx) {
        if (ctx == null) {
            return UNSCOPED_KEY.equals(entryScopeKey);
        }
        if (ctx.global()) {
            return true;
        }
        if (ctx.scopeMode() != ScopeSql.Mode.SCOPED || ctx.activeScope() == null || ctx.activeScope().isEmpty()) {
            return false;
        }
        for (ScopeTriple t : ctx.activeScope()) {
            if (tupleKey(t).equals(entryScopeKey)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAbnormal(String state) {
        return SixLayerInterlock.SHIELDED.equals(state) || SixLayerInterlock.FAULT.equals(state)
                || SixLayerInterlock.OFFLINE.equals(state);
    }

    private static String riskFor(String state) {
        if (SixLayerInterlock.FAULT.equals(state) || SixLayerInterlock.SHIELDED.equals(state)) return RiskLevels.URGENT;
        return RiskLevels.SEVERE;
    }

    private static int riskRank(String code) {
        if (RiskLevels.URGENT.equals(code)) return 4;
        if (RiskLevels.SEVERE.equals(code)) return 3;
        if (RiskLevels.WARNING.equals(code)) return 2;
        return 1;
    }


    private String shortLayerCode(String layerCode) {
        return layerCode.substring(0, 2); // L1..L6
    }

    private String nowIso() {
        return OffsetDateTime.now(clock.withZone(ZONE)).toString();
    }

    private static String normalizeCode(String s) {
        if (s == null) return null;
        String t = s.trim().toUpperCase(java.util.Locale.ROOT);
        return t.isEmpty() ? null : t;
    }

    private static String clip(String s, int max) {
        if (s == null) return null;
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private void reportInterlockTaskEvent(String scopeKey, Entry e, String fromState, String toState,
                                          String actionType, String actionCode, String riskCode,
                                          String detail, String alertId, boolean timeoutTriggered) {
        if (taskEventReporter == null || e == null) {
            return;
        }
        ScopeTriple entryScope = parseScopeKey(scopeKey);
        String taskId = com.bproject.safety.module.alert.model.TaskIdResolver.parse(detail)
                .or(() -> com.bproject.safety.module.alert.model.TaskIdResolver.parse(e.nodeCode()))
                .orElse(null);
        String sysSeverity = com.bproject.safety.module.platform.AlertLevelCompat.toSysLevel(riskCode);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("layerCode", e.layerCode());
        params.put("fromState", fromState);
        params.put("toState", toState);
        params.put("shielded", SixLayerInterlock.SHIELDED.equals(toState) || e.shieldedFlag());
        params.put("timeoutTriggered", timeoutTriggered);
        if (riskCode != null) params.put("riskCode", riskCode);
        if (sysSeverity != null) params.put("severity", sysSeverity);
        if (alertId != null) params.put("alertId", alertId);
        var layer = SixLayerInterlock.findLayer(e.layerCode());
        String layerName = layer == null ? e.layerCode() : layer.name();
        String summary = "[" + e.layerCode() + "] " + e.nodeCode() + "（" + layerName + "）状态 "
                + SixLayerInterlock.label(fromState) + " -> " + SixLayerInterlock.label(toState)
                + (detail == null || detail.isBlank() ? "" : "：" + detail);
        taskEventReporter.reportAfterCommit(new com.bproject.safety.module.platform.SysTaskEventReporter.EventInput(
                null,
                taskId,
                entryScope == null ? null : entryScope.projectId(),
                entryScope == null ? null : entryScope.regionId(),
                actionType,
                actionCode,
                "INTERLOCK_NODE",
                e.nodeCode(),
                e.deviceCode(),
                e.layerCode(),
                isAbnormal(toState) ? "ABNORMAL" : "SUCCESS",
                summary,
                null,
                e.source(),
                params));
    }

    private void broadcastChanged(java.util.Collection<String> deviceCodes) {
        if (publisher != null) {
            List<String> codes = deviceCodes == null ? List.of() : List.copyOf(deviceCodes);
            publisher.publish(LIVE_EVENT_TYPE, Map.of(
                    "source", "interlock-monitor",
                    "deviceCodes", codes,
                    "at", nowIso()));
        }
    }

    public record ApplyResult(int applied, List<String> ignored) {}
}
