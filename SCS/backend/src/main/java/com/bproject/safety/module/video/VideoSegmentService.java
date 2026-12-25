package com.bproject.safety.module.video;

import com.bproject.iam.context.ScopeSql;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsDatabaseSchemas;
import com.bproject.safety.config.ScsScopedJdbcTemplate;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 关联监控片段查询与复盘视频索引适配层（规格书 5.5 / 8.2 / 议题四）。
 *
 * <p>严格只读：仅执行 SELECT，不下发任何控制指令（★1.3.1）。
 * 现场当前无真实摄像头，本服务如实返回 {@code playbackAvailable=false} 与中文兜底说明，
 * 绝不伪造可播放流。</p>
 *
 * <p>容错原则：摄像头台账表 / 归属列 / 查询本身任一环节不可用时，
 * 优雅降级为空列表 + warnings，绝不抛 500。</p>
 */
@Service
public class VideoSegmentService {

    private static final Logger log = LoggerFactory.getLogger(VideoSegmentService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    /** 现场未接入真实视频流时的统一中文说明。 */
    public static final String NO_STREAM_HINT = "暂未接入真实视频流（现场摄像头未部署）· 已定位点位与时段";
    public static final String SOURCE_ONLINE = "ONLINE";
    public static final String SOURCE_NO_STREAM = "NO_STREAM_CONFIGURED";
    public static final String SOURCE_SIMULATED = "SIMULATED_PLACEHOLDER";
    /** 默认设备编码前缀到区域关键词的可配置兜底映射（优先使用设备台账真实 area，未命中才按此映射）。 */
    private static final String DEFAULT_DEVICE_AREA_PREFIX_MAP =
            "CRANE=GANTRY|REBAR|CRANE|HOIST,CR=GANTRY|REBAR|CRANE|HOIST,RTG=GANTRY|REBAR|CRANE|HOIST,"
                    + "TIP=TIPPER,VEH=LOADING|VEHICLE|GATE|HANDOVER,BC=LOADING|VEHICLE|GATE|HANDOVER,"
                    + "BS=SILO|LOADING,SILO=SILO|LOADING";

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate scopedJdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final CollisionRepository collisionRepository;
    private final long reviewWindowBeforeSeconds;
    private final long reviewWindowAfterSeconds;
    private final Map<String, List<String>> deviceAreaPrefixMap;
    /** CAD 摄像头锚点（db/interlock/<坐标版本>.json 的 cameras），仅用于复盘兜底展示。 */
    private final JsonNode cadCameras;

    @Autowired
    public VideoSegmentService(@Autowired(required = false) JdbcTemplate jdbc,
                               ObjectMapper mapper,
                               Clock clock,
                               @org.springframework.beans.factory.annotation.Value(
                                       "${app.dts-integration.coordinate-version:CAD-ZSB-V1.1}") String coordinateVersion,
                               @Autowired(required = false) CollisionRepository collisionRepository,
                               @org.springframework.beans.factory.annotation.Value(
                                       "${app.video.review-window-before-seconds:15}") long reviewWindowBeforeSeconds,
                               @org.springframework.beans.factory.annotation.Value(
                                       "${app.video.review-window-after-seconds:30}") long reviewWindowAfterSeconds,
                               @org.springframework.beans.factory.annotation.Value(
                                       "${app.video.device-area-prefix-map:" + DEFAULT_DEVICE_AREA_PREFIX_MAP + "}") String deviceAreaPrefixMapRaw) {
        this.jdbc = jdbc;
        this.scopedJdbc = jdbc == null ? null : new ScsScopedJdbcTemplate(new NamedParameterJdbcTemplate(jdbc));
        this.mapper = mapper;
        this.clock = clock;
        this.collisionRepository = collisionRepository;
        this.reviewWindowBeforeSeconds = Math.max(0L, reviewWindowBeforeSeconds);
        this.reviewWindowAfterSeconds = Math.max(0L, reviewWindowAfterSeconds);
        this.deviceAreaPrefixMap = parseDeviceAreaPrefixMap(deviceAreaPrefixMapRaw);
        JsonNode loaded = null;
        try {
            String version = (coordinateVersion == null || coordinateVersion.isBlank())
                    ? "CAD-ZSB-V1.1" : coordinateVersion.trim();
            try (var input = new ClassPathResource("db/interlock/" + version + ".json").getInputStream()) {
                loaded = mapper.readTree(input).path("cameras");
            }
        } catch (Exception ex) {
            log.warn("CAD 摄像头锚点加载失败，复盘兜底将不可用: {}", ex.getMessage());
        }
        this.cadCameras = loaded == null ? mapper.createArrayNode() : loaded;
    }

    /** 兼容既有单元测试的 4 参构造。 */
    public VideoSegmentService(JdbcTemplate jdbc, ObjectMapper mapper, Clock clock, String coordinateVersion) {
        this(jdbc, mapper, clock, coordinateVersion, null, 15L, 30L, DEFAULT_DEVICE_AREA_PREFIX_MAP);
    }

    /** 单个视频片段描述（公共视频函数可直接消费的形状）。 */
    public record VideoSegment(String systemCode, String cameraCode, String cameraName, String deviceCode,
                               String areaCode, String startTime, String endTime, String streamUrl,
                               boolean playbackAvailable, String sourceStatus, String fallbackHint,
                               boolean attributionFallback) {}

    /** 查询结果。lookupElapsedMs 用于证明"点设备调视频 ≤3s"指标。 */
    public record VideoSegmentResult(List<VideoSegment> segments, long lookupElapsedMs, List<String> warnings,
                                     String systemCode, String queriedAt) {}


    /**
     * 按设备编码 / 摄像头编号查询关联摄像头台账并做时间窗重叠过滤（只读）。
     * 表、归属列或查询异常时优雅降级为空列表 + warnings，绝不 500。
     */
    public VideoSegmentResult query(VideoSegmentQuery query) {
        long started = System.nanoTime();
        List<String> warnings = new ArrayList<>();
        List<VideoSegment> segments = new ArrayList<>();
        try {
            segments.addAll(fromLedger(query, warnings));
        } catch (Exception ex) {
            warnings.add("摄像头台账查询异常，已降级为空列表：" + ex.getMessage());
            log.warn("摄像头台账查询异常 device={} camera={}: {}", query.deviceCode(), query.cameraCode(), ex.getMessage());
        }
        long elapsedMs = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        return new VideoSegmentResult(List.copyOf(segments), elapsedMs, List.copyOf(warnings),
                query.systemCode(), OffsetDateTime.now(clock.withZone(SHANGHAI)).toString());
    }

    /** 台账查询：先探测表与列是否存在，再按实际存在的列通过 ScsScopedJdbcTemplate 执行租户隔离查询。 */
    private List<VideoSegment> fromLedger(VideoSegmentQuery query, List<String> warnings) {
        if (jdbc == null || scopedJdbc == null) {
            warnings.add("未配置数据库连接，摄像头台账不可用，返回空列表");
            return List.of();
        }
        var ctx = ScsCentralScope.current();
        if (ctx != null && ctx.scopeMode() == ScopeSql.Mode.DENY) {
            return List.of();
        }
        String table = ScsDatabaseSchemas.legacyTable("device_camera");
        String schema = ScsDatabaseSchemas.legacy();
        Set<String> columns = existingColumns(schema, "device_camera");
        if (columns.isEmpty()) {
            warnings.add("摄像头台账表 " + table + " 不存在或不可见，返回空列表");
            return List.of();
        }
        boolean hasAttribution = columns.contains("project_id")
                && columns.contains("region_id")
                && columns.contains("subsystem_code");
        if (!hasAttribution && ctx != null && !ctx.global()) {
            warnings.add("摄像头台账缺少归属列（project_id / region_id / subsystem_code），当前租户作用域下拒绝返回未归属摄像头与流地址");
            return List.of();
        }
        List<String> select = new ArrayList<>();
        for (String candidate : List.of("camera_code", "camera_name", "area_code", "rtsp_url", "health_code",
                "is_deleted", "project_id", "region_id", "subsystem_code", "assigned_edge_code")) {
            if (columns.contains(candidate)) select.add(candidate);
        }
        if (!select.contains("camera_code")) {
            warnings.add("摄像头台账缺少 camera_code 列，返回空列表");
            return List.of();
        }
        List<String> predicates = new ArrayList<>();
        Map<String, Object> params = new LinkedHashMap<>();
        if (columns.contains("is_deleted")) {
            predicates.add("COALESCE(is_deleted, false) = false");
        }
        if (query.cameraCode() != null) {
            predicates.add("UPPER(camera_code) = :cameraCode");
            params.put("cameraCode", query.cameraCode().toUpperCase(Locale.ROOT));
        }
        if (query.areaCode() != null && columns.contains("area_code")) {
            predicates.add("UPPER(area_code) = :areaCode");
            params.put("areaCode", query.areaCode().toUpperCase(Locale.ROOT));
        }
        String sql = "SELECT " + String.join(", ", select) + " FROM " + table
                + (predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates))
                + " ORDER BY camera_code LIMIT 200";
        List<Map<String, Object>> rows;
        try {
            rows = scopedJdbc.queryForList(sql, params);
        } catch (Exception ex) {
            warnings.add("摄像头台账读取失败，返回空列表：" + ex.getMessage());
            return List.of();
        }
        if (!hasAttribution) {
            warnings.add("摄像头台账缺少 project_id / region_id / subsystem_code 归属列，已按无归属处理（仅供复盘兜底展示）");
        }
        String deviceLedgerArea = resolveDeviceLedgerArea(query.deviceCode());
        List<VideoSegment> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String code = col(row, "camera_code");
            if (code == null || code.isBlank()) continue;
            String areaCode = col(row, "area_code");
            String cameraName = col(row, "camera_name");
            if (query.deviceCode() != null && !deviceMatches(query.deviceCode(), deviceLedgerArea,
                    code, cameraName, areaCode, col(row, "assigned_edge_code"))) {
                continue;
            }
            boolean attributed = hasAttribution
                    && !isBlank(col(row, "project_id"))
                    && !isBlank(col(row, "region_id"))
                    && !isBlank(col(row, "subsystem_code"));
            String start = query.startTime() == null ? null : query.startTime().toString();
            String end = query.endTime() == null ? null : query.endTime().toString();
            String rtsp = col(row, "rtsp_url");
            boolean playable = rtsp != null && !rtsp.isBlank();
            out.add(new VideoSegment(query.systemCode(), code, cameraName,
                    query.deviceCode(), areaCode, start, end,
                    playable ? rtsp : null, playable,
                    playable ? SOURCE_ONLINE : SOURCE_NO_STREAM,
                    playable ? null : NO_STREAM_HINT,
                    !attributed));
        }
        return out;
    }

    private String resolveDeviceLedgerArea(String deviceCode) {
        if (collisionRepository == null || deviceCode == null || deviceCode.isBlank()) {
            return null;
        }
        try {
            return collisionRepository.findById(deviceCode.trim())
                    .map(d -> d.area)
                    .filter(a -> a != null && !a.isBlank())
                    .orElse(null);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 设备与摄像头关联判定：
     * 1) 精确摄像头编号或挂载边缘节点匹配；
     * 2) 优先用设备台账真实归属区域（area）与摄像头 area_code / camera_name 关联；
     * 3) 兜底按外部可配置的设备前缀-区域映射表匹配（兼容 REBAR_HANDOVER / GANTRY / TIPPER / SILO / GATE）。
     */
    private boolean deviceMatches(String deviceCode, String deviceLedgerArea,
                                  String cameraCode, String cameraName, String areaCode, String edgeCode) {
        String device = deviceCode.toUpperCase(Locale.ROOT);
        if (device.equals(cameraCode.toUpperCase(Locale.ROOT))) return true;
        if (edgeCode != null && device.equals(edgeCode.toUpperCase(Locale.ROOT))) return true;
        String area = areaCode == null ? "" : areaCode.toUpperCase(Locale.ROOT);
        String camName = cameraName == null ? "" : cameraName.toUpperCase(Locale.ROOT);
        if (deviceLedgerArea != null && !deviceLedgerArea.isBlank()) {
            String ledgerNorm = deviceLedgerArea.trim().toUpperCase(Locale.ROOT);
            if (!area.isEmpty() && (area.equals(ledgerNorm) || area.contains(ledgerNorm) || ledgerNorm.contains(area))) {
                return true;
            }
            if (!camName.isEmpty() && camName.contains(ledgerNorm)) {
                return true;
            }
        }
        for (var entry : deviceAreaPrefixMap.entrySet()) {
            String prefix = entry.getKey();
            if (device.equals(prefix) || device.startsWith(prefix + "-") || device.startsWith(prefix + "_")
                    || (prefix.length() >= 3 && device.startsWith(prefix))) {
                for (String kw : entry.getValue()) {
                    if ((!area.isEmpty() && area.contains(kw)) || (!camName.isEmpty() && camName.contains(kw))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static Map<String, List<String>> parseDeviceAreaPrefixMap(String raw) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        String spec = (raw == null || raw.isBlank()) ? DEFAULT_DEVICE_AREA_PREFIX_MAP : raw;
        for (String pair : spec.split(",")) {
            int eq = pair.indexOf('=');
            if (eq <= 0 || eq >= pair.length() - 1) continue;
            String prefix = pair.substring(0, eq).trim().toUpperCase(Locale.ROOT);
            if (prefix.isEmpty()) continue;
            List<String> keywords = new ArrayList<>();
            for (String kw : pair.substring(eq + 1).split("\\|")) {
                String k = kw.trim().toUpperCase(Locale.ROOT);
                if (!k.isEmpty()) keywords.add(k);
            }
            if (!keywords.isEmpty()) {
                map.put(prefix, List.copyOf(keywords));
            }
        }
        return map;
    }

    private Set<String> existingColumns(String schema, String table) {
        try {
            List<String> rows = jdbc.queryForList(
                    "SELECT column_name FROM information_schema.columns WHERE LOWER(table_schema) = LOWER(?) AND LOWER(table_name) = LOWER(?)",
                    String.class, schema, table);
            return new LinkedHashSet<>(rows.stream().filter(c -> c != null).map(c -> c.toLowerCase(Locale.ROOT)).toList());
        } catch (Exception ex) {
            log.warn("探测 {}.{} 列失败: {}", schema, table, ex.getMessage());
            return Set.of();
        }
    }

    private static String col(Map<String, Object> row, String name) {
        if (row == null || name == null) return null;
        if (row.containsKey(name)) return asString(row.get(name));
        String upper = name.toUpperCase(Locale.ROOT);
        if (row.containsKey(upper)) return asString(row.get(upper));
        for (var entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                return asString(entry.getValue());
            }
        }
        return null;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }


    /**
     * 向后兼容地增强现有 review-pack 的 videoIndex：在保留原有字段（cameras[].cameraId/clipId/status/from/to/reason、
     * snapshots）的基础上，新增公共视频函数入参所需的统一字段。原有字段一个都不删、不改名、不改语义。
     *
     * @param videoIndexData 现有 videoIndex.data（可能是 {cameras,snapshots} 或 {snapshots} 或 null）
     * @param deviceCode     告警设备编码（可空）
     * @param occurredAt     告警发生时间，用作默认时段
     */
    public ObjectNode enrichReviewVideoIndex(Object videoIndexData, String deviceCode, OffsetDateTime occurredAt) {
        ObjectNode data;
        try {
            data = videoIndexData == null ? mapper.createObjectNode() : mapper.valueToTree(videoIndexData);
            if (data == null || !data.isObject()) data = mapper.createObjectNode();
        } catch (Exception ex) {
            data = mapper.createObjectNode();
        }
        OffsetDateTime start = occurredAt == null ? null : occurredAt.minusSeconds(reviewWindowBeforeSeconds);
        OffsetDateTime end = occurredAt == null ? null : occurredAt.plusSeconds(reviewWindowAfterSeconds);
        String startIso = start == null ? null : start.toString();
        String endIso = end == null ? null : end.toString();

        JsonNode cameras = data.path("cameras");
        if (cameras.isArray() && !cameras.isEmpty()) {
            for (JsonNode cam : cameras) {
                if (!(cam instanceof ObjectNode node)) continue;
                String clipId = node.path("clipId").asText("");
                String status = node.path("status").asText("");
                boolean playable = !clipId.isBlank() && "AVAILABLE".equalsIgnoreCase(status);
                node.put("systemCode", VideoSegmentQuery.DEFAULT_SYSTEM_CODE);
                node.put("cameraCode", node.path("cameraId").asText(""));
                if (!node.has("from") || node.path("from").isNull()) node.put("from", startIso);
                if (!node.has("to") || node.path("to").isNull()) node.put("to", endIso);
                node.put("startTime", node.path("from").asText(startIso));
                node.put("endTime", node.path("to").asText(endIso));
                if (playable) {
                    node.put("streamUrl", node.path("streamUrl").asText(null));
                    node.put("playbackAvailable", true);
                    node.put("sourceStatus", SOURCE_SIMULATED);
                    node.putNull("fallbackHint");
                } else {
                    node.putNull("streamUrl");
                    node.put("playbackAvailable", false);
                    node.put("sourceStatus", SOURCE_NO_STREAM);
                    node.put("fallbackHint", NO_STREAM_HINT);
                }
                node.put("attributionFallback", false);
            }
        } else {
            // 无现成片段：仅在复盘场景把未标归属的默认 CAD 锚点相机作为兜底返回，并明确标记 attributionFallback。
            ArrayNode fallback = data.putArray("cameras");
            for (JsonNode anchor : cadCameras) {
                String code = anchor.path("camera_id").asText("");
                if (code.isBlank()) continue;
                ObjectNode node = fallback.addObject();
                node.put("cameraId", code);
                node.put("cameraName", anchor.path("name").asText(""));
                node.put("zoneCode", anchor.path("zone_code").asText(""));
                node.put("status", "UNAVAILABLE");
                node.put("reason", NO_STREAM_HINT);
                node.put("from", startIso);
                node.put("to", endIso);
                node.put("systemCode", VideoSegmentQuery.DEFAULT_SYSTEM_CODE);
                node.put("cameraCode", code);
                node.put("startTime", startIso);
                node.put("endTime", endIso);
                node.putNull("streamUrl");
                node.put("playbackAvailable", false);
                node.put("sourceStatus", SOURCE_NO_STREAM);
                node.put("fallbackHint", NO_STREAM_HINT);
                node.put("attributionFallback", true);
            }
            data.put("attributionFallback", true);
        }
        data.put("systemCode", VideoSegmentQuery.DEFAULT_SYSTEM_CODE);
        return data;
    }

    /** CAD 锚点相机列表（只读），供复盘兜底与前端点位详情展示。 */
    public List<Map<String, Object>> cadAnchorCameras() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode anchor : cadCameras) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("cameraCode", anchor.path("camera_id").asText(""));
            item.put("cameraName", anchor.path("name").asText(""));
            item.put("zoneCode", anchor.path("zone_code").asText(""));
            item.put("coordinateVersion", anchor.path("coordinate_version").asText("CAD-ZSB-V1.1"));
            item.put("pose", anchor.path("pose"));
            item.put("streamUrl", null);
            item.put("playbackAvailable", false);
            item.put("sourceStatus", SOURCE_NO_STREAM);
            item.put("fallbackHint", NO_STREAM_HINT);
            item.put("attributionFallback", true);
            out.add(item);
        }
        return out;
    }
}
