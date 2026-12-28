package com.bproject.safety.module.dts;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.module.ai.model.CameraInfo;
import com.bproject.safety.module.ai.service.AiEventService;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.DeviceCodeNormalizer;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.model.TaskIdResolver;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.service.CollisionService;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.service.FenceService;
import com.bproject.safety.module.platform.AlertLevelCompat;
import com.bproject.safety.module.platform.SysEffectiveConfigClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * S4-SCS 面向 S5-DTS 的生产/服务端只读聚合视图（SYS-I-13 / SYS-I-14）。
 *
 * <p>在非 {@code psms-simulation} profile（包括线上 {@code server} profile）下生效，
 * 与仿真专用的 {@code PilotDtsView} 互不冲突：
 * <ul>
 *   <li>读取经 {@link ScsCentralScope} 区域隔离过滤后的真实业务仓储数据（告警、围栏、摄像头、防撞对）；</li>
 *   <li>兼容 snake_case 与 camelCase 参数，放开 {@code site_id}（兼容 {@code SITE-ZSB-01} 与 {@code SITE-01..03}），
 *       并将 {@code coordinate_version} 设为可选（默认 {@code CAD-ZSB-V1.1}）；</li>
 *   <li>{@code detail_deep_link} 固定基于配置主域（默认 {@code https://scs.bpoc.internal}）生成，
 *       不携带任何令牌参数、不硬编码 {@code 127.0.0.1}；</li>
 *   <li>非沈铁基线区域（如 {@code XIZANG_TIE} / {@code WUHAN_TIE}）严格隔离，不混入沈铁 CAD 锚点。</li>
 * </ul>
 */
@RestController
@Profile("!psms-simulation")
@RequestMapping("/api/v1/safety/dts")
public class ServerDtsViewController {

    private static final String SHEN_TIE_PROJECT = "PROJECT_B";
    private static final String SHEN_TIE_REGION = "SHEN_TIE";
    private static final DateTimeFormatter ISO_TIME = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final AlertRepository alertRepository;
    private final FenceService fenceService;
    private final AiEventService aiEventService;
    private final CollisionService collisionService;
    private final ObjectMapper mapper;
    private final URI webOrigin;
    private final String coordinateVersion;
    private final String defaultProjectId;
    private final String defaultRegionId;
    private final JsonNode cadAnchors;
    private final JsonNode cadPairs;
    private final JsonNode cadDevices;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SysEffectiveConfigClient sysEffectiveConfigClient;

    public ServerDtsViewController(
            AlertRepository alertRepository,
            FenceService fenceService,
            AiEventService aiEventService,
            CollisionService collisionService,
            ObjectMapper mapper,
            @Value("${app.dts-integration.web-origin:https://scs.bpoc.internal}") URI webOrigin,
            @Value("${app.dts-integration.coordinate-version:CAD-ZSB-V1.1}") String coordinateVersion,
            @Value("${app.dts-integration.default-project-id:PROJECT_B}") String defaultProjectId,
            @Value("${app.dts-integration.default-region-id:SHEN_TIE}") String defaultRegionId) throws IOException {
        this.alertRepository = alertRepository;
        this.fenceService = fenceService;
        this.aiEventService = aiEventService;
        this.collisionService = collisionService;
        this.mapper = mapper;
        this.webOrigin = webOrigin;
        this.coordinateVersion = (coordinateVersion == null || coordinateVersion.isBlank())
                ? "CAD-ZSB-V1.1"
                : coordinateVersion.trim();
        this.defaultProjectId = (defaultProjectId == null || defaultProjectId.isBlank())
                ? SHEN_TIE_PROJECT
                : defaultProjectId.trim();
        this.defaultRegionId = (defaultRegionId == null || defaultRegionId.isBlank())
                ? SHEN_TIE_REGION
                : defaultRegionId.trim();
        try (var input = new ClassPathResource("db/interlock/" + this.coordinateVersion + ".json").getInputStream()) {
            this.cadAnchors = mapper.readTree(input);
        }
        JsonNode equipment = this.cadAnchors.path("pilot_stage1_equipment_and_interlocks");
        this.cadDevices = equipment.path("devices");
        this.cadPairs = equipment.path("anti_collision_pairs");
    }

    @GetMapping("/alerts")
    public ObjectNode alerts(
            @RequestParam(value = "project_id", required = false) String projectSnake,
            @RequestParam(value = "projectId", required = false) String projectCamel,
            @RequestParam(value = "region_id", required = false) String regionSnake,
            @RequestParam(value = "regionId", required = false) String regionCamel,
            @RequestParam(value = "site_id", required = false) String siteSnake,
            @RequestParam(value = "siteId", required = false) String siteCamel,
            @RequestParam(value = "coordinate_version", required = false) String coordSnake,
            @RequestParam(value = "coordinateVersion", required = false) String coordCamel) {
        ResolvedScope scope = resolveScope(projectSnake, projectCamel, regionSnake, regionCamel,
                siteSnake, siteCamel, coordSnake, coordCamel);
        boolean shenTie = isShenTieBaseline(scope);
        String dtsPushMinLevel = sysEffectiveConfigClient != null
                ? sysEffectiveConfigClient.dtsPushMinLevel(scope.projectId(), scope.regionId())
                : SysEffectiveConfigClient.DEFAULT_DTS_PUSH_MIN_LEVEL;

        ArrayNode events = mapper.createArrayNode();
        for (DemoAlert alert : alertRepository.findRecent(500)) {
            events.add(toDtsAlert(alert, scope, shenTie, dtsPushMinLevel));
        }
        ObjectNode result = envelope(scope);
        result.set("alerts", events);
        // 兼容 DTS 通用列表解包器（_extract_list 优先读 items/list）
        result.set("items", events.deepCopy());
        return result;
    }

    @GetMapping("/overlay")
    public ObjectNode overlay(
            @RequestParam(value = "project_id", required = false) String projectSnake,
            @RequestParam(value = "projectId", required = false) String projectCamel,
            @RequestParam(value = "region_id", required = false) String regionSnake,
            @RequestParam(value = "regionId", required = false) String regionCamel,
            @RequestParam(value = "site_id", required = false) String siteSnake,
            @RequestParam(value = "siteId", required = false) String siteCamel,
            @RequestParam(value = "coordinate_version", required = false) String coordSnake,
            @RequestParam(value = "coordinateVersion", required = false) String coordCamel) {
        ResolvedScope scope = resolveScope(projectSnake, projectCamel, regionSnake, regionCamel,
                siteSnake, siteCamel, coordSnake, coordCamel);
        boolean shenTie = isShenTieBaseline(scope);

        List<DemoFence> liveFences = fenceService.list(null, null, null);
        List<CameraInfo> liveCameras = aiEventService.cameras();
        List<DemoAlert> liveAlerts = alertRepository.findOpenAlerts(2000);
        List<DemoCollisionDevice> liveDevices = collisionService.devices(null);

        ObjectNode result = envelope(scope);
        result.set("fences", buildOverlayFences(liveFences, liveAlerts, shenTie));
        result.set("cameras", buildOverlayCameras(liveCameras, shenTie));
        ArrayNode pairs = buildOverlayPairs(liveDevices, liveAlerts, scope, shenTie);
        result.set("anti_collision_pairs", pairs);
        // 兼容 DTS 现有 overlay 解包键（interlocks / anti_collision_pairs）
        result.set("interlocks", pairs.deepCopy());
        return result;
    }

    private ObjectNode toDtsAlert(DemoAlert alert, ResolvedScope scope, boolean shenTie, String dtsPushMinLevel) {
        String eventType = switch (alert.decisionSourceType == null ? "" : alert.decisionSourceType) {
            case DecisionSources.FENCE -> "FENCE_TRIGGERED";
            case DecisionSources.COLLISION -> "ANTI_COLLISION_LEVEL_CHANGED";
            case DecisionSources.AI_MODEL -> "AI_VIOLATION";
            default -> "AI违规".equals(alert.source) ? "AI_VIOLATION" : "SAFETY_ALERT";
        };
        String severity = mapSeverity(alert.riskCode);
        String status = (alert.statusCode == null || alert.statusCode.isBlank())
                ? AlertStatuses.PENDING_CONFIRM
                : alert.statusCode;

        ObjectNode node = envelope(scope);
        node.put("event_id", alert.id);
        node.put("event_type", eventType);
        node.put("title", alert.title == null ? "" : alert.title);
        node.put("summary", alert.title == null ? "" : alert.title);
        node.put("category", alert.eventType != null && !alert.eventType.isBlank()
                ? alert.eventType
                : (alert.source == null ? "安全告警" : alert.source));
        node.put("severity", severity);
        if (alert.riskCode != null) {
            node.put("risk_code", alert.riskCode);
        }
        node.put("status", status);
        String normalizedAssetId = DeviceCodeNormalizer.normalize(alert.target);
        if (normalizedAssetId != null && !normalizedAssetId.isBlank()) {
            node.put("asset_id", normalizedAssetId);
            node.put("device_code", normalizedAssetId);
        } else {
            node.putNull("asset_id");
            node.putNull("device_code");
        }
        ArrayNode assetIds = node.putArray("asset_ids");
        Set<String> seenAssets = new LinkedHashSet<>();
        addIfPresent(seenAssets, normalizedAssetId);
        if (DecisionSources.COLLISION.equals(alert.decisionSourceType)) {
            addIfPresent(seenAssets, alert.decisionSourceCode);
        }
        seenAssets.forEach(assetIds::add);

        if (alert.decisionSourceCode != null && !alert.decisionSourceCode.isBlank()) {
            node.put("object_id", alert.decisionSourceCode);
        } else {
            node.putNull("object_id");
        }
        if (alert.area != null && !alert.area.isBlank()) {
            node.put("area", alert.area);
        }
        String resolvedTaskId = TaskIdResolver.resolve(alert).orElse(null);
        if (resolvedTaskId != null && !resolvedTaskId.isBlank()) {
            node.put("task_id", resolvedTaskId);
        } else {
            node.putNull("task_id");
        }
        boolean dtsPopupEligible = AlertLevelCompat.meetsMinLevel(
                alert.riskCode != null ? alert.riskCode : severity, dtsPushMinLevel);
        node.put("dts_popup_eligible", dtsPopupEligible);
        node.put("dtsPopupEligible", dtsPopupEligible);
        node.put("dts_push_min_level", dtsPushMinLevel);
        node.putNull("pose");
        if (alert.occurredAt != null) {
            node.put("ts_event", ISO_TIME.format(alert.occurredAt));
        }
        if (alert.updatedAt != null) {
            node.put("updated_at", ISO_TIME.format(alert.updatedAt));
        }

        String resolvedZone = null;
        if (shenTie) {
            if ("ANTI_COLLISION_LEVEL_CHANGED".equals(eventType)) {
                JsonNode pair = findCadPair(alert.decisionSourceCode);
                if (!pair.isMissingNode()) {
                    node.put("pair_id", pair.path("pair_id").asText());
                    JsonNode anchor = findCadDevice(pair.path("device_a").asText());
                    if (!anchor.isMissingNode()) {
                        resolvedZone = anchor.path("zone_code").asText(null);
                        ObjectNode pose = anchor.path("pose").deepCopy();
                        node.set("pose", pose.put("source", "CAD_DEVICE_ANCHOR"));
                    }
                }
            }
            if (resolvedZone == null) {
                JsonNode cadFence = matchCadFence(alert.decisionSourceCode, alert.area, alert.title);
                if (!cadFence.isMissingNode()) {
                    resolvedZone = cadFence.path("zone_code").asText(null);
                    JsonNode vertices = cadFence.path("polygon_local_m");
                    if (vertices.isArray() && !vertices.isEmpty()) {
                        double x = 0;
                        double y = 0;
                        for (JsonNode vertex : vertices) {
                            x += vertex.path("x_m").asDouble();
                            y += vertex.path("y_m").asDouble();
                        }
                        node.putObject("pose")
                                .put("x_m", x / vertices.size())
                                .put("y_m", y / vertices.size())
                                .put("z_m", cadFence.path("base_z_m").asDouble())
                                .put("source", "CAD_FENCE_ANCHOR");
                    }
                }
            }
        }
        if (resolvedZone != null && !resolvedZone.isBlank()) {
            node.put("zone_id", resolvedZone);
        } else if (alert.area != null && !alert.area.isBlank()) {
            node.put("zone_id", alert.area);
        }

        ArrayNode cameraRefs = node.putArray("camera_refs");
        if (shenTie && resolvedZone != null && !resolvedZone.isBlank()) {
            for (JsonNode cam : cadAnchors.path("cameras")) {
                if (resolvedZone.equals(cam.path("zone_code").asText())) {
                    cameraRefs.add(cam.path("camera_id").asText());
                }
            }
        }

        UriComponentsBuilder linkBuilder = UriComponentsBuilder.fromUri(webOrigin)
                .path("/safety/alerts")
                .queryParam("eventId", "{id}")
                .queryParam("source", "dts");
        String deepLink;
        if (resolvedTaskId != null && !resolvedTaskId.isBlank()) {
            deepLink = linkBuilder.queryParam("taskId", "{taskId}")
                    .encode()
                    .buildAndExpand(alert.id, resolvedTaskId)
                    .toUriString();
        } else {
            deepLink = linkBuilder
                    .encode()
                    .buildAndExpand(alert.id)
                    .toUriString();
        }
        node.put("detail_deep_link", deepLink);
        return node;
    }

    private ArrayNode buildOverlayFences(List<DemoFence> liveFences, List<DemoAlert> liveAlerts, boolean shenTie) {
        Map<String, DemoAlert> activeFenceAlertByCode = new LinkedHashMap<>();
        for (DemoAlert alert : liveAlerts) {
            if (AlertStatuses.CLOSED.equals(alert.statusCode)) {
                continue;
            }
            if (DecisionSources.FENCE.equals(alert.decisionSourceType)
                    && alert.decisionSourceCode != null && !alert.decisionSourceCode.isBlank()) {
                activeFenceAlertByCode.putIfAbsent(alert.decisionSourceCode.trim().toUpperCase(Locale.ROOT), alert);
            }
        }

        ArrayNode array = mapper.createArrayNode();
        for (DemoFence fence : liveFences) {
            ObjectNode item = mapper.createObjectNode();
            JsonNode cad = shenTie ? matchCadFence(fence.id, fence.area, fence.name) : MissingNode.getInstance();
            String fenceId = fence.id;
            item.put("fence_id", fenceId);
            item.put("fenceId", fenceId);
            item.put("name", fence.name == null ? "" : fence.name);
            if (fence.area != null) {
                item.put("area", fence.area);
            }
            String zoneCode = cad.isMissingNode() ? null : cad.path("zone_code").asText(null);
            if (zoneCode != null && !zoneCode.isBlank()) {
                item.put("zone_code", zoneCode);
                item.put("zoneCode", zoneCode);
            }
            DemoAlert breach = fenceId == null ? null
                    : activeFenceAlertByCode.get(fenceId.trim().toUpperCase(Locale.ROOT));
            String status = mapFenceStatus(fence, breach);
            item.put("status", status);
            item.put("statusCode", fence.statusCode == null ? "EFFECTIVE" : fence.statusCode);
            if (breach != null && breach.target != null) {
                item.put("breach_target", breach.target);
                item.put("breachTarget", breach.target);
            }
            double bufferM = fence.bufferDistance > 0
                    ? fence.bufferDistance
                    : (cad.isMissingNode() ? 5.0 : cad.path("buffer_distance_m").asDouble(5.0));
            item.put("buffer_distance_m", bufferM);
            item.put("bufferDistanceM", bufferM);
            item.put("coordinate_version", coordinateVersion);
            if (!cad.isMissingNode()) {
                item.put("height_m", cad.path("height_m").asDouble(3.5));
                item.put("heightM", cad.path("height_m").asDouble(3.5));
                item.set("polygon_local_m", cad.path("polygon_local_m").deepCopy());
            }
            if (fence.updatedAt != null) {
                String ts = ISO_TIME.format(fence.updatedAt);
                item.put("updated_at", ts);
                item.put("updatedAt", ts);
            }
            array.add(item);
        }
        return array;
    }

    private ArrayNode buildOverlayCameras(List<CameraInfo> liveCameras, boolean shenTie) {
        Map<String, JsonNode> cadById = new LinkedHashMap<>();
        if (shenTie) {
            for (JsonNode cam : cadAnchors.path("cameras")) {
                String id = cam.path("camera_id").asText("");
                if (!id.isBlank()) {
                    cadById.put(id.toUpperCase(Locale.ROOT), cam);
                }
            }
        }

        ArrayNode array = mapper.createArrayNode();
        for (CameraInfo cam : liveCameras) {
            ObjectNode item = mapper.createObjectNode();
            JsonNode cad = cadById.getOrDefault(
                    cam.cameraId() == null ? "" : cam.cameraId().toUpperCase(Locale.ROOT),
                    MissingNode.getInstance());
            item.put("camera_id", cam.cameraId());
            item.put("cameraId", cam.cameraId());
            item.put("name", cam.name() == null ? "" : cam.name());
            if (cam.area() != null) {
                item.put("area", cam.area());
            }
            item.put("status", cam.online() ? "ONLINE" : "OFFLINE");
            item.put("stream_protocol", "UNBOUND");
            item.put("streamProtocol", "UNBOUND");
            item.putNull("stream_url");
            item.putNull("streamUrl");
            item.put("coordinate_version", coordinateVersion);
            if (!cad.isMissingNode()) {
                item.put("zone_code", cad.path("zone_code").asText(""));
                item.set("pose", cad.path("pose").deepCopy());
                item.put("heading_deg", cad.path("heading_deg").asDouble());
                item.put("pitch_deg", cad.path("pitch_deg").asDouble());
                item.put("fov_deg", cad.path("fov_deg").asDouble());
                item.put("range_m", cad.path("range_m").asDouble());
                item.set("supported_stream_protocols", cad.path("supported_stream_protocols").deepCopy());
            }
            array.add(item);
        }
        return array;
    }

    private ArrayNode buildOverlayPairs(List<DemoCollisionDevice> liveDevices, List<DemoAlert> liveAlerts,
                                        ResolvedScope scope, boolean shenTie) {
        ArrayNode array = mapper.createArrayNode();
        Set<String> emittedIds = new LinkedHashSet<>();
        double[] thresholds = sysEffectiveConfigClient != null
                ? sysEffectiveConfigClient.collisionDistanceThresholds(scope.projectId(), scope.regionId())
                : new double[]{
                        SysEffectiveConfigClient.DEFAULT_COLLISION_WARNING_M,
                        SysEffectiveConfigClient.DEFAULT_COLLISION_SEVERE_M,
                        SysEffectiveConfigClient.DEFAULT_COLLISION_URGENT_M
                };
        double warnThresholdM = thresholds[0];
        double stopThresholdM = thresholds[1];

        Set<String> visibleIds = liveDevices.stream()
                .map(d -> d.id)
                .filter(id -> id != null && !id.isBlank())
                .collect(Collectors.toSet());
        for (CollisionService.PairSnapshot snap : collisionService.visiblePairs(visibleIds)) {
            ObjectNode pair = mapper.createObjectNode();
            pair.put("pair_id", snap.id());
            pair.put("pairId", snap.id());
            pair.put("device_a", snap.fromId());
            pair.put("deviceA", snap.fromId());
            pair.put("device_b", snap.toId());
            pair.put("deviceB", snap.toId());
            if (snap.distance() != null) {
                pair.put("distance_m", snap.distance());
                pair.put("distanceM", snap.distance());
            }
            pair.put("warn_threshold_m", warnThresholdM);
            pair.put("stop_threshold_m", stopThresholdM);
            pair.put("state", mapPairState(snap.riskCode(), snap.state()));
            if (snap.riskCode() != null) {
                pair.put("severity", mapSeverity(snap.riskCode()));
            }
            if (snap.alertId() != null) {
                pair.put("event_id", snap.alertId());
            }
            emittedIds.add(snap.id().toUpperCase(Locale.ROOT));
            array.add(pair);
        }

        if (shenTie) {
            for (JsonNode item : cadPairs) {
                String pairId = item.path("pair_id").asText("");
                if (pairId.isBlank() || emittedIds.contains(pairId.toUpperCase(Locale.ROOT))) {
                    continue;
                }
                ObjectNode pair = item.deepCopy();
                pair.put("pairId", pairId);
                pair.put("deviceA", item.path("device_a").asText(""));
                pair.put("deviceB", item.path("device_b").asText(""));
                if (sysEffectiveConfigClient != null && sysEffectiveConfigClient.isConfigured()) {
                    pair.put("warn_threshold_m", warnThresholdM);
                    pair.put("stop_threshold_m", stopThresholdM);
                }
                var latest = liveAlerts.stream()
                        .filter(a -> DecisionSources.COLLISION.equals(a.decisionSourceType)
                                && pairId.equals(a.decisionSourceCode))
                        .findFirst();
                pair.put("state", latest.map(a -> mapPairState(a.riskCode, a.statusCode)).orElse("UNKNOWN"));
                latest.ifPresent(a -> {
                    pair.put("severity", mapSeverity(a.riskCode));
                    pair.put("event_id", a.id);
                });
                array.add(pair);
            }
        }
        return array;
    }

    private ResolvedScope resolveScope(String projectSnake, String projectCamel,
                                       String regionSnake, String regionCamel,
                                       String siteSnake, String siteCamel,
                                       String coordSnake, String coordCamel) {
        String requestedCoord = firstNonBlank(coordSnake, coordCamel);
        if (requestedCoord != null && !coordinateVersion.equals(requestedCoord)) {
            throw ApiException.badRequest("坐标版本不匹配，当前仅支持 " + coordinateVersion);
        }

        String reqProject = firstNonBlank(projectSnake, projectCamel);
        String reqRegion = firstNonBlank(regionSnake, regionCamel);
        if (reqProject != null) {
            validateIdentifier("project_id", reqProject);
        }
        if (reqRegion != null) {
            validateIdentifier("region_id", reqRegion);
        }

        var ctx = ScsCentralScope.current();
        if (ctx != null) {
            if (ctx.scopeMode() == com.bproject.iam.context.ScopeSql.Mode.DENY
                    || (!ctx.global() && (ctx.activeScope() == null || ctx.activeScope().isEmpty()))) {
                throw ApiException.forbidden("FORBIDDEN_SCOPE_MISMATCH", "当前账号无有效项目/区域授权范围");
            }
            if (!ctx.global()) {
                com.bproject.iam.context.ScopeTriple matched = null;
                for (com.bproject.iam.context.ScopeTriple t : ctx.activeScope()) {
                    boolean pOk = reqProject == null || reqProject.equalsIgnoreCase(t.projectId());
                    boolean rOk = reqRegion == null || reqRegion.equalsIgnoreCase(t.regionId());
                    if (pOk && rOk) {
                        matched = t;
                        break;
                    }
                }
                if (matched == null) {
                    throw ApiException.forbidden("FORBIDDEN_SCOPE_MISMATCH", "请求的项目或区域不在当前授权作用域内");
                }
                reqProject = matched.projectId();
                reqRegion = matched.regionId();
            }
        }

        String project = reqProject != null
                ? reqProject
                : (ctx != null && isConcreteScopeId(ctx.projectId()) ? ctx.projectId().trim() : defaultProjectId);
        String region = reqRegion != null
                ? reqRegion
                : (ctx != null && isConcreteScopeId(ctx.regionId()) ? ctx.regionId().trim() : defaultRegionId);
        validateIdentifier("project_id", project);
        validateIdentifier("region_id", region);

        String site = firstNonBlank(siteSnake, siteCamel);
        if (site == null) {
            site = defaultSiteForRegion(region);
        } else {
            validateIdentifier("site_id", site);
        }
        return new ResolvedScope(project, region, site, coordinateVersion);
    }

    private static boolean isConcreteScopeId(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String v = value.trim();
        return !"LEGACY".equalsIgnoreCase(v)
                && !"UNASSIGNED".equalsIgnoreCase(v)
                && !"*".equals(v)
                && v.matches("[A-Za-z0-9_-]{1,64}");
    }

    private ObjectNode envelope(ResolvedScope scope) {
        ObjectNode node = mapper.createObjectNode();
        node.put("project_id", scope.projectId());
        node.put("region_id", scope.regionId());
        node.put("site_id", scope.siteId());
        node.put("coordinate_version", scope.coordinateVersion());
        return node;
    }

    private boolean isShenTieBaseline(ResolvedScope scope) {
        return SHEN_TIE_PROJECT.equalsIgnoreCase(scope.projectId())
                && SHEN_TIE_REGION.equalsIgnoreCase(scope.regionId());
    }

    private JsonNode matchCadFence(String fenceCode, String area, String name) {
        String codeUp = fenceCode == null ? "" : fenceCode.trim().toUpperCase(Locale.ROOT);
        String text = (area == null ? "" : area) + " " + (name == null ? "" : name);
        for (JsonNode fence : cadAnchors.path("fences")) {
            String cadId = fence.path("fence_id").asText("").toUpperCase(Locale.ROOT);
            String cadZone = fence.path("zone_code").asText("").toUpperCase(Locale.ROOT);
            if (!codeUp.isEmpty() && (codeUp.equals(cadId) || codeUp.equals(cadZone))) {
                return fence;
            }
            for (JsonNode kw : fence.path("area_keywords")) {
                String k = kw.asText("");
                if (!k.isEmpty() && text.contains(k)) {
                    return fence;
                }
            }
        }
        return MissingNode.getInstance();
    }

    private JsonNode findCadDevice(String code) {
        if (code == null || code.isBlank()) {
            return MissingNode.getInstance();
        }
        for (JsonNode item : cadDevices) {
            if (code.equals(item.path("dts_model_node_id").asText())) {
                return item;
            }
        }
        return MissingNode.getInstance();
    }

    private JsonNode findCadPair(String id) {
        if (id == null || id.isBlank()) {
            return MissingNode.getInstance();
        }
        for (JsonNode item : cadPairs) {
            if (id.equals(item.path("pair_id").asText())) {
                return item;
            }
        }
        return MissingNode.getInstance();
    }

    private static String mapSeverity(String riskCode) {
        if (riskCode == null) {
            return "MEDIUM";
        }
        return switch (riskCode.toUpperCase(Locale.ROOT)) {
            case RiskLevels.URGENT, "CRITICAL" -> "CRITICAL";
            case RiskLevels.SEVERE, "HIGH" -> "HIGH";
            case RiskLevels.WARNING, "MEDIUM" -> "MEDIUM";
            case RiskLevels.NORMAL, "LOW" -> "LOW";
            default -> "MEDIUM";
        };
    }

    private static String mapFenceStatus(DemoFence fence, DemoAlert activeBreach) {
        if (activeBreach != null) {
            return "BREACHED";
        }
        if (fence.statusCode == null) {
            return "ARMED";
        }
        return switch (fence.statusCode) {
            case FenceStatuses.DISABLED -> "BYPASSED";
            case FenceStatuses.MISMATCH, FenceStatuses.TO_REVIEW, FenceStatuses.TO_PUBLISH -> "WARN";
            case FenceStatuses.EFFECTIVE -> Boolean.TRUE.equals(fence.dynamicActive) ? "WARN" : "ARMED";
            default -> "ARMED";
        };
    }

    private static String mapPairState(String riskCode, String rawState) {
        if (RiskLevels.URGENT.equalsIgnoreCase(riskCode) || RiskLevels.SEVERE.equalsIgnoreCase(riskCode)) {
            return "STOP";
        }
        if (RiskLevels.WARNING.equalsIgnoreCase(riskCode) || "warning".equalsIgnoreCase(rawState)) {
            return "WARN";
        }
        if (RiskLevels.NORMAL.equalsIgnoreCase(riskCode) || "SAFE".equalsIgnoreCase(riskCode)
                || "normal".equalsIgnoreCase(rawState) || "mitigated".equalsIgnoreCase(rawState)) {
            return "SAFE";
        }
        return "UNKNOWN";
    }

    private static String defaultSiteForRegion(String region) {
        return switch (region.toUpperCase(Locale.ROOT)) {
            case "SHEN_TIE" -> "SITE-01";
            case "XIZANG_TIE" -> "SITE-02";
            case "WUHAN_TIE" -> "SITE-03";
            default -> "SITE-ZSB-01";
        };
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        if (b != null && !b.isBlank()) {
            return b.trim();
        }
        return null;
    }

    private static void validateIdentifier(String name, String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,64}")) {
            throw ApiException.badRequest("参数格式非法: " + name);
        }
    }

    private static void addIfPresent(Set<String> target, String value) {
        if (value != null && !value.isBlank()) {
            target.add(value.trim());
        }
    }

    private record ResolvedScope(String projectId, String regionId, String siteId, String coordinateVersion) {}
}
