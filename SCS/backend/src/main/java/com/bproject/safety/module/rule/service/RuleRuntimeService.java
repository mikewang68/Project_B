package com.bproject.safety.module.rule.service;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.geo.Polygon2D;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsMachineRegistry;
import com.bproject.safety.module.ai.model.DemoAiEvent;
import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertEvidence.PersonnelEvidence;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.FenceRepository;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.rule.model.DemoRule;
import com.bproject.safety.module.rule.model.RuleStatuses;
import com.bproject.safety.module.rule.repository.RuleRepository;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 演示级规则运行时：把已生效的演示规则接到真实 ingest 链路上。
 *
 * <p>不是通用规则 DSL，只识别 3 类演示规则（未戴安全帽 / 防撞距离 / 闯入危险区）。
 * 规则和围栏以只读快照缓存并按多租户 {@link ScopeTriple} 分桶隔离，定时刷新；
 * ingest 在机器或租户请求里执行时严格匹配当前作用域分桶（fail-closed，绝不跨租户回退）。</p>
 */
@Service
public class RuleRuntimeService {

    private static final Logger log = LoggerFactory.getLogger(RuleRuntimeService.class);
    private static final Pattern NUMBER = Pattern.compile("-?\\d+(?:\\.\\d+)?");
    private static final String DEMO_PREFIX = "SIM-DEMO-SCS-20261113-RULE-";

    private final RuleRepository ruleRepository;
    private final FenceRepository fenceRepository;
    private final AlertService alertService;
    private final Clock clock;
    private final Map<String, String> activeIntrusion = new ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.module.platform.SysEffectiveConfigClient sysEffectiveConfigClient;

    private volatile Snapshot snapshot = Snapshot.EMPTY;

    public RuleRuntimeService(RuleRepository ruleRepository, FenceRepository fenceRepository,
                              AlertService alertService, Clock clock) {
        this.ruleRepository = ruleRepository;
        this.fenceRepository = fenceRepository;
        this.alertService = alertService;
        this.clock = clock;
    }

    /** 当前生效规则/围栏快照；调度线程加载全量后按租户 ScopeTriple 分桶存储。 */
    @Scheduled(fixedDelayString = "${scs.rule-runtime.refresh-ms:5000}",
            initialDelayString = "${scs.rule-runtime.initial-delay-ms:5000}")
    public void refresh() {
        try {
            List<DemoRule> loadedRules = ruleRepository.findAll().stream()
                    .filter(this::effective)
                    .toList();
            List<DemoFence> loadedFences = fenceRepository.findAll().stream()
                    .filter(f -> FenceStatuses.EFFECTIVE.equals(f.statusCode))
                    .toList();
            snapshot = Snapshot.build(loadedRules, loadedFences);
            log.debug("rule runtime refreshed: {} effective rules ({} tenant buckets), {} effective fences ({} tenant buckets)",
                    loadedRules.size(), snapshot.rulesByScope().size(),
                    loadedFences.size(), snapshot.fencesByScope().size());
        } catch (RuntimeException ex) {
            // 数据库暂时不可用时保留上一版快照，ingest 不因规则刷新失败而中断。
            log.warn("rule runtime refresh failed: {}", ex.getMessage());
        }
    }

    /** 防撞距离规则：命中则返回规则与阈值，供 CollisionService 在告警上写 ruleCode/version。 */
    public Optional<MatchedRule> matchCollision(double distance) {
        return findRule("02", "防撞距离", null).map(rule -> {
            double defaultThreshold = defaultCollisionAlertThreshold();
            double threshold = numericParam(rule, "距离", "阈值").orElse(defaultThreshold);
            if (distance > threshold) return null;
            return new MatchedRule(rule.id, rule.version, riskOf(rule), threshold, null, null);
        });
    }

    private double defaultCollisionAlertThreshold() {
        if (sysEffectiveConfigClient == null || !sysEffectiveConfigClient.isConfigured()) return 5.4;
        var ctx = ScsCentralScope.current();
        return sysEffectiveConfigClient.collisionSevereAlertThresholdM(
                ctx == null ? null : ctx.projectId(),
                ctx == null ? null : ctx.regionId());
    }

    /** AI 安全帽/反光衣规则：按事件类型与置信度阈值匹配；确认时把规则依据写进 Alert。 */
    public Optional<MatchedRule> matchAi(DemoAiEvent event) {
        if (event == null || event.type == null) return Optional.empty();
        String type = event.type;
        if (!(type.contains("安全帽") || type.contains("反光衣") || type.contains("未佩戴"))) {
            return Optional.empty();
        }
        return findRule("01", "未戴安全帽", event.scope()).map(rule -> {
            double threshold = numericParam(rule, "置信", "阈值").orElse(80.0);
            if (threshold > 0 && threshold <= 1) threshold *= 100;
            if (event.confidence < threshold) return null;
            return new MatchedRule(rule.id, rule.version, riskOf(rule), threshold, null, null);
        });
    }

    /**
     * 人员闯入规则：优先按当前租户规则的 areas 判定；没有 area 时退回当前租户已生效危险围栏的
     * Point-In-Polygon 判定。返回 matched 时由调用方决定是否建单。
     */
    public Optional<MatchedRule> matchIntrusion(DemoPersonnel person, double x, double y, String area) {
        if (person == null) return Optional.empty();
        return findRule("03", "闯入危险区", null).map(rule -> {
            if (rule.areas != null && !rule.areas.isEmpty()) {
                boolean hit = rule.areas.stream()
                        .anyMatch(a -> "全部区域".equals(a) || a.equals(area));
                return hit ? new MatchedRule(rule.id, rule.version, riskOf(rule), 0, area, null) : null;
            }
            for (DemoFence fence : visibleFences()) {
                if (!"危险区域".equals(fence.kind) && !"预警区域".equals(fence.kind)) continue;
                List<double[]> coords = fence.polygon.stream().map(FencePoint::xy).toList();
                if (Polygon2D.contains(x, y, coords)) {
                    return new MatchedRule(rule.id, rule.version,
                            riskOf(rule), 0, fence.area, fence);
                }
            }
            return null;
        });
    }

    /**
     * 在人员位置 ingest 后调用：命中闯入规则时创建一条带规则来源的 Alert。
     *
     * <p>命名机器来源（UWB 桥）没有 ALERT 对象；这里使用与雷达相同的请求级派生授权，
     * 只允许当前人员对应的 PERSON_INTRUSION 告警。同一租户+人员/规则未离开前不重复建单。</p>
     */
    public void evaluateIntrusion(DemoPersonnel person, double x, double y, String area) {
        if (person == null) return;
        String activeKey = currentScopeNamespace() + "::" + person.id;
        var matched = matchIntrusion(person, x, y, area);
        if (matched.isEmpty()) {
            activeIntrusion.remove(activeKey);
            return;
        }
        MatchedRule rule = matched.get();
        String dedup = "PERSON_INTRUSION:" + person.id + ":"
                + (rule.fence() != null ? rule.fence().id : rule.code());
        if (dedup.equals(activeIntrusion.get(activeKey))) return;

        var machine = ScsMachineRegistry.current();
        if (machine != null) {
            ScsCentralScope.bindDerivedMachineAuth(
                    ScsCentralScope.Root.PERSONNEL, person.id, ScsCentralScope.Root.ALERT);
        }
        try {
            String zoneName = rule.fence() != null ? rule.fence().name : rule.area();
            String risk = RiskLevels.normalize(rule.riskCode());
            if (risk == null) risk = RiskLevels.WARNING;
            alertService.createRiskAlert(new AlertService.NewRiskAlert(
                    "人员安全", dedup,
                    person.name + "进入" + zoneName, "人员越界", risk,
                    rule.area() == null ? area : rule.area(),
                    person.name + "（" + person.jobNo + "）",
                    rule.code(), rule.version(),
                    DecisionSources.RULE, rule.code(), rule.version(), 0,
                    PersonnelEvidence.of(List.of(new AlertEvidence.Point((int) x, (int) y)),
                            (rule.area() == null ? area : rule.area()) + " · 规则命中",
                            rule.fence() != null ? rule.fence().name : "规则区域",
                            person.braceletId, "在线", "—"),
                    person.name + " 命中规则 " + rule.code() + " v" + rule.version(),
                    "规则区域条件命中，生成人员越界告警"));
            activeIntrusion.put(activeKey, dedup);
        } catch (RuntimeException ex) {
            log.warn("rule intrusion alert failed for {}: {}", person.id, ex.getMessage());
        } finally {
            if (machine != null) ScsCentralScope.clearDerivedMachineAuth();
        }
    }

    private Optional<DemoRule> findRule(String demoCodeSuffix, String namePart, ScopeTriple preferredScope) {
        String exact = DEMO_PREFIX + demoCodeSuffix;
        return visibleRules(preferredScope).stream()
                .filter(rule -> exact.equals(rule.id) || (rule.name != null && rule.name.contains(namePart)))
                .findFirst();
    }

    private List<DemoRule> visibleRules(ScopeTriple preferredScope) {
        Snapshot snap = this.snapshot;
        return selectScoped(snap.rulesByScope(), snap.allRules(), snap.multiTenant(), preferredScope);
    }

    private List<DemoFence> visibleFences() {
        Snapshot snap = this.snapshot;
        return selectScoped(snap.fencesByScope(), snap.allFences(), snap.multiTenant(), null);
    }

    private static <T> List<T> selectScoped(Map<ScopeTriple, List<T>> byScope,
                                            List<T> allItems,
                                            boolean multiTenant,
                                            ScopeTriple preferredScope) {
        ScopeTriple normPreferred = normalizeScope(preferredScope);
        UserContext ctx = ScsCentralScope.current();
        if (ctx != null) {
            if (ctx.scopeMode() == ScopeSql.Mode.DENY) {
                return List.of();
            }
            if (!ctx.global()) {
                List<ScopeTriple> active = ctx.activeScope();
                if (active == null || active.isEmpty()) {
                    return List.of();
                }
                List<T> out = new ArrayList<>();
                for (ScopeTriple t : active) {
                    ScopeTriple norm = normalizeScope(t);
                    if (norm == null) continue;
                    if (normPreferred != null && !normPreferred.equals(norm)) continue;
                    out.addAll(byScope.getOrDefault(norm, List.of()));
                }
                return out;
            }
            if (normPreferred != null) {
                return byScope.getOrDefault(normPreferred, List.of());
            }
            ScopeTriple selected = normalizeScope(new ScopeTriple(ctx.projectId(), ctx.regionId(),
                    ctx.subsystemCode() == null || ctx.subsystemCode().isBlank() ? "SCS" : ctx.subsystemCode()));
            if (selected != null) {
                return byScope.getOrDefault(selected, List.of());
            }
            return unscopedItems(allItems, multiTenant);
        }
        var machine = ScsMachineRegistry.current();
        if (machine != null && machine.scope() != null) {
            ScopeTriple normMachine = normalizeScope(machine.scope());
            if (normMachine == null || (normPreferred != null && !normPreferred.equals(normMachine))) {
                return List.of();
            }
            return byScope.getOrDefault(normMachine, List.of());
        }
        if (normPreferred != null) {
            return byScope.getOrDefault(normPreferred, List.of());
        }
        return unscopedItems(allItems, multiTenant);
    }

    /**
     * 上下文给不出唯一租户（遗留 X-API-Key、未选项目的全局账号）时：快照里只有一个租户则无歧义，照常匹配；
     * 多租户并存则不匹配任何规则/围栏，避免拿到别家的阈值与围栏。此时防碰撞仍按默认阈值建单、
     * 人员越界仍由危险区状态机建单，只是告警上不带规则编号。
     */
    private static <T> List<T> unscopedItems(List<T> allItems, boolean multiTenant) {
        return multiTenant ? List.of() : allItems;
    }

    private static String currentScopeNamespace() {
        UserContext ctx = ScsCentralScope.current();
        if (ctx != null && !ctx.global() && ctx.activeScope() != null && !ctx.activeScope().isEmpty()) {
            ScopeTriple first = normalizeScope(ctx.activeScope().get(0));
            if (first != null) {
                return first.projectId() + ":" + first.regionId() + ":" + first.subsystemCode();
            }
        }
        var machine = ScsMachineRegistry.current();
        if (machine != null && machine.scope() != null) {
            ScopeTriple norm = normalizeScope(machine.scope());
            if (norm != null) {
                return norm.projectId() + ":" + norm.regionId() + ":" + norm.subsystemCode();
            }
        }
        return "UNSCOPED";
    }

    private static ScopeTriple normalizeScope(ScopeTriple raw) {
        if (raw == null || raw.projectId() == null || raw.regionId() == null || raw.subsystemCode() == null) {
            return null;
        }
        String p = raw.projectId().trim().toUpperCase(Locale.ROOT);
        String r = raw.regionId().trim().toUpperCase(Locale.ROOT);
        String s = raw.subsystemCode().trim().toUpperCase(Locale.ROOT);
        if (p.isEmpty() || r.isEmpty() || s.isEmpty() || "LEGACY".equals(p) || "UNASSIGNED".equals(r)) {
            return null;
        }
        return new ScopeTriple(p, r, s);
    }

    private boolean effective(DemoRule rule) {
        return RuleStatuses.ACTIVE.equals(rule.statusCode) || "EFFECTIVE".equals(rule.statusCode);
    }

    private static String riskOf(DemoRule rule) {
        return rule.riskCode != null ? rule.riskCode : RiskLevels.WARNING;
    }

    private static Optional<Double> numericParam(DemoRule rule, String... labels) {
        if (rule.params == null) return Optional.empty();
        for (DemoRule.Param param : rule.params) {
            if (param == null || param.label() == null || param.value() == null) continue;
            for (String label : labels) {
                if (param.label().contains(label)) {
                    Matcher m = NUMBER.matcher(param.value());
                    if (m.find()) {
                        try {
                            return Optional.of(Double.parseDouble(m.group()));
                        } catch (NumberFormatException ignored) {
                            // fall through to the next parameter
                        }
                    }
                }
            }
        }
        return Optional.empty();
    }

    private record Snapshot(Map<ScopeTriple, List<DemoRule>> rulesByScope,
                            List<DemoRule> allRules,
                            Map<ScopeTriple, List<DemoFence>> fencesByScope,
                            List<DemoFence> allFences) {
        /** 规则与围栏合并统计，已归属的租户是否超过一个。 */
        boolean multiTenant() {
            java.util.Set<ScopeTriple> tenants = new java.util.HashSet<>(rulesByScope.keySet());
            tenants.addAll(fencesByScope.keySet());
            return tenants.size() > 1;
        }

        static final Snapshot EMPTY = new Snapshot(Map.of(), List.of(), Map.of(), List.of());

        static Snapshot build(List<DemoRule> rules, List<DemoFence> fences) {
            Map<ScopeTriple, List<DemoRule>> rMap = new LinkedHashMap<>();
            for (DemoRule r : rules) {
                ScopeTriple norm = normalizeScope(r.scope());
                if (norm != null) {
                    rMap.computeIfAbsent(norm, k -> new ArrayList<>()).add(r);
                }
            }
            Map<ScopeTriple, List<DemoRule>> immRules = new LinkedHashMap<>();
            rMap.forEach((k, v) -> immRules.put(k, List.copyOf(v)));

            Map<ScopeTriple, List<DemoFence>> fMap = new LinkedHashMap<>();
            for (DemoFence f : fences) {
                ScopeTriple norm = normalizeScope(f.scope());
                if (norm != null) {
                    fMap.computeIfAbsent(norm, k -> new ArrayList<>()).add(f);
                }
            }
            Map<ScopeTriple, List<DemoFence>> immFences = new LinkedHashMap<>();
            fMap.forEach((k, v) -> immFences.put(k, List.copyOf(v)));

            return new Snapshot(
                    Map.copyOf(immRules),
                    List.copyOf(rules),
                    Map.copyOf(immFences),
                    List.copyOf(fences));
        }
    }

    /** 一条规则命中后的轻量结果；threshold 仅用于展示/调试。 */
    public record MatchedRule(String code, String version, String riskCode,
                              double threshold, String area, DemoFence fence) {
    }
}
