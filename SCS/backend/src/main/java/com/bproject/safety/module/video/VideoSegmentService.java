package com.bproject.safety.module.video;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsDatabaseSchemas;
import com.bproject.safety.config.ScsScopedJdbcTemplate;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.platform.SysEffectiveConfigClient;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 关联监控片段查询、SYS-E-12 标准只读视频接口与复盘视频索引适配层（规格书 5.5 / 8.2 / 第 26 次组会契约三）。
 *
 * <p>严格只读：仅执行 SELECT 与短期只读流地址签发，不下发任何云台/PTZ/设备控制指令（★1.3.1）。
 * 严禁向浏览器返回摄像头明文账号密码或长期密钥；现场未接流时诚实返回 {@code playUrl=null}
 * 与 {@code protocol="UNBOUND"} / {@code status="RECORDING_GAP"}，绝不伪造可播放流。</p>
 *
 * <p>容错原则：摄像头台账表 / 归属列 / 查询本身任一环节不可用时，优雅降级并严格保持租户隔离。</p>
 */
@Service
public class VideoSegmentService {

    private static final Logger log = LoggerFactory.getLogger(VideoSegmentService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String SHEN_TIE_PROJECT = "PROJECT_B";
    private static final String SHEN_TIE_REGION = "SHEN_TIE";
    private static final String CODE_PATTERN = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}";
    private static final String AREA_PATTERN = "[A-Za-z0-9\\u4e00-\\u9fa5][A-Za-z0-9\\u4e00-\\u9fa5 #_.:/-]{0,63}";
    private static final String CLIP_PATTERN = "[A-Za-z0-9][A-Za-z0-9_./:-]{0,219}";
    public static final String CALIBRATION_CALIBRATED = "CALIBRATED";
    public static final String CALIBRATION_PENDING = "PENDING_CALIBRATION";
    public static final Duration MAX_RECORDING_QUERY_SPAN = Duration.ofHours(24);
    private static final java.util.regex.Pattern SENSITIVE_QUERY_PARAM = java.util.regex.Pattern.compile(
            "(?i)(?:^|[&;?])(?:[^=&;]*(?:password|passwd|pwd|token|secret|signature|credential|ticket|jwt|api[_-]?key|access[_-]?key|auth)[^=&;]*"
                    + "|key|sig|sign|ak|sk)(?:=|[&;]|$)");
    private static final Set<String> ALLOWED_STREAM_SCHEMES = Set.of("http", "https", "rtsp", "rtsps", "webrtc");
    private static final Set<String> BROWSER_PLAYABLE_SCHEMES = Set.of("http", "https");
    private static final Set<String> VALID_PROFILES = Set.of("MAIN", "SUB");
    private static final Set<String> VALID_PROTOCOLS = Set.of("WEBRTC", "HTTP_FLV", "HLS", "MP4", "MJPEG");
    private static final Set<String> VALID_RECORDING_TYPES = Set.of("TIMED", "EVENT", "ALL");
    private static final Set<String> VALID_PLAYBACK_FORMATS = Set.of("HLS", "MP4", "WEBRTC");
    private static final List<String> DEFAULT_PROFILES = List.of("MAIN", "SUB");
    private static final List<String> DEFAULT_PROTOCOLS = List.of("WEBRTC", "HTTP_FLV", "HLS", "MP4");

    /** 现场未接入真实视频流时的统一中文说明。 */
    public static final String NO_STREAM_HINT = "暂未接入真实视频流（现场摄像头未部署）· 已定位点位与时段";
    public static final String RTSP_NOT_BROWSER_PLAYABLE_HINT = "已登记 RTSP 源流，需经流媒体网关转封装 HTTP/HTTPS/WebRTC 后方可浏览器直接播放";
    public static final String NO_RECORDING_HINT = "暂未接入现场录像源（NVR/录像网关未配置），当前时段无真实录像分段";
    public static final String SOURCE_ONLINE = "ONLINE";
    public static final String SOURCE_NO_STREAM = "NO_STREAM_CONFIGURED";
    public static final String SOURCE_SIMULATED = "SIMULATED_PLACEHOLDER";
    /** 默认设备编码前缀到区域关键词的可配置兜底映射（优先使用设备台账真实 area，未命中才按此映射）。 */
    private static final String DEFAULT_DEVICE_AREA_PREFIX_MAP =
            "CRANE=GANTRY|REBAR|CRANE|HOIST,CR=GANTRY|REBAR|CRANE|HOIST,RTG=GANTRY|REBAR|CRANE|HOIST,"
                    + "TIP=TIPPER,VEH=LOADING|VEHICLE|GATE|HANDOVER,BC=LOADING|VEHICLE|GATE|HANDOVER|REBAR,"
                    + "BS=SILO|LOADING,SILO=SILO|LOADING";

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate scopedJdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final CollisionRepository collisionRepository;
    private final long reviewWindowBeforeSeconds;
    private final long reviewWindowAfterSeconds;
    private final Map<String, List<String>> deviceAreaPrefixMap;
    private final String mediaGatewayBaseUrl;
    private final long streamUrlTtlSeconds;
    private final String mediaGatewayProjectId;
    private final String mediaGatewayRegionId;
    /** CAD 摄像头锚点（db/interlock/<坐标版本>.json 的 cameras）。 */
    private final JsonNode cadCameras;
    /** CAD 首联设备映射（用于 deviceCode -> zone_code 反查）。 */
    private final JsonNode cadDevices;
    @Autowired(required = false)
    private SysEffectiveConfigClient sysEffectiveConfigClient;
    @Autowired(required = false)
    private DtsVideoGatewayClient dtsVideoGatewayClient;

    @Autowired
    public VideoSegmentService(@Autowired(required = false) JdbcTemplate jdbc,
                               ObjectMapper mapper,
                               Clock clock,
                               @Value("${app.dts-integration.coordinate-version:CAD-ZSB-V1.1}") String coordinateVersion,
                               @Autowired(required = false) CollisionRepository collisionRepository,
                               @Value("${app.video.review-window-before-seconds:15}") long reviewWindowBeforeSeconds,
                               @Value("${app.video.review-window-after-seconds:30}") long reviewWindowAfterSeconds,
                               @Value("${app.video.device-area-prefix-map:" + DEFAULT_DEVICE_AREA_PREFIX_MAP + "}") String deviceAreaPrefixMapRaw,
                               @Value("${app.video.media-gateway-base-url:}") String mediaGatewayBaseUrl,
                               @Value("${app.video.stream-url-ttl-seconds:300}") long streamUrlTtlSeconds,
                               @Value("${app.video.media-gateway-project-id:" + SHEN_TIE_PROJECT + "}") String mediaGatewayProjectId,
                               @Value("${app.video.media-gateway-region-id:" + SHEN_TIE_REGION + "}") String mediaGatewayRegionId) {
        this.jdbc = jdbc;
        this.scopedJdbc = jdbc == null ? null : new ScsScopedJdbcTemplate(new NamedParameterJdbcTemplate(jdbc));
        this.mapper = mapper;
        this.clock = clock;
        this.collisionRepository = collisionRepository;
        this.reviewWindowBeforeSeconds = Math.max(0L, reviewWindowBeforeSeconds);
        this.reviewWindowAfterSeconds = Math.max(0L, reviewWindowAfterSeconds);
        this.deviceAreaPrefixMap = parseDeviceAreaPrefixMap(deviceAreaPrefixMapRaw);
        this.mediaGatewayBaseUrl = sanitizeGatewayBaseUrl(mediaGatewayBaseUrl);
        this.streamUrlTtlSeconds = Math.max(30L, Math.min(streamUrlTtlSeconds, 3600L));
        this.mediaGatewayProjectId = isBlank(mediaGatewayProjectId) ? SHEN_TIE_PROJECT : mediaGatewayProjectId.trim();
        this.mediaGatewayRegionId = isBlank(mediaGatewayRegionId) ? SHEN_TIE_REGION : mediaGatewayRegionId.trim();
        JsonNode loadedCameras = null;
        JsonNode loadedDevices = null;
        try {
            String version = (coordinateVersion == null || coordinateVersion.isBlank())
                    ? "CAD-ZSB-V1.1" : coordinateVersion.trim();
            try (var input = new ClassPathResource("db/interlock/" + version + ".json").getInputStream()) {
                JsonNode root = mapper.readTree(input);
                loadedCameras = root.path("cameras");
                loadedDevices = root.path("pilot_stage1_equipment_and_interlocks").path("devices");
            }
        } catch (Exception ex) {
            log.warn("CAD 摄像头锚点加载失败，复盘兜底将不可用: {}", ex.getMessage());
        }
        this.cadCameras = loadedCameras == null ? mapper.createArrayNode() : loadedCameras;
        this.cadDevices = loadedDevices == null ? mapper.createArrayNode() : loadedDevices;
    }

    /** 兼容既有 10 参构造（网关绑定场站默认 PROJECT_B / SHEN_TIE）。 */
    public VideoSegmentService(JdbcTemplate jdbc, ObjectMapper mapper, Clock clock, String coordinateVersion,
                               CollisionRepository collisionRepository, long reviewWindowBeforeSeconds,
                               long reviewWindowAfterSeconds, String deviceAreaPrefixMapRaw,
                               String mediaGatewayBaseUrl, long streamUrlTtlSeconds) {
        this(jdbc, mapper, clock, coordinateVersion, collisionRepository,
                reviewWindowBeforeSeconds, reviewWindowAfterSeconds, deviceAreaPrefixMapRaw,
                mediaGatewayBaseUrl, streamUrlTtlSeconds, SHEN_TIE_PROJECT, SHEN_TIE_REGION);
    }

    /** 兼容既有 8 参构造。 */
    public VideoSegmentService(JdbcTemplate jdbc, ObjectMapper mapper, Clock clock, String coordinateVersion,
                               CollisionRepository collisionRepository, long reviewWindowBeforeSeconds,
                               long reviewWindowAfterSeconds, String deviceAreaPrefixMapRaw) {
        this(jdbc, mapper, clock, coordinateVersion, collisionRepository,
                reviewWindowBeforeSeconds, reviewWindowAfterSeconds, deviceAreaPrefixMapRaw, "", 300L);
    }

    /** 兼容既有单元测试的 4 参构造。 */
    public VideoSegmentService(JdbcTemplate jdbc, ObjectMapper mapper, Clock clock, String coordinateVersion) {
        this(jdbc, mapper, clock, coordinateVersion, null, 15L, 30L, DEFAULT_DEVICE_AREA_PREFIX_MAP, "", 300L);
    }

    /** 单个视频片段描述（向后兼容既有 /api/v1/video/segments）。 */
    public record VideoSegment(String systemCode, String cameraCode, String cameraName, String deviceCode,
                               String areaCode, String startTime, String endTime, String streamUrl,
                               boolean playbackAvailable, String sourceStatus, String fallbackHint,
                               boolean attributionFallback) {}

    /** 查询结果。lookupElapsedMs 用于证明"点设备调视频 ≤3s"指标。 */
    public record VideoSegmentResult(List<VideoSegment> segments, long lookupElapsedMs, List<String> warnings,
                                     String systemCode, String queriedAt) {}

    // ==================== 契约三（SYS-E-12）标准只读 DTO ====================

    /** CAM_META：摄像头点位元数据（绝不含明文账密或裸 RTSP 凭据；向后兼容保留全部原有字段，增量补充动态标定元数据）。 */
    public record VideoCameraMeta(
            String cameraId,
            String cameraCode,
            String name,
            String sourceSystem,
            String externalChannelId,
            String areaCode,
            String locationName,
            boolean online,
            List<String> supportedProfiles,
            List<String> supportedProtocols,
            String codec,
            Double cadX,
            Double cadY,
            Double cadZ,
            Double headingDeg,
            Double pitchDeg,
            Double fovDeg,
            Double rangeM,
            boolean attributionFallback,
            String nameZh,
            String nameEn,
            List<String> deviceCodes,
            Boolean enabled,
            String calibrationStatus) {
        /** 兼容既有 19 参构造。 */
        public VideoCameraMeta(
                String cameraId,
                String cameraCode,
                String name,
                String sourceSystem,
                String externalChannelId,
                String areaCode,
                String locationName,
                boolean online,
                List<String> supportedProfiles,
                List<String> supportedProtocols,
                String codec,
                Double cadX,
                Double cadY,
                Double cadZ,
                Double headingDeg,
                Double pitchDeg,
                Double fovDeg,
                Double rangeM,
                boolean attributionFallback) {
            this(cameraId, cameraCode, name, sourceSystem, externalChannelId, areaCode, locationName, online,
                    supportedProfiles, supportedProtocols, codec, cadX, cadY, cadZ, headingDeg, pitchDeg,
                    fovDeg, rangeM, attributionFallback,
                    name, null, List.of(), Boolean.TRUE,
                    (cadX != null && cadY != null) ? CALIBRATION_CALIBRATED : CALIBRATION_PENDING);
        }
    }

    /** CAM_META 响应包装（同时提供 cameras 与 items，兼容标准调用与通用列表解包）。 */
    public record VideoCameraListResult(
            String systemCode,
            String projectId,
            String regionId,
            int total,
            List<VideoCameraMeta> cameras,
            List<VideoCameraMeta> items,
            long lookupElapsedMs,
            List<String> warnings,
            String queriedAt) {}

    /** CAM_LINK：实时流地址签发结果（未绑流时 playUrl 显式序列化为 null，protocol="UNBOUND"）。 */
    public record LiveStreamResult(
            String systemCode,
            String cameraCode,
            @JsonInclude(JsonInclude.Include.ALWAYS) String playUrl,
            String protocol,
            String profile,
            String codec,
            Integer width,
            Integer height,
            Integer bitrateKbps,
            String expiresAt,
            String sessionId,
            String status,
            String fallbackHint) {}

    /** VIDEO_CLIP：单条录像分段元数据。 */
    public record RecordingSegment(
            String cameraId,
            String clipId,
            String startTime,
            String endTime,
            String profile,
            String codec,
            Long sizeBytes,
            String type) {}

    /** VIDEO_CLIP：历史录像检索结果。 */
    public record VideoRecordingListResult(
            String systemCode,
            String cameraCode,
            String startTime,
            String endTime,
            String streamType,
            List<RecordingSegment> segments,
            List<String> warnings,
            String queriedAt) {}

    /** VIDEO_CLIP：历史回放流签发结果（未接流时 playUrl 显式为 null，status="RECORDING_GAP"）。 */
    public record PlaybackUrlResult(
            String playbackId,
            String systemCode,
            String cameraCode,
            @JsonInclude(JsonInclude.Include.ALWAYS) String playUrl,
            String format,
            long durationSec,
            long startOffsetSec,
            boolean seekable,
            boolean speedSupported,
            String expiresAt,
            String status,
            String fallbackHint,
            String clipId,
            Long windowStartOffsetSec) {
        /** 兼容既有 12 参构造。 */
        public PlaybackUrlResult(
                String playbackId,
                String systemCode,
                String cameraCode,
                String playUrl,
                String format,
                long durationSec,
                long startOffsetSec,
                boolean seekable,
                boolean speedSupported,
                String expiresAt,
                String status,
                String fallbackHint) {
            this(playbackId, systemCode, cameraCode, playUrl, format, durationSec, startOffsetSec,
                    seekable, speedSupported, expiresAt, status, fallbackHint, null, null);
        }
    }

    private record EffectiveScope(String projectId, String regionId) {}

    private record LedgerLoadOutcome(boolean ledgerAvailable, boolean attributionChecked,
                                     List<Map<String, Object>> rows) {}

    private record ResolvedCameraEntry(
            VideoCameraMeta meta,
            String cadZone,
            String edgeCode,
            boolean hasBoundStream,
            String ownerProjectId,
            String ownerRegionId,
            boolean gatewaySiteOwned) {}

    private record CameraResolution(
            boolean authorized,
            VideoCameraMeta meta,
            boolean hasBoundStream,
            String ownerProjectId,
            String ownerRegionId,
            boolean gatewaySiteOwned) {
        static CameraResolution unauthorized() {
            return new CameraResolution(false, null, false, null, null, false);
        }
    }

    // ==================== 既有 /api/v1/video/segments（100% 保留兼容） ====================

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

    // ==================== 契约三：4 个标准只读接口（SYS-E-12） ====================

    /**
     * 1. CAM_META：查询摄像头点位元数据，支持按 areaCode 与 deviceCode 反查就近摄像头。
     * 融合 {@code device_camera}（经 {@link ScsScopedJdbcTemplate} 租户隔离）与 {@code CAD-ZSB-V1.1.json} 三维锚点。
     */
    public VideoCameraListResult listCameras(String systemCode, String projectId, String regionId,
                                             String areaCode, String deviceCode) {
        long started = System.nanoTime();
        String sys = validateOptionalCode(systemCode, VideoSegmentQuery.DEFAULT_SYSTEM_CODE, "systemCode");
        String reqProject = validateOptionalCode(projectId, null, "projectId");
        String reqRegion = validateOptionalCode(regionId, null, "regionId");
        String reqArea = validateOptionalAreaCode(areaCode);
        String mappedReqArea = mapChineseAreaToCode(reqArea);
        String reqDevice = validateOptionalCode(deviceCode, null, "deviceCode");

        List<String> warnings = new ArrayList<>();
        UserContext ctx = ScsCentralScope.current();
        if (hasDeniedOrEmptyScope(ctx)) {
            return emptyCameraResult(sys, null, null, started, List.of("当前作用域禁止访问监控点位"));
        }

        // 受限租户校验：不得通过篡改 query projectId/regionId 探测其他租户摄像头
        if (ctx != null && !ctx.global() && !scopeAllowsRequest(ctx, reqProject, reqRegion)) {
            EffectiveScope defaultScope = resolveEffectiveScope(ctx, null, null);
            return emptyCameraResult(sys, defaultScope.projectId(), defaultScope.regionId(),
                    started, List.of("请求项目/区域不在当前授权作用域内"));
        }

        EffectiveScope effScope = resolveEffectiveScope(ctx, reqProject, reqRegion);
        String effProject = effScope.projectId();
        String effRegion = effScope.regionId();
        boolean shenTie = isShenTieBaseline(ctx, effScope, reqProject, reqRegion);
        List<ResolvedCameraEntry> allEntries = loadMergedAuthorizedCameras(sys, ctx, effScope, reqProject, reqRegion, warnings);

        List<ResolvedCameraEntry> filtered = allEntries;
        if (reqArea != null) {
            filtered = filtered.stream()
                    .filter(e -> areaMatchesFilter(reqArea, mappedReqArea,
                            e.meta().areaCode(), e.cadZone(), e.meta().name(), e.meta().nameEn()))
                    .toList();
        }
        if (reqDevice != null) {
            String upperDevice = reqDevice.toUpperCase(Locale.ROOT);
            // 优先精确命中 SYS mappingsJson 中的 deviceCodes[] 或 cameraCode（如 BC-07 -> CAM-04）
            List<ResolvedCameraEntry> exactMatches = filtered.stream()
                    .filter(e -> upperDevice.equals(e.meta().cameraCode().toUpperCase(Locale.ROOT))
                            || (e.meta().deviceCodes() != null && e.meta().deviceCodes().stream()
                                    .anyMatch(d -> upperDevice.equalsIgnoreCase(d))))
                    .toList();
            if (!exactMatches.isEmpty()) {
                filtered = exactMatches;
            } else {
                String deviceArea = resolveDeviceArea(reqDevice, shenTie);
                filtered = filtered.stream()
                        .filter(e -> deviceMatches(reqDevice, deviceArea, e.meta().cameraCode(),
                                e.meta().name(), e.meta().areaCode(), e.edgeCode())
                                || (e.cadZone() != null && deviceMatches(reqDevice, deviceArea, e.meta().cameraCode(),
                                        e.meta().name(), e.cadZone(), e.edgeCode())))
                        .toList();
            }
        }

        List<VideoCameraMeta> cameras = filtered.stream().map(ResolvedCameraEntry::meta).toList();
        long elapsedMs = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        List<VideoCameraMeta> immutable = List.copyOf(cameras);
        return new VideoCameraListResult(sys, effProject, effRegion, immutable.size(),
                immutable, immutable, elapsedMs, List.copyOf(warnings),
                OffsetDateTime.now(clock.withZone(SHANGHAI)).toString());
    }

    /**
     * 2. CAM_LINK：获取实时流播放地址（兼容既有 4 参调用）。
     */
    public LiveStreamResult issueLiveUrl(String systemCode, String cameraCode, String profile, String protocol) {
        return issueLiveUrl(systemCode, cameraCode, profile, protocol, null, null);
    }

    /**
     * 2. CAM_LINK：获取实时流播放地址（支持可选 projectId / regionId 显式作用域下推与防跨租户探测）。
     * 未配置流媒体网关或点位无真实流时诚实返回 {@code playUrl=null, protocol="UNBOUND"}；
     * 严禁在返回 URL 中拼接摄像头明文账号密码或长期密钥。
     */
    public LiveStreamResult issueLiveUrl(String systemCode, String cameraCode, String profile, String protocol,
                                         String projectId, String regionId) {
        String sys = validateOptionalCode(systemCode, VideoSegmentQuery.DEFAULT_SYSTEM_CODE, "systemCode");
        String cam = validateRequiredCode(cameraCode, "cameraCode");
        String reqProject = validateOptionalCode(projectId, null, "projectId");
        String reqRegion = validateOptionalCode(regionId, null, "regionId");

        UserContext ctx = ScsCentralScope.current();
        if (hasDeniedOrEmptyScope(ctx)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE_MISMATCH", "当前作用域禁止访问监控实时流");
        }
        if (ctx != null && !ctx.global() && !scopeAllowsRequest(ctx, reqProject, reqRegion)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE_MISMATCH", "请求项目/区域不在当前授权作用域内");
        }
        EffectiveScope effScope = resolveEffectiveScope(ctx, reqProject, reqRegion);
        boolean shenTie = isShenTieBaseline(ctx, effScope, reqProject, reqRegion);
        EffectiveScope sysScope = resolveSysConfigScope(ctx, effScope, shenTie);

        String resolvedProfile = resolveProfile(profile, sysScope.projectId(), sysScope.regionId());
        String resolvedProtocol = resolveProtocol(protocol, sysScope.projectId(), sysScope.regionId());

        CameraResolution resolution = resolveAuthorizedCamera(cam, sys, ctx, effScope, reqProject, reqRegion);
        if (!resolution.authorized()) {
            throw ApiException.notFound("摄像头不存在或不在当前授权范围: " + cam);
        }

        Instant now = clock.instant();
        Instant expiresAt = now.plusSeconds(streamUrlTtlSeconds);
        String sessionId = "live-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String expiresIso = OffsetDateTime.ofInstant(expiresAt, SHANGHAI).toString();

        String browserLiveBase = resolveBrowserSafeGatewayBase();
        if (!browserLiveBase.isEmpty() && resolution.meta().online() && resolution.hasBoundStream()) {
            String playUrl = buildGatewayLiveUrl(browserLiveBase, resolution.meta().cameraCode(), resolvedProfile,
                    resolvedProtocol, sessionId, expiresAt.getEpochSecond());
            boolean isMain = "MAIN".equals(resolvedProfile);
            return new LiveStreamResult(
                    sys,
                    resolution.meta().cameraCode(),
                    playUrl,
                    resolvedProtocol,
                    resolvedProfile,
                    "H264",
                    isMain ? 1920 : 1280,
                    isMain ? 1080 : 720,
                    isMain ? 4000 : 2000,
                    expiresIso,
                    sessionId,
                    "READY",
                    null);
        }

        return new LiveStreamResult(
                sys,
                resolution.meta().cameraCode(),
                null,
                "UNBOUND",
                resolvedProfile,
                "H264",
                null,
                null,
                null,
                expiresIso,
                sessionId,
                "UNBOUND",
                NO_STREAM_HINT);
    }

    /**
     * 3. VIDEO_CLIP（检索分段，兼容既有 5 参调用）。
     */
    public VideoRecordingListResult searchRecordings(String systemCode, String cameraCode,
                                                     String startTime, String endTime, String streamType) {
        return searchRecordings(systemCode, cameraCode, startTime, endTime, streamType, null, null);
    }

    /**
     * 3. VIDEO_CLIP（检索分段）：按摄像头编号 + 起止时间检索历史录像分段（只读），支持可选 projectId / regionId。
     * 仅当有效请求作用域与命中相机均明确归属网关绑定场站时才外呼 DTS 切片网关；异租户同名机位诚实降级为空列表，绝不穿透。
     */
    public VideoRecordingListResult searchRecordings(String systemCode, String cameraCode,
                                                     String startTime, String endTime, String streamType,
                                                     String projectId, String regionId) {
        String sys = validateOptionalCode(systemCode, VideoSegmentQuery.DEFAULT_SYSTEM_CODE, "systemCode");
        String cam = validateRequiredCode(cameraCode, "cameraCode");
        String reqProject = validateOptionalCode(projectId, null, "projectId");
        String reqRegion = validateOptionalCode(regionId, null, "regionId");
        OffsetDateTime from = parseRequiredTimestamp(startTime, "startTime");
        OffsetDateTime to = parseRequiredTimestamp(endTime, "endTime");
        if (from.isAfter(to)) {
            throw ApiException.badRequest("开始时间 startTime 不能晚于结束时间 endTime");
        }
        if (Duration.between(from, to).compareTo(MAX_RECORDING_QUERY_SPAN) > 0) {
            throw ApiException.badRequest("单次历史录像查询时间跨度不能超过 24 小时");
        }
        String resolvedStreamType = resolveRecordingStreamType(streamType);

        UserContext ctx = ScsCentralScope.current();
        if (hasDeniedOrEmptyScope(ctx)) {
            return new VideoRecordingListResult(sys, cam, from.toString(), to.toString(), resolvedStreamType,
                    List.of(), List.of("当前作用域禁止访问历史录像"),
                    OffsetDateTime.now(clock.withZone(SHANGHAI)).toString());
        }
        if (ctx != null && !ctx.global() && !scopeAllowsRequest(ctx, reqProject, reqRegion)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE_MISMATCH", "请求项目/区域不在当前授权作用域内");
        }
        EffectiveScope effScope = resolveEffectiveScope(ctx, reqProject, reqRegion);
        CameraResolution resolution = resolveAuthorizedCamera(cam, sys, ctx, effScope, reqProject, reqRegion);
        if (!resolution.authorized()) {
            throw ApiException.notFound("摄像头不存在或不在当前授权范围: " + cam);
        }

        if (canCallDtsGateway(ctx, effScope, resolution)) {
            String gwProject = !isBlank(effScope.projectId()) ? effScope.projectId() : resolution.ownerProjectId();
            String gwRegion = !isBlank(effScope.regionId()) ? effScope.regionId() : resolution.ownerRegionId();
            DtsVideoGatewayClient.GatewayRecordingsResult gw = dtsVideoGatewayClient.searchRecordings(
                    sys, resolution.meta().cameraCode(), from.toString(), to.toString(),
                    resolvedStreamType, gwProject, gwRegion);
            List<String> warnings = new ArrayList<>();
            if ((!gw.reachable() || gw.segments().isEmpty()) && !isBlank(gw.note())) {
                warnings.add(gw.note());
            } else if (!gw.reachable()) {
                warnings.add(NO_RECORDING_HINT);
            }
            return new VideoRecordingListResult(
                    sys,
                    resolution.meta().cameraCode(),
                    from.toString(),
                    to.toString(),
                    resolvedStreamType,
                    gw.segments(),
                    List.copyOf(warnings),
                    OffsetDateTime.now(clock.withZone(SHANGHAI)).toString());
        }

        String degradedNote = (dtsVideoGatewayClient != null && dtsVideoGatewayClient.isConfigured())
                ? "当前场站未绑定集中只读录像切片网关，已诚实降级为空列表"
                : NO_RECORDING_HINT;
        return new VideoRecordingListResult(
                sys,
                resolution.meta().cameraCode(),
                from.toString(),
                to.toString(),
                resolvedStreamType,
                List.of(),
                List.of(degradedNote),
                OffsetDateTime.now(clock.withZone(SHANGHAI)).toString());
    }

    /**
     * 4. VIDEO_CLIP（签发回放流，兼容既有 6 参调用）。
     */
    public PlaybackUrlResult issuePlaybackUrl(String systemCode, String cameraCode,
                                              String startTime, String endTime,
                                              String format, String clipId) {
        return issuePlaybackUrl(systemCode, cameraCode, startTime, endTime, format, clipId, null, null, null);
    }

    /**
     * 4. VIDEO_CLIP（签发回放流，兼容既有 7 参调用）。
     */
    public PlaybackUrlResult issuePlaybackUrl(String systemCode, String cameraCode,
                                              String startTime, String endTime,
                                              String format, String clipId, String targetTime) {
        return issuePlaybackUrl(systemCode, cameraCode, startTime, endTime, format, clipId, targetTime, null, null);
    }

    /**
     * 4. VIDEO_CLIP（签发回放流）：按摄像头编号 + 起止时间（或 targetTime）签发只读回放流地址，支持可选 projectId / regionId。
     * 仅当有效请求作用域与命中相机均明确归属网关绑定场站时才外呼 DTS {@code /api/v1/dts/video/playback-url}；
     * 异租户同名机位、未接流或网关异常时诚实返回 {@code playUrl=null, seekable=false, speedSupported=false, status="RECORDING_GAP"}。
     */
    public PlaybackUrlResult issuePlaybackUrl(String systemCode, String cameraCode,
                                              String startTime, String endTime,
                                              String format, String clipId, String targetTime,
                                              String projectId, String regionId) {
        String sys = validateOptionalCode(systemCode, VideoSegmentQuery.DEFAULT_SYSTEM_CODE, "systemCode");
        String cam = validateRequiredCode(cameraCode, "cameraCode");
        String reqProject = validateOptionalCode(projectId, null, "projectId");
        String reqRegion = validateOptionalCode(regionId, null, "regionId");
        UserContext ctx = ScsCentralScope.current();
        if (hasDeniedOrEmptyScope(ctx)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE_MISMATCH", "当前作用域禁止访问历史录像回放");
        }
        if (ctx != null && !ctx.global() && !scopeAllowsRequest(ctx, reqProject, reqRegion)) {
            throw ApiException.forbidden("FORBIDDEN_SCOPE_MISMATCH", "请求项目/区域不在当前授权作用域内");
        }
        EffectiveScope effScope = resolveEffectiveScope(ctx, reqProject, reqRegion);
        boolean shenTie = isShenTieBaseline(ctx, effScope, reqProject, reqRegion);
        EffectiveScope sysScope = resolveSysConfigScope(ctx, effScope, shenTie);

        OffsetDateTime target = isBlank(targetTime) ? null : parseRequiredTimestamp(targetTime, "targetTime");
        long preSec = effectiveReviewWindowBeforeSeconds(sysScope);
        long postSec = effectiveReviewWindowAfterSeconds(sysScope);
        OffsetDateTime from;
        OffsetDateTime to;
        if (target != null && (isBlank(startTime) || isBlank(endTime))) {
            from = isBlank(startTime) ? target.minusSeconds(preSec) : parseRequiredTimestamp(startTime, "startTime");
            to = isBlank(endTime) ? target.plusSeconds(postSec) : parseRequiredTimestamp(endTime, "endTime");
        } else {
            from = parseRequiredTimestamp(startTime, "startTime");
            to = parseRequiredTimestamp(endTime, "endTime");
        }
        if (from.isAfter(to)) {
            throw ApiException.badRequest("开始时间 startTime 不能晚于结束时间 endTime");
        }
        if (Duration.between(from, to).compareTo(MAX_RECORDING_QUERY_SPAN) > 0) {
            throw ApiException.badRequest("单次历史回放签发时间跨度不能超过 24 小时");
        }
        String resolvedFormat = resolvePlaybackFormat(format);
        String validClipId = validateOptionalClipId(clipId);

        CameraResolution resolution = resolveAuthorizedCamera(cam, sys, ctx, effScope, reqProject, reqRegion);
        if (!resolution.authorized()) {
            throw ApiException.notFound("摄像头不存在或不在当前授权范围: " + cam);
        }

        Instant now = clock.instant();
        Instant expiresAt = now.plusSeconds(streamUrlTtlSeconds);
        String playbackId = "pb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long durationSec = Math.max(0L, Duration.between(from, to).getSeconds());
        String expiresIso = OffsetDateTime.ofInstant(expiresAt, SHANGHAI).toString();

        if (dtsVideoGatewayClient != null && dtsVideoGatewayClient.isConfigured()) {
            if (!canCallDtsGateway(ctx, effScope, resolution)) {
                return new PlaybackUrlResult(
                        playbackId,
                        sys,
                        resolution.meta().cameraCode(),
                        null,
                        resolvedFormat,
                        durationSec,
                        0L,
                        false,
                        false,
                        expiresIso,
                        "RECORDING_GAP",
                        "当前场站未绑定集中只读录像切片网关，暂无可播录像（RECORDING_GAP）",
                        validClipId,
                        null);
            }
            String gwProject = !isBlank(effScope.projectId()) ? effScope.projectId() : resolution.ownerProjectId();
            String gwRegion = !isBlank(effScope.regionId()) ? effScope.regionId() : resolution.ownerRegionId();
            DtsVideoGatewayClient.GatewayPlaybackResult gw = dtsVideoGatewayClient.getPlaybackUrl(
                    sys,
                    resolution.meta().cameraCode(),
                    from.toString(),
                    to.toString(),
                    target == null ? null : target.toString(),
                    validClipId,
                    preSec,
                    postSec,
                    gwProject,
                    gwRegion,
                    durationSec);
            boolean ready = "READY".equalsIgnoreCase(gw.status()) && !isBlank(gw.playUrl());
            return new PlaybackUrlResult(
                    playbackId,
                    sys,
                    resolution.meta().cameraCode(),
                    ready ? gw.playUrl() : null,
                    !isBlank(gw.format()) ? gw.format() : resolvedFormat,
                    gw.durationSec(),
                    ready ? gw.startOffsetSec() : 0L,
                    ready && gw.seekable(),
                    ready && gw.speedSupported(),
                    expiresIso,
                    ready ? "READY" : "RECORDING_GAP",
                    ready ? null : (!isBlank(gw.message()) ? gw.message() : NO_STREAM_HINT),
                    gw.clipId(),
                    ready ? gw.windowStartOffsetSec() : null);
        }

        String browserPlaybackBase = resolveBrowserSafeGatewayBase();
        if (!browserPlaybackBase.isEmpty() && resolution.hasBoundStream() && validClipId != null) {
            String playUrl = buildGatewayPlaybackUrl(browserPlaybackBase, resolution.meta().cameraCode(), validClipId,
                    resolvedFormat, playbackId, expiresAt.getEpochSecond());
            return new PlaybackUrlResult(
                    playbackId,
                    sys,
                    resolution.meta().cameraCode(),
                    playUrl,
                    resolvedFormat,
                    durationSec,
                    0L,
                    true,
                    true,
                    expiresIso,
                    "READY",
                    null,
                    validClipId,
                    null);
        }

        return new PlaybackUrlResult(
                playbackId,
                sys,
                resolution.meta().cameraCode(),
                null,
                resolvedFormat,
                durationSec,
                0L,
                false,
                false,
                expiresIso,
                "RECORDING_GAP",
                NO_STREAM_HINT,
                validClipId,
                null);
    }

    // ==================== 台账查询与租户隔离内部实现 ====================

    /** 台账查询：先探测表与列是否存在，再按实际存在的列通过 ScsScopedJdbcTemplate 执行租户隔离查询。 */
    private List<VideoSegment> fromLedger(VideoSegmentQuery query, List<String> warnings) {
        if (jdbc == null || scopedJdbc == null) {
            warnings.add("未配置数据库连接，摄像头台账不可用，返回空列表");
            return List.of();
        }
        var ctx = ScsCentralScope.current();
        if (hasDeniedOrEmptyScope(ctx)) {
            return List.of();
        }
        LedgerLoadOutcome outcome = loadScopedCameraLedger(query.cameraCode(), query.areaCode(), null, null, warnings);
        if (!outcome.ledgerAvailable()) {
            return List.of();
        }
        String deviceLedgerArea = resolveDeviceLedgerArea(query.deviceCode());
        List<VideoSegment> out = new ArrayList<>();
        for (Map<String, Object> row : outcome.rows()) {
            String code = col(row, "camera_code");
            if (code == null || code.isBlank()) continue;
            String areaCode = col(row, "area_code");
            String cameraName = col(row, "camera_name");
            if (query.deviceCode() != null && !deviceMatches(query.deviceCode(), deviceLedgerArea,
                    code, cameraName, areaCode, col(row, "assigned_edge_code"))) {
                continue;
            }
            boolean attributed = outcome.attributionChecked()
                    && !isBlank(col(row, "project_id"))
                    && !isBlank(col(row, "region_id"))
                    && !isBlank(col(row, "subsystem_code"));
            String start = query.startTime() == null ? null : query.startTime().toString();
            String end = query.endTime() == null ? null : query.endTime().toString();
            String rawRtsp = col(row, "rtsp_url");
            String safeRtsp = sanitizeLegacySegmentStreamUrl(rawRtsp);
            if (!isBlank(rawRtsp) && safeRtsp == null) {
                warnings.add("摄像头 " + code + " 流地址包含明文凭据或格式非法，已屏蔽返回（★安全红线）");
            }
            boolean playable = isBrowserPlayableStreamUrl(safeRtsp);
            String sourceStatus = safeRtsp != null ? SOURCE_ONLINE : SOURCE_NO_STREAM;
            String fallbackHint = playable ? null : (safeRtsp != null ? RTSP_NOT_BROWSER_PLAYABLE_HINT : NO_STREAM_HINT);
            out.add(new VideoSegment(query.systemCode(), code, cameraName,
                    query.deviceCode(), areaCode, start, end,
                    safeRtsp, playable,
                    sourceStatus,
                    fallbackHint,
                    !attributed));
        }
        return out;
    }

    /** 兼容 /segments 与复盘流的凭据防护：严禁透出含明文账密（userInfo/@ 或敏感查询参数）或非法协议的 URL。 */
    static String sanitizeLegacySegmentStreamUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i)) || Character.isISOControl(trimmed.charAt(i))) {
                return null;
            }
        }
        if (trimmed.startsWith("/")) {
            return DtsVideoGatewayClient.isSafeRelativeApiPath(trimmed) ? trimmed : null;
        }
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!ALLOWED_STREAM_SCHEMES.contains(scheme)) {
                return null;
            }
            if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
                return null;
            }
            String authority = uri.getRawAuthority();
            if (authority == null || authority.isBlank() || authority.contains("@")) {
                return null;
            }
            String rawQuery = uri.getRawQuery();
            String decodedQuery = uri.getQuery();
            String rawFragment = uri.getRawFragment();
            if (!DtsVideoGatewayClient.isSafeDecodedQueryOrFragment(rawQuery)
                    || !DtsVideoGatewayClient.isSafeDecodedQueryOrFragment(rawFragment)
                    || (decodedQuery != null && SENSITIVE_QUERY_PARAM.matcher(decodedQuery).find())
                    || (uri.getFragment() != null && SENSITIVE_QUERY_PARAM.matcher(uri.getFragment()).find())) {
                return null;
            }
            return trimmed;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /** 仅 http://、https:// 或站内安全相对路径（/...）可由浏览器 <video> / H5 播放器直接拉流。 */
    static boolean isBrowserPlayableStreamUrl(String sanitizedUrl) {
        if (sanitizedUrl == null || sanitizedUrl.isBlank()) {
            return false;
        }
        if (sanitizedUrl.startsWith("/")) {
            return !sanitizedUrl.startsWith("//");
        }
        try {
            URI uri = URI.create(sanitizedUrl);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            return BROWSER_PLAYABLE_SCHEMES.contains(scheme);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private LedgerLoadOutcome loadScopedCameraLedger(String cameraCode, String areaCode,
                                                     String projectId, String regionId,
                                                     List<String> warnings) {
        if (jdbc == null || scopedJdbc == null) {
            warnings.add("未配置数据库连接，摄像头台账不可用，返回空列表");
            return new LedgerLoadOutcome(false, false, List.of());
        }
        var ctx = ScsCentralScope.current();
        if (hasDeniedOrEmptyScope(ctx)) {
            return new LedgerLoadOutcome(true, true, List.of());
        }
        String table = ScsDatabaseSchemas.legacyTable("device_camera");
        String schema = ScsDatabaseSchemas.legacy();
        Set<String> columns = existingColumns(schema, "device_camera");
        if (columns.isEmpty()) {
            warnings.add("摄像头台账表 " + table + " 不存在或不可见，返回空列表");
            return new LedgerLoadOutcome(false, false, List.of());
        }
        boolean hasAttribution = columns.contains("project_id")
                && columns.contains("region_id")
                && columns.contains("subsystem_code");
        if (!hasAttribution && ((ctx != null && !ctx.global()) || projectId != null || regionId != null)) {
            warnings.add("摄像头台账缺少归属列（project_id / region_id / subsystem_code），当前租户或项目区域查询拒绝返回未归属摄像头与流地址");
            return new LedgerLoadOutcome(true, false, List.of());
        }
        List<String> select = new ArrayList<>();
        for (String candidate : List.of("camera_code", "camera_name", "area_code", "rtsp_url", "health_code",
                "is_deleted", "project_id", "region_id", "subsystem_code", "assigned_edge_code",
                "external_channel_id")) {
            if (columns.contains(candidate)) select.add(candidate);
        }
        if (!select.contains("camera_code")) {
            warnings.add("摄像头台账缺少 camera_code 列，返回空列表");
            return new LedgerLoadOutcome(true, hasAttribution, List.of());
        }
        List<String> predicates = new ArrayList<>();
        Map<String, Object> params = new LinkedHashMap<>();
        if (columns.contains("is_deleted")) {
            predicates.add("COALESCE(is_deleted, false) = false");
        }
        if (cameraCode != null) {
            predicates.add("UPPER(camera_code) = :cameraCode");
            params.put("cameraCode", cameraCode.toUpperCase(Locale.ROOT));
        }
        if (areaCode != null && columns.contains("area_code")) {
            String mappedArea = mapChineseAreaToCode(areaCode);
            if (mappedArea != null && !mappedArea.equalsIgnoreCase(areaCode)) {
                predicates.add("(UPPER(area_code) = :areaCode OR UPPER(area_code) = :mappedAreaCode)");
                params.put("areaCode", areaCode.toUpperCase(Locale.ROOT));
                params.put("mappedAreaCode", mappedArea.toUpperCase(Locale.ROOT));
            } else {
                predicates.add("UPPER(area_code) = :areaCode");
                params.put("areaCode", areaCode.toUpperCase(Locale.ROOT));
            }
        }
        if (hasAttribution && projectId != null) {
            predicates.add("UPPER(project_id) = :projectId");
            params.put("projectId", projectId.toUpperCase(Locale.ROOT));
        }
        if (hasAttribution && regionId != null) {
            predicates.add("UPPER(region_id) = :regionId");
            params.put("regionId", regionId.toUpperCase(Locale.ROOT));
        }
        String sql = "SELECT " + String.join(", ", select) + " FROM " + table
                + (predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates))
                + " ORDER BY camera_code LIMIT 200";
        List<Map<String, Object>> rows;
        try {
            rows = scopedJdbc.queryForList(sql, params);
        } catch (Exception ex) {
            warnings.add("摄像头台账读取失败，返回空列表：" + ex.getMessage());
            return new LedgerLoadOutcome(true, hasAttribution, List.of());
        }
        if (!hasAttribution) {
            warnings.add("摄像头台账缺少 project_id / region_id / subsystem_code 归属列，已按无归属处理（仅供复盘兜底展示）");
        }
        return new LedgerLoadOutcome(true, hasAttribution, rows);
    }

    private SysEffectiveConfigClient.VideoDynamicConfig loadRemoteSysDynamicConfig(
            String sysProject, String sysRegion) {
        if (sysEffectiveConfigClient == null || !sysEffectiveConfigClient.isConfigured()) {
            return null;
        }
        SysEffectiveConfigClient.VideoDynamicConfig cfg =
                sysEffectiveConfigClient.videoDynamicConfig(sysProject, sysRegion);
        if (cfg == null) {
            return null;
        }
        boolean sysBacked = "SYS".equals(cfg.source())
                || SysEffectiveConfigClient.SOURCE_DEGRADED_LAST_KNOWN_GOOD.equals(cfg.source());
        if (!sysBacked || (!cfg.totalCountFromRemote() && !cfg.mappingsFromRemote())) {
            return null;
        }
        return cfg;
    }

    /**
     * 严格拆分 totalCount / mappingsJson 的作用域覆盖判定：
     * <ul>
     *   <li>沈铁基线（{@code shenTie=true}）：只要 SYS 远端下发即可生效；</li>
     *   <li>非沈铁作用域（{@code !shenTie}）：仅当该键自身为 {@code REGION_SYSTEM} 覆盖，
     *       或非 {@code PROJECT_B} 的 {@code PROJECT} 级覆盖时才生效——彻底杜绝单改 {@code totalCount}
     *       带入 {@code GLOBAL} 沈铁机位清单，也杜绝 {@code PROJECT_B} 的 {@code PROJECT} 级配置污染 {@code PROJECT_B/XIZANG_TIE}。</li>
     * </ul>
     */
    private static boolean canApplyDynamicKeyForScope(
            boolean shenTie, String effProject, boolean fromRemote, String scopeKind) {
        if (!fromRemote) {
            return false;
        }
        if (shenTie) {
            return true;
        }
        if ("REGION_SYSTEM".equalsIgnoreCase(scopeKind)) {
            return true;
        }
        return "PROJECT".equalsIgnoreCase(scopeKind)
                && !isBlank(effProject)
                && !SHEN_TIE_PROJECT.equalsIgnoreCase(effProject);
    }

    /**
     * 统一合并当前授权作用域下的摄像头台账：
     * <ol>
     *   <li>SYS {@code video.camera.mappingsJson} 优先（仅当该键具备当前作用域授权时消费）；</li>
     *   <li>{@code device_camera} 隔离台账与 {@code CAD-ZSB-V1.1.json} 补充在线状态、三维锚点与兜底点位；</li>
     *   <li>超出已标定清单的动态路数（仅当 {@code totalCount} 具备当前作用域授权时扩容）自动补齐占位并标
     *       {@code PENDING_CALIBRATION}（{@code online=false}）。</li>
     * </ol>
     */
    private List<ResolvedCameraEntry> loadMergedAuthorizedCameras(
            String sys, UserContext ctx, EffectiveScope effScope, String reqProject, String reqRegion, List<String> warnings) {
        String effProject = effScope.projectId();
        boolean shenTie = isShenTieBaseline(ctx, effScope, reqProject, reqRegion);
        EffectiveScope sysScope = resolveSysConfigScope(ctx, effScope, shenTie);
        boolean allowCadLookup = shenTie || ctx == null || ctx.global()
                || (ctx.activeScope() != null && ctx.activeScope().stream().anyMatch(
                        t -> SHEN_TIE_PROJECT.equalsIgnoreCase(t.projectId())
                                && SHEN_TIE_REGION.equalsIgnoreCase(t.regionId())));
        Map<String, JsonNode> cadById = allowCadLookup ? cadCameraIndex() : Map.of();

        LedgerLoadOutcome ledger = loadScopedCameraLedger(null, null, reqProject, reqRegion, warnings);
        SysEffectiveConfigClient.VideoDynamicConfig dyn =
                loadRemoteSysDynamicConfig(sysScope.projectId(), sysScope.regionId());
        boolean useMappings = dyn != null && canApplyDynamicKeyForScope(
                shenTie, effProject, dyn.mappingsFromRemote(), dyn.mappingsScopeKind());
        boolean useTotalCount = dyn != null && canApplyDynamicKeyForScope(
                shenTie, effProject, dyn.totalCountFromRemote(), dyn.totalCountScopeKind());

        List<ResolvedCameraEntry> merged = new ArrayList<>();
        if (!useMappings && !useTotalCount) {
            if (ledger.ledgerAvailable()) {
                for (Map<String, Object> row : ledger.rows()) {
                    ResolvedCameraEntry entry = entryFromLedgerRow(row, sys, ledger.attributionChecked(), shenTie, cadById);
                    if (entry != null) merged.add(entry);
                }
            } else if (shenTie) {
                for (JsonNode anchor : cadCameras) {
                    ResolvedCameraEntry entry = entryFromCadAnchor(anchor, sys);
                    if (entry != null) merged.add(entry);
                }
            }
            return merged;
        }

        Map<String, Map<String, Object>> ledgerByCode = new LinkedHashMap<>();
        if (ledger.ledgerAvailable()) {
            for (Map<String, Object> row : ledger.rows()) {
                String code = col(row, "camera_code");
                if (isBlank(code)) {
                    continue;
                }
                String upper = code.trim().toUpperCase(Locale.ROOT);
                Map<String, Object> existing = ledgerByCode.get(upper);
                if (existing == null) {
                    ledgerByCode.put(upper, row);
                } else if (shenTie && ledger.attributionChecked()
                        && SHEN_TIE_PROJECT.equalsIgnoreCase(col(row, "project_id"))
                        && SHEN_TIE_REGION.equalsIgnoreCase(col(row, "region_id"))) {
                    ledgerByCode.put(upper, row);
                }
            }
        }

        String dynamicOwnerProject = !isBlank(sysScope.projectId()) ? sysScope.projectId() : null;
        String dynamicOwnerRegion = !isBlank(sysScope.regionId()) ? sysScope.regionId() : null;
        Set<String> seen = new LinkedHashSet<>();

        // 1) SYS video.camera.mappingsJson 优先（仅当 mappingsJson 自身获得当前作用域覆盖授权）
        if (useMappings) {
            for (SysEffectiveConfigClient.VideoCameraMapping mp : dyn.mappings()) {
                String code = mp.cameraCode();
                if (isBlank(code) || !seen.add(code)) {
                    continue;
                }
                if (!mp.enabled()) {
                    // SYS 显式停用的机位不对外展示，且不再被 DB/CAD 重新回填
                    continue;
                }
                Map<String, Object> row = ledgerByCode.get(code);
                String ownerProject = (row != null && ledger.attributionChecked())
                        ? blankToNull(col(row, "project_id")) : dynamicOwnerProject;
                String ownerRegion = (row != null && ledger.attributionChecked())
                        ? blankToNull(col(row, "region_id")) : dynamicOwnerRegion;
                boolean rowIsShenTie = row != null
                        ? (ledger.attributionChecked()
                                ? (SHEN_TIE_PROJECT.equalsIgnoreCase(ownerProject)
                                        && SHEN_TIE_REGION.equalsIgnoreCase(ownerRegion))
                                : shenTie)
                        : shenTie;
                JsonNode cad = rowIsShenTie ? cadById.get(code) : null;
                String cadZone = cad == null ? null : blankToNull(cad.path("zone_code").asText(null));
                String cadName = cad == null ? null : blankToNull(cad.path("name").asText(null));
                String rowName = row == null ? null : col(row, "camera_name");
                String rowArea = row == null ? null : col(row, "area_code");
                String edgeCode = row == null ? null : col(row, "assigned_edge_code");
                String extChannel = row == null ? null : blankToNull(col(row, "external_channel_id"));
                boolean online = row != null && "ONLINE".equalsIgnoreCase(col(row, "health_code"));
                boolean hasBoundStream = row != null && !isBlank(col(row, "rtsp_url"));
                boolean attributed = row != null && ledger.attributionChecked()
                        && !isBlank(ownerProject)
                        && !isBlank(ownerRegion)
                        && !isBlank(col(row, "subsystem_code"));

                String effectiveNameZh = !isBlank(mp.nameZh()) ? mp.nameZh()
                        : (!isBlank(rowName) ? rowName : (cadName != null ? cadName : code));
                String effectiveArea = !isBlank(mp.areaCode()) ? mp.areaCode()
                        : (!isBlank(rowArea) ? rowArea : (cadZone != null ? cadZone : "GENERAL"));
                VideoCameraMeta meta = toCameraMeta(
                        code, effectiveNameZh, mp.nameEn(), mp.deviceCodes(), Boolean.TRUE,
                        sys, extChannel, effectiveArea, online, cad,
                        mp.cadX(), mp.cadY(), mp.cadZ(), !attributed);
                merged.add(new ResolvedCameraEntry(
                        meta, cadZone, edgeCode, hasBoundStream,
                        ownerProject, ownerRegion, matchesGatewaySite(ownerProject, ownerRegion)));
            }
        }

        // 2) 补入 device_camera 隔离台账中尚未覆盖的机位
        if (ledger.ledgerAvailable()) {
            for (Map<String, Object> row : ledger.rows()) {
                String code = col(row, "camera_code");
                if (isBlank(code) || !seen.add(code.trim().toUpperCase(Locale.ROOT))) {
                    continue;
                }
                ResolvedCameraEntry entry = entryFromLedgerRow(row, sys, ledger.attributionChecked(), shenTie, cadById);
                if (entry != null) merged.add(entry);
            }
        }

        // 3) 沈铁基线下，用 CAD-ZSB-V1.1 补齐尚未覆盖的三维标定锚点（无 DB 或总路数扩容时）
        if (shenTie && (!ledger.ledgerAvailable() || (useTotalCount && merged.size() < dyn.totalCount()))) {
            for (JsonNode anchor : cadCameras) {
                String code = anchor.path("camera_id").asText("").trim();
                if (code.isEmpty() || !seen.add(code.toUpperCase(Locale.ROOT))) {
                    continue;
                }
                ResolvedCameraEntry entry = entryFromCadAnchor(anchor, sys);
                if (entry != null) merged.add(entry);
            }
        }

        // 4) 仅当 totalCount 自身具备当前作用域覆盖授权时，才按 totalCount 补齐动态占位槽位
        if (useTotalCount) {
            int targetTotal = dyn.totalCount();
            boolean placeholderGatewayOwned = matchesGatewaySite(dynamicOwnerProject, dynamicOwnerRegion);
            int idx = 1;
            while (merged.size() < targetTotal && idx <= SysEffectiveConfigClient.MAX_VIDEO_CAMERA_TOTAL_COUNT) {
                String slotCode = String.format("CAM-%02d", idx);
                idx++;
                if (!seen.add(slotCode)) {
                    continue;
                }
                String numText = slotCode.substring(4);
                String zh = "扩展监控点位 #" + numText + "（待标定）";
                String en = "Extended Camera " + slotCode + " (Pending Calibration)";
                VideoCameraMeta placeholder = new VideoCameraMeta(
                        slotCode, slotCode, zh, sys, null, "GENERAL", zh,
                        false, DEFAULT_PROFILES, DEFAULT_PROTOCOLS, "H264",
                        null, null, null, null, null, null, null, true,
                        zh, en, List.of(), Boolean.TRUE, CALIBRATION_PENDING);
                merged.add(new ResolvedCameraEntry(
                        placeholder, null, null, false,
                        dynamicOwnerProject, dynamicOwnerRegion, placeholderGatewayOwned));
            }
        }

        return merged;
    }

    private ResolvedCameraEntry entryFromLedgerRow(
            Map<String, Object> row, String sys, boolean attributionChecked,
            boolean shenTie, Map<String, JsonNode> cadById) {
        String code = col(row, "camera_code");
        if (isBlank(code)) return null;
        String rowArea = col(row, "area_code");
        String rowName = col(row, "camera_name");
        String edgeCode = col(row, "assigned_edge_code");
        String rowProject = blankToNull(col(row, "project_id"));
        String rowRegion = blankToNull(col(row, "region_id"));
        boolean rowIsShenTie = attributionChecked
                ? (SHEN_TIE_PROJECT.equalsIgnoreCase(rowProject) && SHEN_TIE_REGION.equalsIgnoreCase(rowRegion))
                : shenTie;
        JsonNode cad = rowIsShenTie ? cadById.get(code.trim().toUpperCase(Locale.ROOT)) : null;
        String cadZone = cad == null ? null : blankToNull(cad.path("zone_code").asText(null));
        String cadName = cad == null ? null : blankToNull(cad.path("name").asText(null));
        String effectiveArea = !isBlank(rowArea) ? rowArea : cadZone;
        String effectiveName = !isBlank(rowName) ? rowName : (cadName != null ? cadName : code);
        boolean online = "ONLINE".equalsIgnoreCase(col(row, "health_code"));
        boolean hasBoundStream = !isBlank(col(row, "rtsp_url"));
        String extChannel = blankToNull(col(row, "external_channel_id"));
        boolean attributed = attributionChecked
                && !isBlank(rowProject)
                && !isBlank(rowRegion)
                && !isBlank(col(row, "subsystem_code"));
        String ownerProject = attributionChecked ? rowProject : null;
        String ownerRegion = attributionChecked ? rowRegion : null;
        VideoCameraMeta meta = toCameraMeta(code, effectiveName, null, List.of(), Boolean.TRUE,
                sys, extChannel, effectiveArea, online, cad, null, null, null, !attributed);
        return new ResolvedCameraEntry(
                meta, cadZone, edgeCode, hasBoundStream,
                ownerProject, ownerRegion, matchesGatewaySite(ownerProject, ownerRegion));
    }

    private ResolvedCameraEntry entryFromCadAnchor(JsonNode anchor, String sys) {
        String code = anchor.path("camera_id").asText("").trim();
        if (code.isEmpty()) return null;
        String zoneCode = blankToNull(anchor.path("zone_code").asText(null));
        String name = anchor.path("name").asText(code);
        VideoCameraMeta meta = toCameraMeta(code, name, null, List.of(), Boolean.TRUE,
                sys, null, zoneCode, false, anchor, null, null, null, true);
        return new ResolvedCameraEntry(
                meta, zoneCode, null, false,
                SHEN_TIE_PROJECT, SHEN_TIE_REGION, matchesGatewaySite(SHEN_TIE_PROJECT, SHEN_TIE_REGION));
    }

    private CameraResolution resolveAuthorizedCamera(
            String cameraCode, String systemCode, UserContext ctx,
            EffectiveScope effScope, String reqProject, String reqRegion) {
        if (hasDeniedOrEmptyScope(ctx)) {
            return CameraResolution.unauthorized();
        }
        if (ctx != null && !ctx.global() && !scopeAllowsRequest(ctx, reqProject, reqRegion)) {
            return CameraResolution.unauthorized();
        }
        List<String> warnings = new ArrayList<>();
        List<ResolvedCameraEntry> merged = loadMergedAuthorizedCameras(systemCode, ctx, effScope, reqProject, reqRegion, warnings);
        for (ResolvedCameraEntry entry : merged) {
            if (entry.meta().cameraCode().equalsIgnoreCase(cameraCode)) {
                return new CameraResolution(
                        true,
                        entry.meta(),
                        entry.hasBoundStream(),
                        entry.ownerProjectId(),
                        entry.ownerRegionId(),
                        entry.gatewaySiteOwned());
            }
        }
        return CameraResolution.unauthorized();
    }

    private boolean matchesGatewaySite(String projectId, String regionId) {
        return !isBlank(projectId)
                && !isBlank(regionId)
                && mediaGatewayProjectId.equalsIgnoreCase(projectId.trim())
                && mediaGatewayRegionId.equalsIgnoreCase(regionId.trim());
    }

    private boolean canCallDtsGateway(UserContext ctx, EffectiveScope effScope, CameraResolution resolution) {
        if (dtsVideoGatewayClient == null || !dtsVideoGatewayClient.isConfigured()) {
            return false;
        }
        if (resolution == null || !resolution.authorized() || !resolution.gatewaySiteOwned()) {
            return false;
        }
        if (ctx != null && !ctx.global()) {
            return matchesGatewaySite(effScope.projectId(), effScope.regionId());
        }
        String p = effScope.projectId();
        String r = effScope.regionId();
        if (isBlank(p) && isBlank(r)) {
            return matchesGatewaySite(resolution.ownerProjectId(), resolution.ownerRegionId());
        }
        boolean pOk = isBlank(p) || mediaGatewayProjectId.equalsIgnoreCase(p.trim());
        boolean rOk = isBlank(r) || mediaGatewayRegionId.equalsIgnoreCase(r.trim());
        return pOk && rOk;
    }

    private VideoCameraMeta toCameraMeta(String code, String nameZh, String nameEn,
                                         List<String> deviceCodes, Boolean enabled,
                                         String sourceSystem, String externalChannelId, String areaCode,
                                         boolean online, JsonNode cad,
                                         Double overrideCadX, Double overrideCadY, Double overrideCadZ,
                                         boolean attributionFallback) {
        List<String> protocols = DEFAULT_PROTOCOLS;
        Double cadX = overrideCadX, cadY = overrideCadY, cadZ = overrideCadZ;
        Double headingDeg = null, pitchDeg = null, fovDeg = null, rangeM = null;
        if (cad != null && cad.isObject()) {
            JsonNode pose = cad.path("pose");
            if (pose.isObject()) {
                if (cadX == null && pose.hasNonNull("x_m")) cadX = pose.path("x_m").asDouble();
                if (cadY == null && pose.hasNonNull("y_m")) cadY = pose.path("y_m").asDouble();
                if (cadZ == null && pose.hasNonNull("z_m")) cadZ = pose.path("z_m").asDouble();
            }
            if (cad.hasNonNull("heading_deg")) headingDeg = cad.path("heading_deg").asDouble();
            if (cad.hasNonNull("pitch_deg")) pitchDeg = cad.path("pitch_deg").asDouble();
            if (cad.hasNonNull("fov_deg")) fovDeg = cad.path("fov_deg").asDouble();
            if (cad.hasNonNull("range_m")) rangeM = cad.path("range_m").asDouble();
            JsonNode protoNode = cad.path("supported_stream_protocols");
            if (protoNode.isArray() && !protoNode.isEmpty()) {
                List<String> parsed = new ArrayList<>();
                for (JsonNode p : protoNode) {
                    if (p.isTextual() && !p.asText().isBlank()) {
                        parsed.add(p.asText().trim().toUpperCase(Locale.ROOT));
                    }
                }
                if (!parsed.isEmpty()) {
                    protocols = List.copyOf(parsed);
                }
            }
        }
        String calibrationStatus = (cadX != null && cadY != null) ? CALIBRATION_CALIBRATED : CALIBRATION_PENDING;
        List<String> safeDeviceCodes = deviceCodes == null ? List.of() : List.copyOf(deviceCodes);
        return new VideoCameraMeta(
                code, code, nameZh, sourceSystem, externalChannelId, areaCode,
                areaCode != null ? areaCode : nameZh,
                online, DEFAULT_PROFILES, protocols, "H264",
                cadX, cadY, cadZ, headingDeg, pitchDeg, fovDeg, rangeM, attributionFallback,
                nameZh, blankToNull(nameEn), safeDeviceCodes, enabled != null ? enabled : Boolean.TRUE,
                calibrationStatus);
    }

    private Map<String, JsonNode> cadCameraIndex() {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        for (JsonNode cam : cadCameras) {
            String id = cam.path("camera_id").asText("");
            if (!id.isBlank()) {
                map.put(id.toUpperCase(Locale.ROOT), cam);
            }
        }
        return map;
    }

    private String resolveDeviceArea(String deviceCode, boolean shenTie) {
        if (deviceCode == null || deviceCode.isBlank()) {
            return null;
        }
        String fromLedger = resolveDeviceLedgerArea(deviceCode);
        if (fromLedger != null) {
            return fromLedger;
        }
        if (shenTie && cadDevices.isArray()) {
            for (JsonNode d : cadDevices) {
                if (deviceCode.equalsIgnoreCase(d.path("dts_model_node_id").asText(""))
                        || deviceCode.equalsIgnoreCase(d.path("provisional_asset_code").asText(""))) {
                    String z = d.path("zone_code").asText("");
                    if (!z.isBlank()) return z;
                }
            }
        }
        return null;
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

    private String resolveBrowserSafeGatewayBase() {
        if (dtsVideoGatewayClient != null && !isBlank(dtsVideoGatewayClient.mediaPublicBaseUrl())) {
            return dtsVideoGatewayClient.mediaPublicBaseUrl();
        }
        if (mediaGatewayBaseUrl.isEmpty()) {
            return "";
        }
        try {
            URI u = URI.create(mediaGatewayBaseUrl);
            String host = u.getHost() == null ? "" : u.getHost().trim().toLowerCase(Locale.ROOT);
            if (host.isEmpty() || host.endsWith(".svc.cluster.local") || host.endsWith(".svc")
                    || "dts-api".equals(host) || (!host.contains(".") && !host.contains(":"))) {
                return "";
            }
            return mediaGatewayBaseUrl;
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    private String buildGatewayLiveUrl(String baseUrl, String cameraCode, String profile, String protocol,
                                       String sessionId, long expEpochSec) {
        String protoPath = switch (protocol) {
            case "WEBRTC" -> "whep";
            case "HTTP_FLV" -> "flv";
            case "HLS" -> "hls";
            case "MJPEG" -> "mjpeg";
            default -> "mp4";
        };
        return baseUrl + "/live/" + protoPath + "/"
                + URLEncoder.encode(cameraCode, StandardCharsets.UTF_8)
                + "?profile=" + URLEncoder.encode(profile, StandardCharsets.UTF_8)
                + "&sessionId=" + URLEncoder.encode(sessionId, StandardCharsets.UTF_8)
                + "&expires=" + expEpochSec;
    }

    private String buildGatewayPlaybackUrl(String baseUrl, String cameraCode, String clipId, String format,
                                           String playbackId, long expEpochSec) {
        return baseUrl + "/playback/"
                + URLEncoder.encode(cameraCode, StandardCharsets.UTF_8)
                + "?clipId=" + URLEncoder.encode(clipId, StandardCharsets.UTF_8)
                + "&format=" + URLEncoder.encode(format, StandardCharsets.UTF_8)
                + "&playbackId=" + URLEncoder.encode(playbackId, StandardCharsets.UTF_8)
                + "&expires=" + expEpochSec;
    }

    private static String sanitizeGatewayBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String trimmed = raw.trim().replaceAll("/+$", "");
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!("http".equals(scheme) || "https".equals(scheme))) {
                log.warn("忽略非法流媒体网关协议（仅允许 http/https）");
                return "";
            }
            if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
                log.warn("拒绝包含明文凭据（userInfo）的流媒体网关地址，自动降级为 UNBOUND");
                return "";
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return "";
            }
            return trimmed;
        } catch (IllegalArgumentException ex) {
            log.warn("忽略非法流媒体网关 URL 配置: {}", ex.getMessage());
            return "";
        }
    }

    private String resolveProfile(String raw, String projectId, String regionId) {
        if (raw == null || raw.isBlank()) {
            return sysEffectiveConfigClient != null
                    ? sysEffectiveConfigClient.videoLiveProfile(projectId, regionId)
                    : SysEffectiveConfigClient.DEFAULT_VIDEO_LIVE_PROFILE;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_PROFILES.contains(upper)) {
            throw ApiException.badRequest("不支持的码流档位 profile（仅允许 MAIN / SUB）: " + raw);
        }
        return upper;
    }

    private String resolveProtocol(String raw, String projectId, String regionId) {
        if (raw == null || raw.isBlank()) {
            return sysEffectiveConfigClient != null
                    ? sysEffectiveConfigClient.videoPreferProtocol(projectId, regionId)
                    : SysEffectiveConfigClient.DEFAULT_VIDEO_PREFER_PROTOCOL;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_PROTOCOLS.contains(upper)) {
            throw ApiException.badRequest("不支持的视频协议 protocol（仅允许 WEBRTC/HTTP_FLV/HLS/MP4/MJPEG）: " + raw);
        }
        return upper;
    }

    private static String resolveRecordingStreamType(String raw) {
        if (raw == null || raw.isBlank()) return "ALL";
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_RECORDING_TYPES.contains(upper)) {
            throw ApiException.badRequest("不支持的录像类型 streamType（仅允许 TIMED/EVENT/ALL）: " + raw);
        }
        return upper;
    }

    private static String resolvePlaybackFormat(String raw) {
        if (raw == null || raw.isBlank()) return "HLS";
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_PLAYBACK_FORMATS.contains(upper)) {
            throw ApiException.badRequest("不支持的回放格式 format（仅允许 HLS/MP4/WEBRTC）: " + raw);
        }
        return upper;
    }

    private static String validateRequiredCode(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("必填参数缺失: " + field);
        }
        String trimmed = raw.trim();
        if (!trimmed.matches(CODE_PATTERN)) {
            throw ApiException.badRequest("参数格式非法 " + field + ": " + raw);
        }
        return trimmed;
    }

    private static String validateOptionalCode(String raw, String defaultValue, String field) {
        if (raw == null || raw.isBlank()) return defaultValue;
        String trimmed = raw.trim();
        if (!trimmed.matches(CODE_PATTERN)) {
            throw ApiException.badRequest("参数格式非法 " + field + ": " + raw);
        }
        return trimmed;
    }

    private static String validateOptionalAreaCode(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        if (!trimmed.matches(AREA_PATTERN)) {
            throw ApiException.badRequest("参数格式非法 areaCode: " + raw);
        }
        return trimmed;
    }

    private static String mapChineseAreaToCode(String area) {
        if (area == null || area.isBlank()) return null;
        String norm = area.trim();
        if (norm.contains("翻箱") || norm.contains("卸料室")) return "TIPPER_WORKZONE";
        if (norm.contains("钢筋") || norm.contains("门吊") || norm.contains("龙门吊") || norm.contains("交接区")) return "REBAR_HANDOVER";
        if (norm.contains("筒仓") || norm.contains("散装水泥")) return "SILO_LOADING";
        if (norm.contains("东门") || norm.contains("卡口")) return "EAST_GATE";
        if ("装卸区 A".equalsIgnoreCase(norm) || "装卸区A".equalsIgnoreCase(norm)) return "LOADING_AREA_A";
        if ("装卸区 B".equalsIgnoreCase(norm) || "装卸区B".equalsIgnoreCase(norm)) return "LOADING_AREA_B";
        if ("车辆通道".equals(norm)) return "VEHICLE_LANE";
        return norm;
    }

    private static boolean areaMatchesFilter(String reqArea, String mappedReqArea,
                                             String effectiveArea, String cadZone,
                                             String effectiveName, String nameEn) {
        if (effectiveArea != null && (effectiveArea.equalsIgnoreCase(reqArea)
                || (mappedReqArea != null && effectiveArea.equalsIgnoreCase(mappedReqArea)))) {
            return true;
        }
        if (cadZone != null && (cadZone.equalsIgnoreCase(reqArea)
                || (mappedReqArea != null && cadZone.equalsIgnoreCase(mappedReqArea)))) {
            return true;
        }
        String upperReq = reqArea.toUpperCase(Locale.ROOT);
        if (effectiveName != null && effectiveName.toUpperCase(Locale.ROOT).contains(upperReq)) {
            return true;
        }
        if (nameEn != null && nameEn.toUpperCase(Locale.ROOT).contains(upperReq)) {
            return true;
        }
        return false;
    }

    private static String validateOptionalClipId(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        if (trimmed.contains("..")
                || trimmed.startsWith("/")
                || trimmed.endsWith("/")
                || trimmed.contains("//")
                || trimmed.contains("/./")
                || trimmed.endsWith("/.")
                || trimmed.contains("\\")
                || (trimmed.contains("/") && trimmed.contains(":"))
                || !trimmed.matches(CLIP_PATTERN)) {
            throw ApiException.badRequest("参数格式非法 clipId: " + raw);
        }
        return trimmed;
    }

    /** 兼容 ISO-8601（带时区偏移）、10~11 位 Unix 秒与 12~16 位 epoch 毫秒时间戳（契约三 2.3 节）。 */
    private static OffsetDateTime parseRequiredTimestamp(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("必填时间参数缺失: " + field);
        }
        String trimmed = raw.trim();
        if (trimmed.matches("^\\d{10,16}$")) {
            try {
                long epoch = Long.parseLong(trimmed);
                Instant instant = trimmed.length() <= 11
                        ? Instant.ofEpochSecond(epoch)
                        : Instant.ofEpochMilli(epoch);
                return OffsetDateTime.ofInstant(instant, SHANGHAI);
            } catch (RuntimeException ignored) {
                throw ApiException.badRequest("时间参数 " + field + " 非法: " + raw);
            }
        }
        try {
            return OffsetDateTime.parse(trimmed);
        } catch (DateTimeParseException ex) {
            throw ApiException.badRequest("时间参数 " + field + " 需为 ISO-8601（带时区）或 epoch 秒/毫秒: " + raw);
        }
    }

    private static boolean hasDeniedOrEmptyScope(UserContext ctx) {
        if (ctx == null) return false;
        if (ctx.scopeMode() == ScopeSql.Mode.DENY) return true;
        return !ctx.global() && (ctx.activeScope() == null || ctx.activeScope().isEmpty());
    }

    private static boolean scopeAllowsRequest(UserContext ctx, String reqProject, String reqRegion) {
        if (ctx == null || ctx.global()) return true;
        if (ctx.activeScope() == null || ctx.activeScope().isEmpty()) return false;
        if (reqProject == null && reqRegion == null) return true;
        for (ScopeTriple t : ctx.activeScope()) {
            boolean pOk = reqProject == null || reqProject.equalsIgnoreCase(t.projectId());
            boolean rOk = reqRegion == null || reqRegion.equalsIgnoreCase(t.regionId());
            if (pOk && rOk) return true;
        }
        return false;
    }

    /**
     * 统一从 {@code ctx.activeScope()} 匹配同一条 {@link ScopeTriple} 提取 {@code (projectId, regionId)}，
     * 杜绝多作用域用户拼接出跨条目的未授权混合元组。
     */
    private static EffectiveScope resolveEffectiveScope(UserContext ctx, String reqProject, String reqRegion) {
        if (ctx != null && !ctx.global()) {
            if (ctx.activeScope() == null || ctx.activeScope().isEmpty()) {
                return new EffectiveScope(null, null);
            }
            for (ScopeTriple t : ctx.activeScope()) {
                boolean pOk = reqProject == null || reqProject.equalsIgnoreCase(t.projectId());
                boolean rOk = reqRegion == null || reqRegion.equalsIgnoreCase(t.regionId());
                if (pOk && rOk) {
                    return new EffectiveScope(t.projectId(), t.regionId());
                }
            }
            return new EffectiveScope(null, null);
        }
        String effProject = reqProject != null ? reqProject : (ctx == null ? null : blankToNull(ctx.projectId()));
        String effRegion = reqRegion != null ? reqRegion : (ctx == null ? null : blankToNull(ctx.regionId()));
        return new EffectiveScope(effProject, effRegion);
    }

    /** L1_SUPER / 无上下文走沈铁基线且未传参时，按 (PROJECT_B, SHEN_TIE) 拉取 SYS 配置，避免漏读 REGION_SYSTEM 25 路配置。 */
    private static EffectiveScope resolveSysConfigScope(UserContext ctx, EffectiveScope effScope, boolean shenTie) {
        if (shenTie && (ctx == null || ctx.global())) {
            String p = !isBlank(effScope.projectId()) ? effScope.projectId() : SHEN_TIE_PROJECT;
            String r = !isBlank(effScope.regionId()) ? effScope.regionId() : SHEN_TIE_REGION;
            return new EffectiveScope(p, r);
        }
        return effScope;
    }

    private static boolean isShenTieBaseline(UserContext ctx, EffectiveScope effScope, String reqProject, String reqRegion) {
        if (hasDeniedOrEmptyScope(ctx)) {
            return false;
        }
        if (ctx != null && !ctx.global()) {
            return SHEN_TIE_PROJECT.equalsIgnoreCase(effScope.projectId())
                    && SHEN_TIE_REGION.equalsIgnoreCase(effScope.regionId());
        }
        String p = reqProject != null ? reqProject : effScope.projectId();
        String r = reqRegion != null ? reqRegion : effScope.regionId();
        return (p == null || SHEN_TIE_PROJECT.equalsIgnoreCase(p))
                && (r == null || SHEN_TIE_REGION.equalsIgnoreCase(r));
    }

    private VideoCameraListResult emptyCameraResult(String sys, String projectId, String regionId,
                                                    long startedNs, List<String> warnings) {
        long elapsedMs = Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
        return new VideoCameraListResult(sys, projectId, regionId, 0, List.of(), List.of(),
                elapsedMs, List.copyOf(warnings), OffsetDateTime.now(clock.withZone(SHANGHAI)).toString());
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

    private static String blankToNull(String s) {
        return isBlank(s) ? null : s.trim();
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** 读取复盘事件前置窗（秒）：SYS {@code video.record.preEventSec} 优先，不可用或未下发时平滑回退本地配置。 */
    private long effectiveReviewWindowBeforeSeconds() {
        var ctx = ScsCentralScope.current();
        EffectiveScope eff = resolveEffectiveScope(ctx, null, null);
        return effectiveReviewWindowBeforeSeconds(resolveSysConfigScope(ctx, eff, isShenTieBaseline(ctx, eff, null, null)));
    }

    private long effectiveReviewWindowBeforeSeconds(EffectiveScope sysScope) {
        if (sysEffectiveConfigClient == null || !sysEffectiveConfigClient.isConfigured()) {
            return reviewWindowBeforeSeconds;
        }
        return sysEffectiveConfigClient.videoRecordPreEventSeconds(
                sysScope.projectId(),
                sysScope.regionId(),
                reviewWindowBeforeSeconds);
    }

    /** 读取复盘事件后置窗（秒）：SYS {@code video.record.postEventSec} 优先，不可用或未下发时平滑回退本地配置。 */
    private long effectiveReviewWindowAfterSeconds() {
        var ctx = ScsCentralScope.current();
        EffectiveScope eff = resolveEffectiveScope(ctx, null, null);
        return effectiveReviewWindowAfterSeconds(resolveSysConfigScope(ctx, eff, isShenTieBaseline(ctx, eff, null, null)));
    }

    private long effectiveReviewWindowAfterSeconds(EffectiveScope sysScope) {
        if (sysEffectiveConfigClient == null || !sysEffectiveConfigClient.isConfigured()) {
            return reviewWindowAfterSeconds;
        }
        return sysEffectiveConfigClient.videoRecordPostEventSeconds(
                sysScope.projectId(),
                sysScope.regionId(),
                reviewWindowAfterSeconds);
    }

    /**
     * 向后兼容地增强现有 review-pack 的 videoIndex：在保留原有字段（cameras[].cameraId/clipId/status/from/to/reason、
     * snapshots）的基础上，新增公共视频函数入参所需的统一字段。原有字段一个都不删、不改名、不改语义。
     * 复盘前后时段优先消费 SYS {@code video.record.preEventSec / postEventSec}，不可用时平滑回退本地配置。
     */
    public ObjectNode enrichReviewVideoIndex(Object videoIndexData, String deviceCode, OffsetDateTime occurredAt) {
        ObjectNode data;
        try {
            data = videoIndexData == null ? mapper.createObjectNode() : mapper.valueToTree(videoIndexData);
            if (data == null || !data.isObject()) data = mapper.createObjectNode();
        } catch (Exception ex) {
            data = mapper.createObjectNode();
        }
        long preSec = effectiveReviewWindowBeforeSeconds();
        long postSec = effectiveReviewWindowAfterSeconds();
        OffsetDateTime start = occurredAt == null ? null : occurredAt.minusSeconds(preSec);
        OffsetDateTime end = occurredAt == null ? null : occurredAt.plusSeconds(postSec);
        String startIso = start == null ? null : start.toString();
        String endIso = end == null ? null : end.toString();

        JsonNode cameras = data.path("cameras");
        if (cameras.isArray() && !cameras.isEmpty()) {
            for (JsonNode cam : cameras) {
                if (!(cam instanceof ObjectNode node)) continue;
                String clipId = node.path("clipId").asText("");
                String status = node.path("status").asText("");
                boolean hasClip = !clipId.isBlank() && "AVAILABLE".equalsIgnoreCase(status);
                String rawStreamUrl = node.hasNonNull("streamUrl") ? node.path("streamUrl").asText(null) : null;
                String safeStreamUrl = hasClip ? sanitizeLegacySegmentStreamUrl(rawStreamUrl) : null;
                boolean browserPlayable = hasClip && isBrowserPlayableStreamUrl(safeStreamUrl);
                node.put("systemCode", VideoSegmentQuery.DEFAULT_SYSTEM_CODE);
                node.put("cameraCode", node.path("cameraId").asText(""));
                if (!node.has("from") || node.path("from").isNull()) node.put("from", startIso);
                if (!node.has("to") || node.path("to").isNull()) node.put("to", endIso);
                node.put("startTime", node.path("from").asText(startIso));
                node.put("endTime", node.path("to").asText(endIso));
                if (safeStreamUrl != null) {
                    node.put("streamUrl", safeStreamUrl);
                } else {
                    node.putNull("streamUrl");
                }
                node.put("playbackAvailable", browserPlayable);
                if (browserPlayable) {
                    node.put("sourceStatus", SOURCE_ONLINE);
                    node.putNull("fallbackHint");
                } else if (hasClip && rawStreamUrl == null) {
                    node.put("sourceStatus", SOURCE_SIMULATED);
                    node.put("fallbackHint", NO_STREAM_HINT);
                } else if (safeStreamUrl != null) {
                    node.put("sourceStatus", SOURCE_ONLINE);
                    node.put("fallbackHint", RTSP_NOT_BROWSER_PLAYABLE_HINT);
                } else {
                    node.put("sourceStatus", SOURCE_NO_STREAM);
                    node.put("fallbackHint", NO_STREAM_HINT);
                }
                node.put("attributionFallback", false);
            }
        } else {
            // 无现成片段：仅在允许沈铁基线的作用域内用默认 CAD 锚点相机作为兜底返回，严禁向非沈铁或 DENY 作用域泄露沈铁点位。
            UserContext ctx = ScsCentralScope.current();
            EffectiveScope fallbackScope = resolveEffectiveScope(ctx, null, null);
            boolean allowShenTieFallback = !hasDeniedOrEmptyScope(ctx)
                    && isShenTieBaseline(ctx, fallbackScope, null, null);
            ArrayNode fallback = data.putArray("cameras");
            if (allowShenTieFallback) {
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
            } else {
                data.put("attributionFallback", false);
            }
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
