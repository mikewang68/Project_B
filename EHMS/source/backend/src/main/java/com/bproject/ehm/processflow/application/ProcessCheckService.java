package com.bproject.ehm.processflow.application;

import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.asset.ports.AssetRepository;
import com.bproject.ehm.asset.ports.MeasurementPointRepository;
import com.bproject.ehm.monitoring.domain.model.PointQualitySnapshot;
import com.bproject.ehm.monitoring.domain.model.QualityStatus;
import com.bproject.ehm.monitoring.ports.PointQualityRepository;
import com.bproject.ehm.platform.security.EhmCentralScope;
import com.bproject.ehm.platform.security.ProjectContext;
import com.bproject.ehm.processflow.ports.ProcessCheckRepository;
import com.bproject.ehm.shared.error.DomainConflictException;
import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.bproject.ehm.processflow.application.ProcessCheck.*;
import static com.bproject.ehm.processflow.application.ProcessCheck.Reason.*;

@Service
@Profile("server")
@ConditionalOnProperty(name = "ehm.process-check.enabled", havingValue = "true")
public class ProcessCheckService {
    private static final Pattern REFERENCE = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}._:/-]{0,127}");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{7,79}");
    private static final Set<String> SILO_TYPES = Set.of("SILO", "筒仓", "粉煤灰筒仓", "水泥筒仓", "粉料筒仓");
    private static final int MAX_POINTS = 20;
    private final ObjectMapper json;
    private final ProcessCheckRepository records;
    private final AssetRepository assets;
    private final MeasurementPointRepository points;
    private final PointQualityRepository qualities;
    private final String defaultProject;
    private final Clock clock;

    @Autowired
    public ProcessCheckService(ObjectMapper json, ProcessCheckRepository records, AssetRepository assets,
                               MeasurementPointRepository points, PointQualityRepository qualities,
                               @Value("${ehm.project.default-id:UNASSIGNED}") String defaultProject) {
        this(json, records, assets, points, qualities, defaultProject, Clock.systemUTC());
    }

    ProcessCheckService(ObjectMapper json, ProcessCheckRepository records, AssetRepository assets,
                        MeasurementPointRepository points, PointQualityRepository qualities,
                        String defaultProject, Clock clock) {
        this.json = json;
        this.records = records;
        this.assets = assets;
        this.points = points;
        this.qualities = qualities;
        this.defaultProject = defaultProject;
        this.clock = clock;
    }

    public List<Result> recent(Line line, String taskRef, int limit) {
        selected(false);
        if (line == null || limit < 1 || limit > 100) throw bad("请选择作业线，条数应在 1 至 100 之间");
        return records.recent(prefix(line, reference(taskRef, "任务编号")), limit).stream()
                .map(ProcessCheckRepository.Stored::result).toList();
    }

    @Transactional
    public Result record(Submission value, String actor) {
        ScopeTriple scope = selected(true);
        if (actor == null || actor.isBlank() || actor.length() > 128 || actor.chars().anyMatch(Character::isISOControl))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请重新登录后操作");
        Instant now = clock.instant();
        Submission input = normalize(value, now);
        String key = prefix(input.line(), input.taskRef()) + input.requestId();
        String fingerprint = fingerprint(input, actor);
        var old = records.find(key);
        if (old.isPresent()) {
            if (!old.get().fingerprint().equals(fingerprint))
                throw new DomainConflictException("该任务下的请求号已使用，请使用新请求号");
            return old.get().result(); // preserve the original evidence and timestamps on retries
        }

        EnumSet<Reason> reasons = EnumSet.noneOf(Reason.class);
        List<Evidence> evidence = List.of();
        Status status = Status.PENDING_REVIEW;
        if (input.node() == Node.VEHICLE_EXTERIOR_INSPECTION) {
            switch (input.inspection()) {
                case NO_DEFECT -> status = Status.OBSERVATION_RECORDED;
                case DEFECT -> {
                    status = Status.EXCEPTION_RECORDED;
                    reasons.add(MANUAL_DEFECT_OBSERVED);
                }
                case INCONCLUSIVE -> reasons.add(INCONCLUSIVE_MANUAL_INSPECTION);
            }
        } else {
            Asset asset = assets.findByCode(input.assetCode()).filter(a -> !a.archived())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到当前范围内的活动设备"));
            if (input.node() == Node.SILO_STATE_CHECK &&
                    (asset.type() == null || !SILO_TYPES.contains(asset.type().strip().toUpperCase(Locale.ROOT)))) {
                // Until the unified catalog is frozen, never match a silo by its name or a synthetic code.
                reasons.add(SILO_ASSET_TYPE_UNVERIFIED);
            } else {
                evidence = pointObservations(scope, asset, now, reasons);
            }
            switch (input.node()) {
                case SILO_STATE_CHECK -> reasons.add(WAREHOUSE_FACT_REQUIRED);
                case UNLOADING_EQUIPMENT_CHECK, LOADING_EQUIPMENT_CHECK, SHUTDOWN_RESET_REVIEW, CLOSURE_REVIEW ->
                    reasons.add(FIELD_FEEDBACK_REQUIRED);
                default -> { }
            }
            if (reasons.stream().allMatch(r -> r == SIMULATED_EVIDENCE)) status = Status.OBSERVATION_RECORDED;
        }
        reasons.add(EXTERNAL_TASK_NOT_VERIFIED);
        Result result = new Result(key, scope.projectId(), scope.regionId(), input.requestId(), input.line(),
                input.node(), input.taskRef(), input.assetCode(), input.vehicleRef(), status, List.copyOf(reasons),
                evidence, input.inspection(), input.observedAt(), input.note(), now, actor, true);
        records.append(key, new ProcessCheckRepository.Stored(fingerprint, result, 1));
        return result;
    }

    private List<Evidence> pointObservations(ScopeTriple scope, Asset asset, Instant now, EnumSet<Reason> reasons) {
        // The lookup uses the server's scoped point repository, never a reading or state supplied in the HTTP request.
        // Existing point codes are fetched first because display paging can include independently disabled points.
        var configured = points.findEnabledCodesByAssetCode(asset.code()).stream().distinct().sorted().toList();
        if (configured.isEmpty()) {
            reasons.add(NO_ENABLED_POINTS);
            return List.of();
        }
        if (configured.size() > MAX_POINTS) reasons.add(EVIDENCE_LIMIT_EXCEEDED);
        var selection = configured.stream().limit(MAX_POINTS).toList();
        var definitions = points.findActiveByCodes(selection).stream()
                .filter(p -> p.enabled() && !p.archived() && p.assetCode().equals(asset.code()))
                .collect(Collectors.toMap(MeasurementPoint::code, Function.identity()));
        Map<String,List<PointQualitySnapshot>> snapshots = qualities.findByPointCodes(selection).stream()
                .collect(Collectors.groupingBy(PointQualitySnapshot::pointCode));
        List<Evidence> evidence = new ArrayList<>();
        for (String code : selection) {
            MeasurementPoint point = definitions.get(code);
            var rows = snapshots.getOrDefault(code, List.of());
            if (point == null || rows.size() > 1) {
                reasons.add(CONFLICTING_SOURCE_DATA);
                continue;
            }
            PointQualitySnapshot source = rows.isEmpty() ? null : rows.get(0);
            boolean simulated = scope.regionId().equals("EHMS_DEMO") ||
                    (asset.code() + " " + asset.type() + " " + point.sourceProtocol())
                            .toUpperCase(Locale.ROOT).matches(".*(SAMPLE|MQ-SIM|_SIM|SIMULAT|模拟).*");
            if (simulated) reasons.add(SIMULATED_EVIDENCE);
            String provenance = simulated ? "SIMULATED" : "ORIGIN_NOT_VERIFIED";
            Instant sourceAt = source == null ? null : source.sourceTimestamp();
            Instant receivedAt = source == null ? null : source.receivedAt();
            Instant validUntil = sourceAt == null ? null : sourceAt.plusSeconds(Math.max(30L, point.sampleIntervalSeconds() * 5L));
            String quality;
            if (source != null && !asset.code().equals(source.assetCode())) {
                // Do not serialize timestamps or values from a conflicting asset.
                reasons.add(CONFLICTING_SOURCE_DATA);
                evidence.add(new Evidence(point.code(), point.componentCode(), point.metric(), point.unit(),
                        null, "CONFLICT", "EHMS_POINT_QUALITY", null, null, null, provenance));
                continue;
            } else if (sourceAt == null || receivedAt == null || source.status() == null) {
                quality = "MISSING"; reasons.add(MISSING_SOURCE_DATA);
            } else if (sourceAt.isAfter(now) || receivedAt.isAfter(now)) {
                quality = "INVALID"; reasons.add(INVALID_SOURCE_DATA);
            } else if (now.isAfter(validUntil)) {
                quality = "STALE"; reasons.add(STALE_SOURCE_DATA);
            } else if (source.status() != QualityStatus.GOOD) {
                quality = source.status().name(); reasons.add(QUALITY_NOT_GOOD);
            } else {
                var refreshed = source.recheck(true, point.sampleIntervalSeconds(),
                        point.lowerLimit(), point.upperLimit(), now);
                quality = refreshed.status().name();
                if (refreshed.status() != QualityStatus.GOOD) reasons.add(QUALITY_NOT_GOOD);
            }
            evidence.add(new Evidence(point.code(), point.componentCode(), point.metric(), point.unit(),
                    "GOOD".equals(quality) ? source.value() : null, quality, "EHMS_POINT_QUALITY",
                    sourceAt, receivedAt, validUntil, provenance));
        }
        return List.copyOf(evidence);
    }

    private ScopeTriple selected(boolean write) {
        String project = ProjectContext.require(defaultProject);
        var context = EhmCentralScope.current();
        if (context == null) return EhmCentralScope.writeTuple(project); // existing local-account scope
        if (context.scopeMode() != ScopeSql.Mode.SCOPED || context.activeScope().size() != 1)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请选择一个获批区域后查看或登记工艺记录");
        ScopeTriple tuple = context.activeScope().get(0);
        if (!tuple.projectId().equals(project) || !tuple.subsystemCode().equals("EHMS") || (write && context.readOnly()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前范围不能访问工艺记录");
        return tuple;
    }

    private Submission normalize(Submission value, Instant now) {
        if (value == null || value.requestId() == null || !REQUEST_ID.matcher(value.requestId()).matches()
                || value.line() == null || value.node() == null || !value.node().belongsTo(value.line()))
            throw bad("请求号无效，或核查节点不属于选定作业线");
        String task = reference(value.taskRef(), "任务编号");
        String note = value.note() == null ? "" : value.note().strip();
        if (note.length() > 400 || note.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t'))
            throw bad("备注不能超过 400 字或包含非法控制字符");
        if (value.node() == Node.VEHICLE_EXTERIOR_INSPECTION) {
            if (present(value.assetCode()) || value.inspection() == null || value.observedAt() == null
                    || value.observedAt().isAfter(now) || note.isBlank())
                throw bad("车体检查应填写检查结论、已发生的检查时间和检查记录，不能选择设备");
            return new Submission(value.requestId(), value.line(), value.node(), task, null,
                    reference(value.vehicleRef(), "车体编号"), value.inspection(), value.observedAt(), note);
        }
        if (present(value.vehicleRef()) || value.inspection() != null || value.observedAt() != null)
            throw bad("设备状态记录不得携带车体检查字段");
        return new Submission(value.requestId(), value.line(), value.node(), task,
                Asset.normalizeCode(reference(value.assetCode(), "设备编码")), null, null, null, note);
    }

    private static boolean present(String value) { return value != null && !value.isBlank(); }
    private static String reference(String value, String label) {
        String trimmed = value == null ? "" : value.strip();
        if (!REFERENCE.matcher(trimmed).matches()) throw bad(label + "格式无效或超过 128 字");
        return trimmed;
    }
    private String fingerprint(Submission input, String actor) {
        try {
            return sha(json.writeValueAsBytes(List.of(actor, input)));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("工艺核查请求无法编码", ex);
        }
    }
    private static String prefix(Line line, String taskRef) {
        return line.name() + ":" + sha(taskRef.getBytes(StandardCharsets.UTF_8)) + ":";
    }
    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
