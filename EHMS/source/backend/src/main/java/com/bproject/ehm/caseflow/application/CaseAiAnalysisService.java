package com.bproject.ehm.caseflow.application;

import com.bproject.ehm.alarm.ports.AlarmRepository;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.asset.ports.MeasurementPointRepository;
import com.bproject.ehm.assistant.ports.AssistantModelPort;
import com.bproject.ehm.caseflow.domain.model.CaseStatus;
import com.bproject.ehm.caseflow.ports.MaintenanceCaseRepository;
import com.bproject.ehm.platform.security.EhmCentralScope;
import com.bproject.ehm.platform.security.ProjectContext;
import com.bproject.ehm.shared.error.DomainConflictException;
import com.bproject.ehm.shared.error.ResourceNotFoundException;
import com.bproject.ehm.shared.error.ValidationException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Semaphore;

/**
 * Optional, bounded inference on scoped immutable evidence. Neither model output nor a failed
 * attempt updates the case, opens a work order or provides an operational decision.
 */
@Service
@Profile("server")
public class CaseAiAnalysisService {
    private static final int MAX_WINDOWS = 4, MAX_ROWS = 2000, MIN_GOOD = 3;
    private static final Duration MAX_WINDOW = Duration.ofHours(24);
    private static final Duration MAX_EVENT_DISTANCE = Duration.ofHours(48);
    private static final Duration MODEL_BUDGET = Duration.ofSeconds(15);
    private static final Set<String> MODEL_IDS = Set.of("lab-qwen", "deepseek");
    private static final Set<String> UNITS = Set.of("A","mA","V","kV","Hz","W","kW","°C","℃","C",
            "mm/s","mm/s RMS","m/s²","m/s2","r/min","rpm","Pa","kPa","MPa","bar","%","kg","t",
            "t/h","kg/s","mm","m","m³/h","m3/h","m³/min","°","dB","dB(A)","s","h");
    private static final Set<String> CONDITIONS = Set.of("UNKNOWN", "STOPPED", "IDLE", "LOADED", "MAINTENANCE");
    private static final Map<String, String> CHECKS = Map.of(
            "CHECK_QUALITY", "核对被引用测点的校准、采集质量和时间戳，先排除测量问题。",
            "COMPARE_SAME_CONDITION", "调取同设备同工况的历史窗口，对比异常前后走势。",
            "CHECK_CORRELATED_POINT", "核对同一部件的伴随测点和同工况基线，验证是否共同变化。",
            "CHECK_EVENT_HISTORY", "人工对照故障时窗内的告警、点检与维护记录。",
            "REQUEST_INSPECTION", "提交授权维保人员按现场规程检查并补记证据；不以本结果下令。",
            "CHECK_LIMIT_VERSION", "人工核对该时段实际适用的阈值版本和厂家资料。");
    private static final Map<String, String> GAPS = Map.of(
            "BASELINE", "缺少已确认的同工况基线。",
            "CONDITION", "工况还需当班人员核对。",
            "POINTS", "需补采相关测点或更完整的历史窗口。",
            "INSPECTION", "需要人工点检或维保记录佐证。",
            "LIMITS", "需要核对该时段的有效阈值或厂家资料。");
    private static final String SYSTEM = """
            你是设备诊断辅助工具，输入是经范围校验的历史测点统计，不是现场实时控制信号。
            仅输出 JSON 对象，格式为：
            {"candidates":[{"cause":"中文候选原因短语","reasoning":"用输入解释为何支持或反对，并说明局限","support":["E1"],"contradict":[],"checks":["CHECK_QUALITY"]}],"missing":["BASELINE"]}
            最多三个候选；每个至少一项真实支持证据，反对证据可为空，证据编号只能来自输入，不能同为支持和反对。
            检查项只能选 CHECK_QUALITY, COMPARE_SAME_CONDITION, CHECK_CORRELATED_POINT, CHECK_EVENT_HISTORY,
            REQUEST_INSPECTION, CHECK_LIMIT_VERSION；缺项只能选 BASELINE, CONDITION, POINTS, INSPECTION, LIMITS。
            cause 只写可能解释，不写操作命令、确定性结论、概率、许可、复位或停复机指令。
            仅基于给定样本；未知工况、历史回查、模拟、缺样及截断须保留不确定性。
            证据不足就给出空 candidates 和需要补齐的 missing，不编造实测、故障根因或阈值。
            """;

    private final MaintenanceCaseRepository cases;
    private final AlarmRepository alarms;
    private final CaseEvidenceService evidence;
    private final MeasurementPointRepository points;
    private final AssistantModelPort models;
    private final ObjectMapper json;
    private final boolean enabled, allowRealEvidence;
    private final String modelId, defaultProject;
    private final Semaphore capacity = new Semaphore(2);

    public CaseAiAnalysisService(MaintenanceCaseRepository cases, AlarmRepository alarms,
                                 CaseEvidenceService evidence, MeasurementPointRepository points,
                                 AssistantModelPort models, ObjectMapper json,
                                 @Value("${ehm.case-ai.enabled:false}") boolean enabled,
                                 @Value("${ehm.case-ai.allow-real-evidence:false}") boolean allowRealEvidence,
                                 @Value("${ehm.case-ai.model-id:lab-qwen}") String modelId,
                                 @Value("${ehm.project.default-id:UNASSIGNED}") String defaultProject) {
        this.cases = cases;
        this.alarms = alarms;
        this.evidence = evidence;
        this.points = points;
        this.models = models;
        this.json = json;
        this.enabled = enabled;
        this.allowRealEvidence = allowRealEvidence;
        this.modelId = modelId;
        this.defaultProject = defaultProject;
    }

    public record Request(List<String> evidenceIds, String operatingCondition) {}
    public record Evidence(String evidenceId, String pointCode, String componentCode, Instant from, Instant to,
                           String sha256, int usableSampleCount, int returnedRows, boolean possiblyTruncated,
                           Boolean simulated) {}
    public record Candidate(String cause, String reasoning, List<String> supportingEvidenceIds,
                            List<String> contradictingEvidenceIds, List<String> suggestedChecks) {}
    public record Analysis(String status, String reasonCode, String message, String modelId, boolean reviewRequired,
                           Boolean simulated, List<Evidence> evidence, List<Candidate> candidates,
                           List<String> missingData) {}
    private record Fact(Evidence evidence, String unit, String metricType, Instant firstAt, Instant lastAt,
                        double first, double last, double min, double max, double mean) {}
    private record Sample(double value) {}

    public Analysis analyze(String alarmNo, Request request) {
        EhmCentralScope.writeTuple(ProjectContext.require(defaultProject));
        var current = cases.findByAlarmNo(alarmNo)
                .orElseThrow(() -> new ResourceNotFoundException("请先建立告警证据档案"));
        if (current.status() == CaseStatus.CLOSED) throw new DomainConflictException("闭环档案已关闭，不能生成新的诊断建议");
        var ids = evidenceIds(request.evidenceIds());
        var condition = request.operatingCondition() == null || request.operatingCondition().isBlank()
                ? "UNKNOWN" : request.operatingCondition().trim().toUpperCase(Locale.ROOT);
        if (!CONDITIONS.contains(condition)) throw new ValidationException("工况须从已定义选项中选择");
        var links = new HashSet<String>();
        current.evidence().forEach(item -> {
            if ("HISTORY_WINDOW".equals(item.type())) links.add(item.sourceRef());
        });
        if (!links.containsAll(ids)) throw new ValidationException("只能选择当前告警档案的已固化证据");
        if (!enabled) return manual("FEATURE_DISABLED", "AI 诊断未启用；仍可核对规则结果并填写人工诊断。", List.of(), null);
        if (ids.isEmpty()) return manual("NO_EVIDENCE", "请先固化并选择该告警的测点历史证据；无证据不生成候选原因。", List.of(), null);
        var alarm = alarms.findByAlarmNo(alarmNo)
                .orElseThrow(() -> new ResourceNotFoundException("当前区域没有该告警"));
        var anchor = alarm.occurredAt();
        if (anchor == null || !current.deviceCode().equals(alarm.deviceCode()))
            return manual("UNVERIFIED_ALARM_CONTEXT", "无法核对告警对象或源时刻，请人工核实。", List.of(), null);
        if ("DATA_QUALITY".equals(AlarmRepository.categoryOf(alarm)))
            return manual("DATA_QUALITY_EVENT", "这是采集质量告警，不能据此推断设备故障；请先核对采集链路与时钟。", List.of(), null);

        var used = new ArrayList<Evidence>();
        var facts = new ArrayList<Fact>();
        for (String id : ids) {
            var window = evidence.get(id);
            if (!id.equals(window.evidenceId()) || !current.alarmNo().equals(window.alarmNo())
                    || !current.deviceCode().equals(window.deviceCode()))
                throw new ValidationException("所选证据与当前告警或设备不一致");
            var point = points.findByCode(window.pointCode()).orElse(null);
            if (point == null || !current.deviceCode().equals(point.assetCode()))
                return manual("UNVERIFIED_POINT", "无法核对证据的设备、部件和测点绑定，请人工核实。", used, null);
            var fact = summarize(window, point, anchor);
            if (fact == null)
                return manual("INVALID_OR_MIXED_EVIDENCE", "证据完整性、时窗、单位或数据来源不满足分析条件，请重新核对。", used, null);
            used.add(fact.evidence());
            if (fact.evidence().usableSampleCount() < MIN_GOOD)
                return manual("INSUFFICIENT_GOOD_SAMPLES", "每份证据至少需要 3 个时间不同、可信的数值样本。请补采或换用证据。", used, null);
            facts.add(fact);
        }
        boolean simulated = Boolean.TRUE.equals(facts.get(0).evidence().simulated());
        if (facts.stream().anyMatch(f -> Boolean.TRUE.equals(f.evidence().simulated()) != simulated))
            return manual("MIXED_EVIDENCE", "虚拟数据和现场数据不能混合分析，请分别选择证据。", used, null);
        if (!simulated && !allowRealEvidence)
            return manual("FIELD_EVIDENCE_NOT_APPROVED", "尚未授权将现场证据的脱敏统计用于模型分析；请继续人工诊断。", used, false);
        if (!MODEL_IDS.contains(modelId))
            return manual("MODEL_NOT_CONFIGURED", "诊断模型未配置为已登记的模型标识；请继续人工诊断。", used, simulated);
        var aliases = new LinkedHashMap<String, Fact>();
        for (var fact : facts) aliases.put("E" + (aliases.size() + 1), fact);
        if (!capacity.tryAcquire())
            return manual("MODEL_BUSY", "当前已有诊断任务在运行，请稍后再试或继续人工诊断。", used, simulated);
        try {
            var model = models.select(modelId);
            var modelStatus = model.status();
            if (!modelStatus.ready() || !"anonymized".equals(modelStatus.dataPolicy()))
                return manual("MODEL_NOT_CONFIGURED", "诊断模型未就绪或未批准脱敏数据使用；请继续人工诊断。", used, simulated);
            AssistantModelPort.Completion response = model.complete(messages(aliases, condition, simulated, anchor),
                    List.of(), MODEL_BUDGET);
            return parse(response, aliases, used, simulated);
        } catch (AssistantModelPort.ProviderException unavailable) {
            return manual("TIMEOUT".equals(unavailable.code()) ? "MODEL_TIMEOUT" : "MODEL_UNAVAILABLE",
                    "诊断模型未返回可用结果；继续使用原有规则与人工诊断。", used, simulated);
        } catch (RuntimeException unavailable) {
            return manual("MODEL_UNAVAILABLE", "诊断模型不可用；继续使用原有规则与人工诊断。", used, simulated);
        } finally {
            capacity.release();
        }
    }

    private static List<String> evidenceIds(List<String> ids) {
        if (ids == null) return List.of();
        if (ids.size() > MAX_WINDOWS) throw new ValidationException("单次最多选择 4 份历史证据");
        var selected = new LinkedHashSet<String>();
        for (String id : ids) {
            if (id == null || !id.matches("EV-[A-Za-z0-9_-]{1,120}") || !selected.add(id))
                throw new ValidationException("证据编号无效或重复");
        }
        return List.copyOf(selected);
    }

    private Fact summarize(CaseEvidenceService.Window w, MeasurementPoint point, Instant anchor) {
        var from = w.from();
        var to = w.to();
        if (from == null || to == null || w.capturedAt() == null || !from.isBefore(to)
                || Duration.between(from, to).compareTo(MAX_WINDOW) > 0
                || Duration.between(from, anchor).abs().compareTo(MAX_EVENT_DISTANCE) > 0
                || Duration.between(to, anchor).abs().compareTo(MAX_EVENT_DISTANCE) > 0
                || !point.code().equals(w.pointCode()) || point.componentCode() == null || point.componentCode().isBlank()
                || point.updatedAt() == null || point.updatedAt().isAfter(w.capturedAt())
                || point.unit() == null || !UNITS.contains(point.unit())
                || w.observations() == null || !w.observations().isArray()
                || w.returnedRows() != w.observations().size() || w.returnedRows() > MAX_ROWS
                || !matchesHash(w.observations(), w.sha256())) return null;
        var accepted = new TreeMap<Instant, Sample>();
        var provenance = new HashSet<Boolean>();
        boolean publicSim = w.pointCode().startsWith("MQ-SIM-");
        boolean labeledSim = publicSim || w.pointCode().startsWith("SAMPLE-LIVE-") || w.deviceCode().startsWith("SAMPLE-LIVE-");
        for (JsonNode row : w.observations()) {
            if (!w.deviceCode().equals(row.path("assetCode").asText())
                    || !w.pointCode().equals(row.path("pointCode").asText())) return null;
            JsonNode marker = row.path("simulated");
            if (!marker.isBoolean() || (labeledSim && !marker.booleanValue())) return null;
            provenance.add(marker.booleanValue());
            JsonNode v = publicSim ? row.path("rawPoint") : row;
            if (!"GOOD".equals(v.path("quality").asText())) continue;
            Instant at = instant(row.path("sourceTimestamp"));
            JsonNode number = v.path("value");
            if (at == null || at.isBefore(from) || at.isAfter(to) || at.isAfter(w.capturedAt())
                    || !point.unit().equals(v.path("unit").asText())
                    || !number.isNumber() || !Double.isFinite(number.doubleValue())) continue;
            var sample = new Sample(number.doubleValue());
            var previous = accepted.putIfAbsent(at, sample);
            if (previous != null && Double.compare(previous.value(), sample.value()) != 0) return null;
        }
        if (provenance.size() > 1) return null;
        Boolean simulated = provenance.isEmpty() ? null : provenance.iterator().next();
        var view = new Evidence(w.evidenceId(), w.pointCode(), point.componentCode(), from, to, w.sha256(),
                accepted.size(), w.returnedRows(), w.possiblyTruncated(), simulated);
        if (accepted.isEmpty()) return new Fact(view, point.unit(), metric(point), from, to, 0, 0, 0, 0, 0);
        double min = accepted.values().stream().mapToDouble(Sample::value).min().orElseThrow();
        double max = accepted.values().stream().mapToDouble(Sample::value).max().orElseThrow();
        var summed = accepted.values().stream().map(s -> BigDecimal.valueOf(s.value())).reduce(BigDecimal.ZERO, BigDecimal::add);
        double average = summed.divide(BigDecimal.valueOf(accepted.size()), java.math.MathContext.DECIMAL64).doubleValue();
        if (!Double.isFinite(average)) return null;
        return new Fact(view, point.unit(), metric(point), accepted.firstKey(), accepted.lastKey(),
                accepted.firstEntry().getValue().value(), accepted.lastEntry().getValue().value(), min, max, average);
    }

    private boolean matchesHash(JsonNode observations, String expected) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(json.writeValueAsBytes(observations))).equals(expected);
        } catch (Exception invalid) {
            return false;
        }
    }

    private static Instant instant(JsonNode value) {
        try {
            if (value.isTextual()) return Instant.parse(value.asText());
            if (value.isNumber()) {
                BigDecimal epoch = value.decimalValue();
                long whole = epoch.toBigInteger().longValueExact();
                return Instant.ofEpochSecond(whole, epoch.subtract(BigDecimal.valueOf(whole))
                        .movePointRight(9).longValue());
            }
        } catch (RuntimeException ignored) { /* unknown timestamps never become observation evidence */ }
        return null;
    }

    private static String metric(MeasurementPoint p) {
        return switch (p.unit()) {
            case "°C", "℃", "C" -> "TEMPERATURE";
            case "mm/s", "mm/s RMS", "m/s²", "m/s2" -> "VIBRATION";
            case "A", "mA" -> "CURRENT";
            case "V", "kV" -> "VOLTAGE";
            case "Pa", "kPa", "MPa", "bar" -> "PRESSURE";
            case "r/min", "rpm" -> "ROTATION_SPEED";
            case "kg", "t" -> "MASS";
            default -> "OTHER";
        };
    }

    private List<Map<String, Object>> messages(Map<String, Fact> aliases, String condition, boolean simulated, Instant alarmAt) {
        var componentAliases = new LinkedHashMap<String, String>();
        Map<String, Object> facts = new LinkedHashMap<>();
        aliases.forEach((alias, fact) -> {
            var e = fact.evidence();
            var componentAlias = componentAliases.computeIfAbsent(e.componentCode(), key -> "C" + (componentAliases.size() + 1));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("component", componentAlias);
            entry.put("metric", fact.metricType());
            entry.put("unit", fact.unit());
            entry.put("goodCount", e.usableSampleCount());
            entry.put("retainedRows", e.returnedRows());
            entry.put("possiblyTruncated", e.possiblyTruncated());
            entry.put("firstOffsetSeconds", Duration.between(alarmAt, fact.firstAt()).toSeconds());
            entry.put("lastOffsetSeconds", Duration.between(alarmAt, fact.lastAt()).toSeconds());
            entry.put("first", fact.first());
            entry.put("last", fact.last());
            entry.put("min", fact.min());
            entry.put("max", fact.max());
            entry.put("mean", fact.mean());
            facts.put(alias, entry);
        });
        try {
            String body = json.writeValueAsString(Map.of("operatingCondition", condition, "simulated", simulated,
                    "evidenceSemantics", "HISTORICAL_CAPTURE_RELATIVE_TO_ALARM", "evidence", facts));
            return List.of(Map.of("role", "system", "content", SYSTEM), Map.of("role", "user", "content", body));
        } catch (Exception invalid) {
            throw new IllegalStateException("CASE_AI_EVIDENCE_ENCODING_FAILED");
        }
    }

    private Analysis parse(AssistantModelPort.Completion response, Map<String, Fact> aliases,
                           List<Evidence> used, boolean simulated) {
        try {
            if (response == null || response.content() == null || response.content().length() > 5000
                    || (response.toolCalls() != null && !response.toolCalls().isEmpty())) throw new IllegalArgumentException();
            JsonNode body = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(response.content());
            requireFields(body, Set.of("candidates", "missing"));
            var entries = body.get("candidates");
            if (!entries.isArray() || entries.size() > 3) throw new IllegalArgumentException();
            var gaps = values(body.get("missing"), GAPS, 4);
            var candidateList = new ArrayList<Candidate>();
            var aliasIds = new LinkedHashMap<String, String>();
            aliases.forEach((alias, fact) -> aliasIds.put(alias, fact.evidence().evidenceId()));
            for (JsonNode item : entries) {
                requireFields(item, Set.of("cause", "reasoning", "support", "contradict", "checks"));
                var supports = values(item.get("support"), aliasIds, MAX_WINDOWS);
                var contradicts = values(item.get("contradict"), aliasIds, MAX_WINDOWS);
                var checks = values(item.get("checks"), CHECKS, 3);
                if (supports.isEmpty() || checks.isEmpty() || contradicts.stream().anyMatch(supports::contains))
                    throw new IllegalArgumentException();
                candidateList.add(new Candidate(text(item.get("cause"), 100), text(item.get("reasoning"), 160),
                        supports, contradicts, checks));
            }
            if (candidateList.isEmpty()) return new Analysis("RULES_MANUAL", "MODEL_NEEDS_MORE_EVIDENCE",
                    "模型未提出有证据支撑的候选原因；请补采后继续人工核实。", modelId, true, simulated,
                    List.copyOf(used), List.of(), gaps);
            return new Analysis("MODEL_CANDIDATES", "REVIEW_REQUIRED",
                    "以下是待人工核实的候选，不是根因判定、维修结论或作业许可。", modelId, true, simulated,
                    List.copyOf(used), List.copyOf(candidateList), gaps);
        } catch (Exception invalid) {
            return manual("MODEL_INVALID_OUTPUT", "模型输出格式或证据引用未通过校验，已丢弃；请继续人工诊断。", used, simulated);
        }
    }

    private static void requireFields(JsonNode node, Set<String> fields) {
        if (node == null || !node.isObject() || node.size() != fields.size() || fields.stream().anyMatch(f -> !node.has(f)))
            throw new IllegalArgumentException();
    }

    private static List<String> values(JsonNode node, Map<String, String> allow, int max) {
        if (!node.isArray() || node.size() > max) throw new IllegalArgumentException();
        var selected = new LinkedHashSet<String>();
        for (JsonNode key : node) {
            if (!key.isTextual() || !allow.containsKey(key.asText()) || !selected.add(allow.get(key.asText())))
                throw new IllegalArgumentException();
        }
        return List.copyOf(selected);
    }

    private static String text(JsonNode value, int maxLength) {
        if (!value.isTextual() || value.asText().isBlank() || value.asText().length() > maxLength
                || value.asText().matches("(?s).*[\\p{Cntrl}<>].*")) throw new IllegalArgumentException();
        return value.asText().trim();
    }

    private Analysis manual(String code, String message, List<Evidence> used, Boolean simulated) {
        return new Analysis("RULES_MANUAL", code, message, MODEL_IDS.contains(modelId) ? modelId : null, true, simulated,
                List.copyOf(used), List.of(), List.of());
    }
}
