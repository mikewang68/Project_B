package com.bproject.safety.module.rule.service;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventTypes;
import com.bproject.safety.module.rule.dto.RuleRequests.ConflictIgnoreRequest;
import com.bproject.safety.module.rule.dto.RuleRequests.CreateRuleRequest;
import com.bproject.safety.module.rule.dto.RuleRequests.OperatorRequest;
import com.bproject.safety.module.rule.dto.RuleRequests.RedeliverRequest;
import com.bproject.safety.module.rule.dto.RuleRequests.RollbackRequest;
import com.bproject.safety.module.rule.dto.RuleRequests.SimulateRequest;
import com.bproject.safety.module.rule.dto.RuleRequests.UpdateRuleRequest;
import com.bproject.safety.module.rule.model.DemoRule;
import com.bproject.safety.module.rule.model.DemoRule.EdgeNode;
import com.bproject.safety.module.rule.model.DemoRule.Param;
import com.bproject.safety.module.rule.model.DemoRule.Version;
import com.bproject.safety.module.rule.model.RuleStatuses;
import com.bproject.safety.module.rule.repository.RuleQuery;
import com.bproject.safety.module.rule.repository.RuleRepository;
import java.time.Clock;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * 规则配置业务服务（Backend Demo）：CRUD、版本历史、状态流转、发布（边缘同步）、
 * 版本异常 / 重新下发、回滚（生成新版本再走发布）、冲突检查与数值仿真。
 *
 * <p>不实现规则引擎 / DSL / Drools；实时人员越界 / 碰撞判定仍由既有 Demo 逻辑负责，
 * 本服务只管理规则生命周期。非法状态流转统一抛 409 STATE_CONFLICT。</p>
 */
@Service
public class RuleService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter D = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final List<String> EDGE_IDS = List.of("EDGE-01", "EDGE-02", "EDGE-03", "EDGE-04");
    private static final String DEFAULT_APPROVER = "安全总监 赵民";

    private final RuleRepository repository;
    private final DomainLivePublisher publisher;
    private final Clock clock;
    private final RuleNumberGenerator numberGenerator;
    /** review-#4/#10：事务化路径的广播经 gate 延迟到 afterCommit。 */
    private final com.bproject.safety.common.realtime.LiveEventGate gate;
    /** 冲突忽略决策存储（可为空：历史测试直连构造），空时不落库仅内存态。 */
    private final com.bproject.safety.module.rule.repository.RuleConflictIgnoreStore conflictIgnoreStore;
    private final RuleEdgeSimulatorClient edgeSimulator;

    /** 兼容历史测试直连（无广播门控，行为与旧版一致）。 */
    public RuleService(RuleRepository repository, DomainLivePublisher publisher, Clock clock,
                       RuleNumberGenerator numberGenerator) {
        this(repository, publisher, clock, numberGenerator, null, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RuleService(RuleRepository repository, DomainLivePublisher publisher, Clock clock,
                       RuleNumberGenerator numberGenerator,
                       @org.springframework.lang.Nullable com.bproject.safety.common.realtime.LiveEventGate gate,
                       @org.springframework.lang.Nullable com.bproject.safety.module.rule.repository.RuleConflictIgnoreStore conflictIgnoreStore,
                       @Nullable RuleEdgeSimulatorClient edgeSimulator) {
        this.repository = repository;
        this.publisher = publisher;
        this.clock = clock;
        this.numberGenerator = numberGenerator;
        this.gate = gate;
        this.edgeSimulator = edgeSimulator;
        this.conflictIgnoreStore = conflictIgnoreStore != null
                ? conflictIgnoreStore
                : new com.bproject.safety.module.rule.repository.InMemoryRuleConflictIgnoreStore();
    }

    /** 广播统一收口：有事务时延迟至 afterCommit，避免"广播已发、事务回滚"。 */
    private void broadcast(String type, java.util.Map<String, Object> data) {
        if (gate != null) {
            gate.buffer(() -> publisher.publish(type, data));
        } else {
            publisher.publish(type, data);
        }
    }

    // ---------- 查询 ----------

    public List<DemoRule> list(String keyword, String category, String status, String risk) {
        return repository.filter(new RuleQuery(keyword, normalize(category), normalize(status), normalize(risk)));
    }

    public DemoRule get(String id) {
        return require(id);
    }

    public Map<String, Object> metrics() {
        List<DemoRule> all = repository.findAll();
        String today = nowDate();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("active", all.stream().filter(r -> RuleStatuses.ACTIVE.equals(r.statusCode)).count());
        m.put("review", all.stream().filter(r -> RuleStatuses.REVIEW.equals(r.statusCode)).count());
        m.put("draft", all.stream().filter(r -> RuleStatuses.DRAFT.equals(r.statusCode)).count());
        m.put("mismatch", all.stream().filter(r -> RuleStatuses.MISMATCH.equals(r.statusCode)).count());
        m.put("changedToday", all.stream().filter(r -> r.updatedAt != null && r.updatedAt.startsWith(today)).count());
        return m;
    }

    public List<Version> versions(String id) {
        return require(id).versions;
    }

    // ---------- 新建 / 编辑 ----------

    public DemoRule create(CreateRuleRequest req) {
        if (req == null || isBlank(req.name())) {
            throw ApiException.unprocessable("规则名称不能为空");
        }
        DemoRule r = new DemoRule();
        r.id = nextRuleId(req.category());
        r.name = req.name();
        r.category = firstNonBlank(req.category(), "人员安全");
        r.type = req.type();
        r.scope = req.scope();
        r.areas = req.areas() == null ? new ArrayList<>() : new ArrayList<>(req.areas());
        r.version = "v1.0";
        r.platformVersion = "v1.0";
        r.riskCode = com.bproject.safety.module.alert.model.RiskLevels
                .normalize(firstNonBlank(req.risk(), "一般"));
        r.owner = firstNonBlank(req.owner(), "安全员 李娜");
        r.approver = bool(req.submitReview()) ? "待审批" : "—";
        r.effectiveAt = "—";
        r.description = firstNonBlank(req.description(), "人工新建规则（Backend Demo）");
        r.relatedModules = req.relatedModules() == null ? List.of("告警中心") : new ArrayList<>(req.relatedModules());
        r.params = req.params() == null ? new ArrayList<>() : new ArrayList<>(req.params());
        r.actions = req.actions() == null ? new ArrayList<>() : new ArrayList<>(req.actions());
        r.highRisk = bool(req.highRisk());
        r.statusCode = bool(req.submitReview()) ? RuleStatuses.REVIEW : RuleStatuses.DRAFT;
        r.updatedAt = nowDateTime();
        r.versions = new ArrayList<>(List.of(new Version(r.version, nowDate(),
                bool(req.submitReview()) ? "新建并提交评审" : "新建草稿", r.owner, "当前", null)));
        r.edgeNodes = placeholderNodes();
        snapshot(r, r.version);
        repository.save(r);
        publishChanged(r);
        return get(r.id);
    }

    public synchronized DemoRule update(String id, UpdateRuleRequest req) {
        DemoRule r = require(id);
        boolean asNew = bool(req.asNewVersion());
        boolean isActive = RuleStatuses.ACTIVE.equals(r.statusCode);
        String newVersion = null;
        if (asNew) {
            // 已生效规则“新建版本”：不覆盖历史，版本号 minor +1，回到草稿 / 待评审
            String oldVersion = r.version;
            newVersion = bumpMinor(oldVersion);
            r.versions = prependVersion(r, newVersion,
                    bool(req.submitReview()) ? "基于上一版本修订，提交评审" : "新版本草稿", null);
            r.version = newVersion;
            r.platformVersion = newVersion;
            r.sourceVersion = null;
        } else if (isActive) {
            // ACTIVE 规则普通编辑：主状态保持 ACTIVE，记录新版本草稿，边缘节点仍维持当前 active 版本
            newVersion = bumpMinor(r.version);
            if (r.versions == null || r.versions.isEmpty() || !newVersion.equals(r.versions.get(0).version())) {
                r.versions = prependVersion(r, newVersion, "新版本草稿", null);
            }
        }
        if (req.name() != null) {
            r.name = req.name();
        }
        if (req.category() != null) {
            r.category = req.category();
        }
        if (req.areas() != null) {
            r.areas = new ArrayList<>(req.areas());
        }
        if (req.risk() != null) {
            r.riskCode = com.bproject.safety.module.alert.model.RiskLevels.normalize(req.risk());
        }
        if (req.params() != null) {
            r.params = new ArrayList<>(req.params());
        }
        if (req.actions() != null) {
            r.actions = new ArrayList<>(req.actions());
        }
        if (req.highRisk() != null) {
            r.highRisk = req.highRisk();
        }
        if (req.description() != null) {
            r.description = req.description();
        }
        if (req.relatedModules() != null) {
            r.relatedModules = new ArrayList<>(req.relatedModules());
        }
        if (newVersion != null) {
            snapshot(r, newVersion);
        }
        if (!isActive || asNew) {
            r.statusCode = bool(req.submitReview()) ? RuleStatuses.REVIEW : RuleStatuses.DRAFT;
            r.approver = bool(req.submitReview()) ? "待审批" : "—";
            r.effectiveAt = "—";
        }
        r.updatedAt = nowDateTime();
        repository.save(r);
        publishChanged(r);
        return get(id);
    }

    // ---------- 状态流转 ----------

    public synchronized DemoRule submit(String id, OperatorRequest req) {
        DemoRule r = require(id);
        requireStatus(r, RuleStatuses.DRAFT);
        if (r.highRisk && !bool(req == null ? null : req.confirmHighRisk())) {
            throw ApiException.unprocessable("高危规则提交评审需显式二次确认（confirmHighRisk=true）");
        }
        r.statusCode = RuleStatuses.REVIEW;
        r.approver = "待审批";
        r.updatedAt = nowDateTime();
        repository.save(r);
        publishChanged(r);
        return get(id);
    }

    public synchronized DemoRule approve(String id, OperatorRequest req) {
        DemoRule r = require(id);
        requireStatus(r, RuleStatuses.REVIEW);
        if (r.highRisk && !bool(req == null ? null : req.confirmHighRisk())) {
            throw ApiException.unprocessable("高危安全参数批准需显式二次确认（confirmHighRisk=true）");
        }
        r.statusCode = RuleStatuses.APPROVED;
        r.approver = DEFAULT_APPROVER;
        r.updatedAt = nowDateTime();
        repository.save(r);
        publishChanged(r);
        return get(id);
    }

    public synchronized DemoRule reject(String id, OperatorRequest req) {
        DemoRule r = require(id);
        requireStatus(r, RuleStatuses.REVIEW);
        r.statusCode = RuleStatuses.DRAFT;
        r.approver = "—";
        String comment = req != null && !isBlank(req.comment()) ? "（驳回原因：" + req.comment() + "）" : "";
        r.versions = prependVersion(r, r.version, "评审驳回，退回草稿" + comment, null);
        r.updatedAt = nowDateTime();
        repository.save(r);
        publishChanged(r);
        return get(id);
    }

    /** review-#4：PUBLISHING→ACTIVE 两次 save 原子化，中途失败规则不再永久卡 PUBLISHING。 */
    @org.springframework.transaction.annotation.Transactional
    public synchronized DemoRule publish(String id, com.bproject.safety.module.rule.dto.RuleRequests.PublishRequest req) {
        DemoRule r = require(id);
        if (!RuleStatuses.APPROVED.equals(r.statusCode) && !RuleStatuses.ACTIVE.equals(r.statusCode)) {
            throw ApiException.conflict("当前状态不允许执行该操作（当前状态：" + RuleStatuses.label(r.statusCode) + "）");
        }
        String targetVersion = (r.versions != null && !r.versions.isEmpty()) ? r.versions.get(0).version() : r.version;
        if (edgeSimulator != null && edgeSimulator.enabled()) {
            if (!targetVersion.equals(r.version) || RuleStatuses.APPROVED.equals(r.statusCode)
                    || r.versionSnapshots == null || !r.versionSnapshots.containsKey(targetVersion)) {
                snapshot(r, targetVersion);
            }
            r.version = targetVersion;
            r.platformVersion = targetVersion;
            return syncWithSimulatedEdges(r, null, LiveEventTypes.RULE_PUBLISHED);
        }
        // 模拟 EDGE-01~04 同步：全部成功后规则生效（不连接真实边缘节点）
        r.statusCode = RuleStatuses.PUBLISHING;
        repository.save(r);
        r.version = targetVersion;
        r.platformVersion = targetVersion;
        r.edgeNodes = syncedNodes(targetVersion);
        r.statusCode = RuleStatuses.ACTIVE;
        r.effectiveAt = nowDateTime();
        r.updatedAt = nowDateTime();
        repository.save(r);
        // 有事务时延迟到 afterCommit 再广播，避免"广播已发、事务回滚"
        broadcast(LiveEventTypes.RULE_PUBLISHED, syncData(r));
        return get(id);
    }

    public synchronized DemoRule redeliver(String id, RedeliverRequest req) {
        DemoRule r = require(id);
        String nodeId = req == null ? null : req.nodeId();
        if (edgeSimulator != null && edgeSimulator.enabled()) {
            if (!List.of(RuleStatuses.ACTIVE, RuleStatuses.MISMATCH, RuleStatuses.PUBLISHING).contains(r.statusCode)) {
                throw ApiException.conflict("规则版本尚不可重发");
            }
            if (!isBlank(nodeId) && !EDGE_IDS.contains(nodeId)) {
                throw ApiException.unprocessable("未知边缘节点: " + nodeId);
            }
            if (r.versionSnapshots == null || !r.versionSnapshots.containsKey(r.version)) {
                snapshot(r, r.version);
            }
            return syncWithSimulatedEdges(r, nodeId, LiveEventTypes.RULE_SYNC_CHANGED);
        }
        List<EdgeNode> nodes = new ArrayList<>();
        for (EdgeNode n : r.edgeNodes) {
            if (nodeId == null || nodeId.isBlank() || nodeId.equals(n.node())) {
                nodes.add(new EdgeNode(n.node(), r.version, RuleStatuses.EDGE_SYNCED));
            } else {
                nodes.add(n);
            }
        }
        // 未指定节点时（全量重下发）兜底补齐 4 个节点
        if (nodeId == null || nodeId.isBlank()) {
            nodes = syncedNodes(r.version);
        }
        r.edgeNodes = nodes;
        boolean allSynced = r.edgeNodes.size() == EDGE_IDS.size()
                && r.edgeNodes.stream().allMatch(n -> RuleStatuses.EDGE_SYNCED.equals(n.state()));
        if (allSynced && RuleStatuses.MISMATCH.equals(r.statusCode)) {
            r.statusCode = RuleStatuses.ACTIVE;
            r.effectiveAt = nowDateTime();
        }
        r.updatedAt = nowDateTime();
        repository.save(r);
        publisher.publish(LiveEventTypes.RULE_SYNC_CHANGED, syncData(r));
        return get(id);
    }

    private DemoRule syncWithSimulatedEdges(DemoRule rule, String nodeId, String eventType) {
        List<EdgeNode> nodes = new ArrayList<>(rule.edgeNodes);
        List<Integer> pending = new ArrayList<>();
        for (int i = 0; i < nodes.size(); i++) {
            EdgeNode node = nodes.get(i);
            boolean selected = isBlank(nodeId) || node.node().equals(nodeId);
            boolean confirmed = rule.version.equals(node.version()) && RuleStatuses.EDGE_SYNCED.equals(node.state());
            if (selected && !confirmed) {
                nodes.set(i, new EdgeNode(node.node(), node.version(), RuleStatuses.EDGE_SYNCING));
                pending.add(i);
            }
        }
        if (pending.isEmpty()) {
            return rule;
        }
        rule.edgeNodes = nodes;
        rule.statusCode = RuleStatuses.PUBLISHING;
        rule.effectiveAt = "—";
        rule.updatedAt = nowDateTime();
        repository.save(rule);

        for (int index : pending) {
            nodes.set(index, edgeSimulator.deliver(rule, nodes.get(index)));
        }
        boolean allConfirmed = nodes.stream().allMatch(node -> rule.version.equals(node.version())
                && RuleStatuses.EDGE_SYNCED.equals(node.state()));
        rule.statusCode = allConfirmed ? RuleStatuses.ACTIVE : RuleStatuses.MISMATCH;
        rule.effectiveAt = allConfirmed ? nowDateTime() : "—";
        rule.updatedAt = nowDateTime();
        repository.save(rule);
        broadcast(eventType, syncData(rule));
        return get(rule.id);
    }

    public synchronized Map<String, Object> rollback(String id, RollbackRequest req) {
        DemoRule r = require(id);
        if (req == null || isBlank(req.targetVersion())) {
            throw ApiException.unprocessable("回滚必须指定目标历史版本");
        }
        String target = req.targetVersion();
        Version historical = r.versions.stream().filter(v -> v.version().equals(target)).findFirst()
                .orElseThrow(() -> ApiException.unprocessable("历史版本不存在: " + target));
        // 关键：不覆盖当前版本，而是基于目标版本生成一个新版本，重新走评审 → 发布
        String newVersion = bumpMinor(r.version);
        r.versions = prependVersion(r, newVersion, "基于 " + target + " 回滚生成，待评审", null);
        // 若保留了目标版本参数快照则还原参数（Demo）
        if (r.versionSnapshots != null && r.versionSnapshots.get(target) != null) {
            r.params = new ArrayList<>(r.versionSnapshots.get(target));
        }
        r.version = newVersion;
        r.platformVersion = newVersion;
        r.sourceVersion = target;
        r.statusCode = RuleStatuses.REVIEW;
        r.approver = "待审批";
        r.effectiveAt = "—";
        r.updatedAt = nowDateTime();
        snapshot(r, newVersion);
        repository.save(r);
        publishChanged(r);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("newVersion", newVersion);
        out.put("sourceVersion", target);
        out.put("status", r.getStatus());
        out.put("statusCode", r.statusCode);
        out.put("rule", get(id));
        out.put("versions", r.versions);
        out.put("basedOn", historical);
        return out;
    }

    public synchronized DemoRule disable(String id, OperatorRequest req) {
        DemoRule r = require(id);
        if (!List.of(RuleStatuses.ACTIVE, RuleStatuses.MISMATCH, RuleStatuses.APPROVED).contains(r.statusCode)) {
            throw ApiException.conflict("当前状态不允许停用（当前状态：" + RuleStatuses.label(r.statusCode) + "）");
        }
        r.statusCode = RuleStatuses.DISABLED;
        r.updatedAt = nowDateTime();
        repository.save(r);
        publishChanged(r);
        return get(id);
    }

    /** 模拟 EDGE-03 落后一个版本 → 规则进入版本异常（SIMULATED 演示器）。 */
    public synchronized DemoRule simulateMismatch(String id, OperatorRequest req) {
        DemoRule r = require(id);
        String staleVersion = r.versions.size() > 1 ? r.versions.get(1).version() : prevMinor(r.version);
        List<EdgeNode> nodes = new ArrayList<>();
        for (String node : EDGE_IDS) {
            if ("EDGE-03".equals(node)) {
                nodes.add(new EdgeNode(node, staleVersion, RuleStatuses.EDGE_MISMATCH));
            } else {
                nodes.add(new EdgeNode(node, r.version, RuleStatuses.EDGE_SYNCED));
            }
        }
        r.edgeNodes = nodes;
        r.statusCode = RuleStatuses.MISMATCH;
        r.updatedAt = nowDateTime();
        repository.save(r);
        publisher.publish(LiveEventTypes.RULE_SYNC_CHANGED, syncData(r));
        return get(id);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.module.platform.SysEffectiveConfigClient sysEffectiveConfigClient;

    // ---------- 仿真 / 冲突 ----------

    /** 设备距离规则数值仿真（复用前端 mock 阈值算法，不做真正规则引擎）。 */
    public Map<String, Object> simulate(SimulateRequest req) {
        double distance = req != null && req.distance() != null ? req.distance() : 8.0;
        String weather = req != null && req.weather() != null ? req.weather() : "晴";
        double factor = switch (weather) {
            case "小雨" -> 1.15;
            case "雾天" -> 1.3;
            default -> 1.0;
        };
        double baseWarn = 10.0, baseSevere = 6.0, baseUrgent = 3.0;
        if (sysEffectiveConfigClient != null && sysEffectiveConfigClient.isConfigured()) {
            var ctx = com.bproject.safety.config.ScsCentralScope.current();
            double[] dyn = sysEffectiveConfigClient.collisionDistanceThresholds(ctx == null ? null : ctx.projectId(), ctx == null ? null : ctx.regionId());
            baseWarn = dyn[0]; baseSevere = dyn[1]; baseUrgent = dyn[2];
        }
        double warn = baseWarn * factor;
        double severe = baseSevere * factor;
        double emergency = baseUrgent * factor;
        String level;
        String levelCode;
        List<String> actions;
        if (distance <= emergency) {
            levelCode = com.bproject.safety.module.collision.model.CollisionRiskLevels.URGENT;
            level = "紧急风险";
            actions = List.of("推送紧急防护告警通知（非停机指令）", "等待本地 PLC 本体保护回执", "通知司机", "通知安全员");
        } else if (distance <= severe) {
            levelCode = com.bproject.safety.module.collision.model.CollisionRiskLevels.SEVERE;
            level = "严重风险";
            actions = List.of("减速请求", "通知司机", "通知安全员");
        } else if (distance <= warn) {
            levelCode = com.bproject.safety.module.collision.model.CollisionRiskLevels.WARNING;
            level = "预警风险";
            actions = List.of("通知司机", "现场声光提醒");
        } else {
            levelCode = com.bproject.safety.module.collision.model.CollisionRiskLevels.SAFE;
            level = "安全";
            actions = List.of("保持监测");
        }
        DemoRule matched = req != null && !isBlank(req.ruleId())
                ? repository.findById(req.ruleId()).orElse(null) : null;
        String matchedRule = matched != null ? matched.id + " " + matched.version : "RULE-DEV-003 v2.4";
        String thresholdNote = "晴".equals(weather)
                ? String.format("按%s标准阈值：预警 %.1fm / 严重 %.1fm / 紧急 %.1fm",
                        matched != null ? matched.version : "v2.4", warn, severe, emergency)
                : String.format("%s天气修正 ×%.2f：预警 %.1fm / 严重 %.1fm / 紧急 %.1fm",
                        weather, factor, warn, severe, emergency);
        String escalation;
        if (distance > emergency && distance - emergency < 2) {
            escalation = String.format("距离继续下降至 %.1fm 内，预计升级为紧急风险并推送本体保护联动通知", emergency);
        } else if (com.bproject.safety.module.collision.model.CollisionRiskLevels.SAFE.equals(levelCode)) {
            escalation = "距离继续缩小至预警阈值内将触发预警风险";
        } else {
            escalation = "若相对速度持续增大，升级时间将进一步缩短";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("level", level);
        out.put("levelCode", levelCode);
        out.put("matchedRule", matchedRule);
        out.put("thresholdNote", thresholdNote);
        out.put("actions", actions);
        out.put("escalation", escalation);
        return out;
    }

    /**
     * 冲突检查（Demo 简单判定）：同属“设备安全”、适用区域存在重叠、且同名数值参数（如预警距离）取值不同
     * 即构成冲突；高危规则冲突 severity=high / blocking，不允许前端直接忽略。
     */
    public List<Map<String, Object>> conflictCheck() {
        List<DemoRule> all = repository.findAll();
        List<DemoRule> dev = all.stream().filter(r -> "设备安全".equals(r.category)).toList();
        List<Map<String, Object>> conflicts = new ArrayList<>();
        for (int i = 0; i < dev.size(); i++) {
            for (int j = i + 1; j < dev.size(); j++) {
                DemoRule a = dev.get(i);
                DemoRule b = dev.get(j);
                String overlap = firstOverlapArea(a, b);
                if (overlap == null) {
                    continue;
                }
                String[] pair = findMismatchParam(a, b);
                if (pair == null) {
                    continue;
                }
                boolean high = a.highRisk || b.highRisk;
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("ruleA", a.id);
                c.put("ruleB", b.id);
                c.put("ruleAName", a.name);
                c.put("ruleBName", b.name);
                c.put("area", overlap);
                c.put("deviceKind", "转运车辆");
                c.put("paramLabel", pair[0]);
                c.put("field", pair[0]);
                c.put("valueA", pair[1]);
                c.put("valueB", pair[2]);
                c.put("highRisk", high);
                c.put("blocking", high);
                c.put("severity", high ? "high" : "normal");
                c.put("desc", a.id + " 与 " + b.id + " 在「" + overlap + "」的「" + pair[0]
                        + "」阈值不一致（" + pair[1] + " vs " + pair[2] + "）");
                if (conflictIgnoreStore.isIgnored(String.valueOf(a.id), String.valueOf(b.id), pair[0])) {
                    continue;
                }
                conflicts.add(c);
            }
        }
        return conflicts;
    }

    /** 记录冲突忽略决策（幂等）：conflict-check 从此排除该配对（按字典序归一化规则对）。 */
    public Map<String, Object> ignoreConflict(com.bproject.safety.module.rule.dto.RuleRequests.ConflictIgnoreRequest request) {
        if (request == null || request.ruleA() == null || request.ruleB() == null || request.param() == null
                || request.ruleA().isBlank() || request.ruleB().isBlank() || request.param().isBlank()) {
            throw ApiException.badRequest("忽略冲突必须指定规则对与冲突参数");
        }
        String[] pair = com.bproject.safety.module.rule.repository.RuleConflictIgnoreStore.normalizePair(
                request.ruleA(), request.ruleB());
        get(pair[0]);
        get(pair[1]);
        String param = request.param().trim();
        String operator = request.operator() == null || request.operator().isBlank()
                ? com.bproject.safety.config.ScsRequestActor.displayName().orElse("系统")
                : request.operator().trim();
        boolean inserted = conflictIgnoreStore.ignore(pair[0], pair[1], param, operator);
        return Map.of(
                "ignored", inserted,
                "ruleA", pair[0],
                "ruleB", pair[1],
                "param", param);
    }

    /** 当前租户可见规则集内已忽略的冲突配对（阻断跨租户裸查泄密，且统一字典序输出）。 */
    public List<Map<String, Object>> ignoredConflicts() {
        java.util.Set<String> visibleIds = repository.findAll().stream()
                .filter(r -> r != null && !r.isDeleted && r.id != null)
                .map(r -> r.id)
                .collect(java.util.stream.Collectors.toSet());
        return conflictIgnoreStore.list().stream()
                .filter(ic -> {
                    String[] pair = com.bproject.safety.module.rule.repository.RuleConflictIgnoreStore.normalizePair(
                            ic.ruleA(), ic.ruleB());
                    return visibleIds.contains(pair[0]) && visibleIds.contains(pair[1]);
                })
                .map(ic -> {
                    String[] pair = com.bproject.safety.module.rule.repository.RuleConflictIgnoreStore.normalizePair(
                            ic.ruleA(), ic.ruleB());
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("ruleA", pair[0]);
                    m.put("ruleB", pair[1]);
                    m.put("param", ic.param());
                    m.put("ignoredBy", ic.ignoredBy());
                    m.put("ignoredAt", ic.ignoredAt());
                    return m;
                })
                .toList();
    }

    // ---------- 内部辅助 ----------

    private String[] findMismatchParam(DemoRule a, DemoRule b) {
        for (Param pa : a.params) {
            for (Param pb : b.params) {
                if (pa.label().equals(pb.label()) && !pa.value().equals(pb.value())
                        && pa.label().contains("距离")) {
                    return new String[] {pa.label(), pa.value(), pb.value()};
                }
            }
        }
        return null;
    }

    private String firstOverlapArea(DemoRule a, DemoRule b) {
        if (a.areas.contains("全部区域") || b.areas.contains("全部区域")) {
            return a.areas.contains("全部区域") ? firstArea(b.areas) : firstArea(a.areas);
        }
        return a.areas.stream().filter(b.areas::contains).findFirst().orElse(null);
    }

    private String firstArea(List<String> areas) {
        return areas == null || areas.isEmpty() ? "全部区域" : areas.get(0);
    }

    private DemoRule require(String id) {
        return repository.findById(id).orElseThrow(() -> ApiException.notFound("规则不存在: " + id));
    }

    private void requireStatus(DemoRule r, String expected) {
        if (!expected.equals(r.statusCode)) {
            throw ApiException.conflict("当前状态不允许执行该操作（当前状态：" + RuleStatuses.label(r.statusCode) + "）");
        }
    }

    private void publishChanged(DemoRule r) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ruleId", r.id);
        data.put("version", r.version);
        data.put("status", r.getStatus());
        data.put("statusCode", r.statusCode);
        publisher.publish(LiveEventTypes.RULE_CHANGED, data);
    }

    private Map<String, Object> syncData(DemoRule r) {
        long synced = r.edgeNodes.stream().filter(n -> RuleStatuses.EDGE_SYNCED.equals(n.state())).count();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ruleId", r.id);
        data.put("version", r.version);
        data.put("status", r.getStatus());
        data.put("statusCode", r.statusCode);
        data.put("synced", synced);
        data.put("total", r.edgeNodes.size());
        return data;
    }

    private List<Version> prependVersion(DemoRule r, String version, String note, List<DemoRule.VersionDiff> diffs) {
        List<Version> out = new ArrayList<>();
        out.add(new Version(version, nowDate(), note, shortAuthor(r.owner), "当前", diffs));
        r.versions.forEach(v -> out.add(new Version(v.version(), v.date(), v.note(), v.author(),
                "历史版本", v.diffs())));
        return out;
    }

    private void snapshot(DemoRule r, String version) {
        if (r.versionSnapshots == null) {
            r.versionSnapshots = new LinkedHashMap<>();
        }
        r.versionSnapshots.put(version, new ArrayList<>(r.params));
    }

    private List<EdgeNode> placeholderNodes() {
        return EDGE_IDS.stream().map(n -> new EdgeNode(n, "—", RuleStatuses.EDGE_SYNCED)).toList();
    }

    private List<EdgeNode> syncedNodes(String version) {
        return EDGE_IDS.stream().map(n -> new EdgeNode(n, version, RuleStatuses.EDGE_SYNCED)).toList();
    }

    /** Phase B：编号生成委托 {@link RuleNumberGenerator}，格式 RULE-&lt;域前缀&gt;-NNN 不变。 */
    private String nextRuleId(String category) {
        return numberGenerator.nextRuleNumber(firstNonBlank(category, "人员安全"));
    }

    /** v3.3 → v3.4（minor +1，Demo 语义化简化）。 */
    static String bumpMinor(String version) {
        String[] parts = version.replace("v", "").split("\\.");
        int major = parts.length > 0 ? Integer.parseInt(parts[0]) : 1;
        int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        return "v" + major + "." + (minor + 1);
    }

    private String prevMinor(String version) {
        String[] parts = version.replace("v", "").split("\\.");
        int major = parts.length > 0 ? Integer.parseInt(parts[0]) : 1;
        int minor = Math.max(0, (parts.length > 1 ? Integer.parseInt(parts[1]) : 0) - 1);
        return "v" + major + "." + minor;
    }

    private String shortAuthor(String owner) {
        if (owner == null) {
            return "当前用户";
        }
        return owner.replaceAll("^安全员|^设备管理员|^调度员", "").trim().isEmpty()
                ? owner : owner.replaceAll("^安全员|^设备管理员|^调度员", "").trim();
    }

    private String nowDateTime() {
        return java.time.LocalDateTime.now(clock.withZone(ZONE)).format(DT);
    }

    private String nowDate() {
        return java.time.LocalDate.now(clock.withZone(ZONE)).format(D);
    }

    private static boolean bool(Boolean b) {
        return b != null && b;
    }

    private static String normalize(String s) {
        return s == null || s.isBlank() || "全部".equals(s) ? null : s;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (!isBlank(v)) {
                return v;
            }
        }
        return null;
    }
}
