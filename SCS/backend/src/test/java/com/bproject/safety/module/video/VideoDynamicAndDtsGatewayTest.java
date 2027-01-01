package com.bproject.safety.module.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsDatabaseSchemas;
import com.bproject.safety.module.platform.SysEffectiveConfigClient;
import com.bproject.safety.module.video.web.VideoSegmentController;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 第 27 次组会三项后端适配专项单测：
 * 1) SYS 新增 4 项 video.* 参数解析、校验、截断、拒收裸 RTSP/明文凭据、防路径穿越与 DEGRADED_LAST_KNOWN_GOOD；
 * 2) VideoSegmentService 动态摄像头扩容（25 路 PENDING_CALIBRATION）、mappingsJson 优先与 BC-07 -> CAM-04 反查、多租户严格隔离；
 * 3) DtsVideoGatewayClient 方案 A 只读 MP4 切片网关（Mock HTTP Server 联测、startOffsetSec=150、禁泄 svc.cluster.local、
 *    RECORDING_GAP、超时/5xx/超大响应降级、SSRF 防护、仅带 X-SSO-Service-Token）。
 */
@DisplayName("第 27 次组会后端适配：SYS video.* 动态参数、25 路摄像头扩容与 DTS 只读 MP4 切片网关")
class VideoDynamicAndDtsGatewayTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-25T01:05:30Z"), ZoneId.of("Asia/Shanghai"));

    @BeforeEach
    void resetBefore() {
        ScsDatabaseSchemas.resetDefaults();
        RequestContextHolder.resetRequestAttributes();
    }

    @AfterEach
    void cleanupAfter() {
        ScsDatabaseSchemas.resetDefaults();
        RequestContextHolder.resetRequestAttributes();
    }

    // ==================== 适配 1：SYS 4 项 video.* 参数解析、校验、截断、凭据与路径防护 ====================

    @Test
    @DisplayName("SYS 4 项 video.* 参数解析校验、超大/64 路截断、拒收裸 RTSP/明文凭据与防路径穿越")
    void sysFourVideoParamsValidationTruncationAndSecurityGuards() throws Exception {
        // 1) 静态解析校验：32 路（>4000 字）合法 JSON 放行，超长名称截断至 128 字符
        StringBuilder sb32 = new StringBuilder("[");
        for (int i = 1; i <= 32; i++) {
            if (i > 1) sb32.append(",");
            String code = String.format("CAM-%02d", i);
            sb32.append("{\"cameraCode\":\"").append(code)
                    .append("\",\"nameZh\":\"示范场站高清监控点位").append(code).append("区段通道\"")
                    .append(",\"nameEn\":\"Rail Freight Surveillance Camera ").append(code).append(" Channel\"")
                    .append(",\"areaCode\":\"REBAR_HANDOVER\",\"deviceCodes\":[\"BC-07\",\"CR-02\"],\"enabled\":true")
                    .append(",\"cadX\":3726.0,\"cadY\":1720.0,\"cadZ\":11.2}");
        }
        sb32.append("]");
        assertThat(sb32.length()).isGreaterThan(4000).isLessThanOrEqualTo(32_000);
        var parsed32 = SysEffectiveConfigClient.parseVideoCameraMappingsJson(sb32.toString(), MAPPER);
        assertThat(parsed32).hasSize(32);
        assertThat(parsed32.get(3).cameraCode()).isEqualTo("CAM-04");
        assertThat(parsed32.get(3).deviceCodes()).containsExactly("BC-07", "CR-02");
        assertThat(parsed32.get(3).cadX()).isEqualTo(3726.0);

        // 2) 超过 32,000 字安全拒收；超过 64 路安全截断至 64 路；超长名称截断至 128 字
        String oversized = "[" + "{\"cameraCode\":\"CAM-01\",\"nameZh\":\"" + "A".repeat(32_100) + "\"}]";
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(oversized, MAPPER)).isEmpty();

        StringBuilder sb66 = new StringBuilder("[");
        for (int i = 1; i <= 66; i++) {
            if (i > 1) sb66.append(",");
            sb66.append("{\"cameraCode\":\"CAM-").append(String.format("%02d", i))
                    .append("\",\"nameZh\":\"").append(i == 1 ? "Z".repeat(160) : ("点位" + i)).append("\"}");
        }
        sb66.append("]");
        assertThat(sb66.length()).isLessThan(32_000);
        var truncated64 = SysEffectiveConfigClient.parseVideoCameraMappingsJson(sb66.toString(), MAPPER);
        assertThat(truncated64).hasSize(64);
        assertThat(truncated64.get(0).nameZh()).hasSize(128);

        // 3) 拒收重复 cameraCode（大小写不敏感）、裸 rtsp://、含 user:pass@ URL、明文 password/secret/sk- 凭据、转义绕过与复合敏感键
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"一\"},{\"cameraCode\":\"cam-01\",\"nameZh\":\"二\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"stream\":\"rtsp://admin:pass@10.0.0.1/live\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"stream\":\"rtsp:\\/\\/admin:pass@10.0.0.1/live\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"stream\":\"\\u0072tsp://10.0.0.1/live\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"url\":\"https://user:secret@cam.example/live\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"url\":\"https://cam.example/live?token=leak123\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"password\":\"123456\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"rtspPassword\":\"123456\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"streamToken\":\"tok_abc\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"note\":\"sk-live123456\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson(
                "[{\"cameraCode\":\"CAM-01\",\"nameZh\":\"东门\",\"note\":\"SK-UPPER9999\"}]", MAPPER))
                .isEmpty();
        assertThat(SysEffectiveConfigClient.parseVideoCameraMappingsJson("{\"not\":\"array\"}", MAPPER)).isEmpty();

        // 4) namingPattern 路径穿越与非法字符拦截
        assertThat(SysEffectiveConfigClient.sanitizeVideoNamingPattern("{cameraCode}_{startCST}_{endCST}.mp4"))
                .isEqualTo("{cameraCode}_{startCST}_{endCST}.mp4");
        assertThat(SysEffectiveConfigClient.sanitizeVideoNamingPattern("../{cameraCode}.mp4"))
                .isEqualTo(SysEffectiveConfigClient.DEFAULT_VIDEO_RECORD_NAMING_PATTERN);
        assertThat(SysEffectiveConfigClient.sanitizeVideoNamingPattern("sub/{cameraCode}.mp4"))
                .isEqualTo(SysEffectiveConfigClient.DEFAULT_VIDEO_RECORD_NAMING_PATTERN);
        assertThat(SysEffectiveConfigClient.sanitizeVideoNamingPattern("{cameraCode}\\evil.mp4"))
                .isEqualTo(SysEffectiveConfigClient.DEFAULT_VIDEO_RECORD_NAMING_PATTERN);
        assertThat(SysEffectiveConfigClient.sanitizeVideoNamingPattern("no_placeholder.mp4"))
                .isEqualTo(SysEffectiveConfigClient.DEFAULT_VIDEO_RECORD_NAMING_PATTERN);
        assertThat(SysEffectiveConfigClient.sanitizeVideoNamingPattern("{cameraCode}.avi"))
                .isEqualTo(SysEffectiveConfigClient.DEFAULT_VIDEO_RECORD_NAMING_PATTERN);

        // 5) 实测 Mock SYS 响应：越界回退默认 + 故障后保留 DEGRADED_LAST_KNOWN_GOOD
        AtomicBoolean failSys = new AtomicBoolean(false);
        AtomicReference<String> valuesPayload = new AtomicReference<>("""
                {
                  "video.camera.totalCount": "25",
                  "video.record.segmentDurationSec": "240",
                  "video.record.namingPattern": "{cameraCode}_{startCST}_{endCST}.mp4",
                  "video.camera.mappingsJson": "[{\\"cameraCode\\":\\"CAM-04\\",\\"nameZh\\":\\"钢筋库07跨\\",\\"nameEn\\":\\"Rebar Bay 07\\",\\"areaCode\\":\\"REBAR_HANDOVER\\",\\"deviceCodes\\":[\\"BC-07\\",\\"CR-02\\"],\\"enabled\\":true,\\"cadX\\":3726,\\"cadY\\":1720,\\"cadZ\\":11.2}]"
                }
                """);
        HttpServer sysServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sysServer.createContext("/api/v1/sys/configs/business-params", ex -> {
            if (failSys.get()) {
                byte[] err = "{\"code\":500,\"message\":\"sys down\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(500, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            }
            String body = "{\"code\":0,\"data\":{\"configVersion\":1001,\"values\":" + valuesPayload.get() + "}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        sysServer.start();
        SysEffectiveConfigClient sysClient = new SysEffectiveConfigClient(
                "http://127.0.0.1:" + sysServer.getAddress().getPort(), "sys-token-01", "",
                SysEffectiveConfigClient.DEFAULT_CONFIG_ENDPOINT, "SCS", 1500, 1, 10, MAPPER);
        try {
            assertThat(sysClient.videoCameraTotalCount("PROJECT_B", "SHEN_TIE")).isEqualTo(25);
            assertThat(sysClient.videoRecordSegmentDurationSec("PROJECT_B", "SHEN_TIE")).isEqualTo(240);
            assertThat(sysClient.videoRecordNamingPattern("PROJECT_B", "SHEN_TIE"))
                    .isEqualTo("{cameraCode}_{startCST}_{endCST}.mp4");
            assertThat(sysClient.videoCameraMappings("PROJECT_B", "SHEN_TIE"))
                    .extracting(SysEffectiveConfigClient.VideoCameraMapping::cameraCode)
                    .containsExactly("CAM-04");

            // SYS 宕机且缓存过期后，resolve() 触发负缓存并返回 DEGRADED_LAST_KNOWN_GOOD，保住 25 路与 mappingsJson
            failSys.set(true);
            Thread.sleep(1150L);
            var degradedSnap = sysClient.resolve("PROJECT_B", "SHEN_TIE", null);
            assertThat(degradedSnap.source()).isEqualTo(SysEffectiveConfigClient.SOURCE_DEGRADED_LAST_KNOWN_GOOD);
            assertThat(sysClient.videoCameraTotalCount("PROJECT_B", "SHEN_TIE")).isEqualTo(25);
            assertThat(sysClient.videoCameraMappings("PROJECT_B", "SHEN_TIE")).hasSize(1);

            // 越界参数回退本地默认
            failSys.set(false);
            sysClient.evictCache();
            valuesPayload.set("""
                    {
                      "video.camera.totalCount": "99",
                      "video.record.segmentDurationSec": "30",
                      "video.record.namingPattern": "../../etc/passwd.mp4",
                      "video.camera.mappingsJson": "[{\\"cameraCode\\":\\"CAM-01\\",\\"nameZh\\":\\"坏\\",\\"stream\\":\\"rtsp://a:b@1.2.3.4/x\\"}]"
                    }
                    """);
            assertThat(sysClient.videoCameraTotalCount("PROJECT_B", "SHEN_TIE")).isEqualTo(8);
            assertThat(sysClient.videoRecordSegmentDurationSec("PROJECT_B", "SHEN_TIE")).isEqualTo(180);
            assertThat(sysClient.videoRecordNamingPattern("PROJECT_B", "SHEN_TIE"))
                    .isEqualTo(SysEffectiveConfigClient.DEFAULT_VIDEO_RECORD_NAMING_PATTERN);
            assertThat(sysClient.videoCameraMappings("PROJECT_B", "SHEN_TIE")).isEmpty();
        } finally {
            sysClient.shutdown();
            sysServer.stop(0);
        }
    }

    // ==================== 适配 1：动态 25 路扩容、BC-07 -> CAM-04 反查与多租户隔离 ====================

    @Test
    @DisplayName("动态扩容 totalCount=25（CAM-09~25 PENDING_CALIBRATION）、mappingsJson 优先与 BC-07->CAM-04 精准反查、严守多租户隔离")
    void dynamic25CameraScalingDeviceLookupAndMultiTenantIsolation() throws Exception {
        String mappingsJson = """
                [
                  {"cameraCode":"CAM-04","nameZh":"钢筋库 07 跨装车通道高清监控","nameEn":"Rebar Bay 07 Loading Lane","areaCode":"REBAR_HANDOVER","deviceCodes":["BC-07","CR-02"],"enabled":true,"cadX":3726,"cadY":1720,"cadZ":11.2},
                  {"cameraCode":"CAM-02","nameZh":"已停用翻箱棚相机","nameEn":"Disabled Tipper Cam","areaCode":"TIPPER_WORKZONE","deviceCodes":["TIPPER-01"],"enabled":false}
                ]
                """;
        HttpServer sysServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sysServer.createContext("/api/v1/sys/configs/business-params", ex -> {
            String body = MAPPER.writeValueAsString(Map.of(
                    "code", 0,
                    "data", Map.of(
                            "configVersion", 20270101L,
                            "values", Map.of(
                                    "video.camera.totalCount", "25",
                                    "video.camera.mappingsJson", mappingsJson,
                                    "video.record.segmentDurationSec", "180",
                                    "video.record.namingPattern", "{cameraCode}_{startCST}_{endCST}.mp4"
                            )
                    )));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        sysServer.start();

        var ds = new DriverManagerDataSource(
                "jdbc:h2:mem:vid_dyn_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate h2 = new JdbcTemplate(ds);
        h2.execute("CREATE SCHEMA safety");
        h2.execute("""
                CREATE TABLE safety.device_camera (
                    id BIGSERIAL PRIMARY KEY,
                    camera_code VARCHAR(64) NOT NULL,
                    camera_name VARCHAR(128),
                    area_code VARCHAR(64),
                    rtsp_url VARCHAR(256),
                    health_code VARCHAR(32),
                    external_channel_id VARCHAR(64),
                    project_id VARCHAR(64),
                    region_id VARCHAR(64),
                    subsystem_code VARCHAR(32),
                    is_deleted BOOLEAN DEFAULT FALSE
                )
                """);
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, external_channel_id, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-04", "DB旧名", "REBAR_HANDOVER", null, "ONLINE", "NVR-04", "PROJECT_B", "SHEN_TIE", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, external_channel_id, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-C1", "C项目自有相机", "EAST_GATE", null, "ONLINE", "NVR-C1", "PROJECT_C", "SITE_C1", "SCS");
        ScsDatabaseSchemas.configure("safety", "safety");

        SysEffectiveConfigClient sysClient = new SysEffectiveConfigClient(
                "http://127.0.0.1:" + sysServer.getAddress().getPort(), "sys-token-01", "SCS", 1500, 30, MAPPER);
        VideoSegmentService svc = new VideoSegmentService(
                h2, MAPPER, FIXED_CLOCK, "CAD-ZSB-V1.1", null, 15L, 30L, "", "", 300L);
        ReflectionTestUtils.setField(svc, "sysEffectiveConfigClient", sysClient);

        try {
            // 1) PROJECT_B/SHEN_TIE 租户：动态扩容至 25 路，SYS mappingsJson 优先，CAM-02 停用隐藏，CAM-09~25 标 PENDING_CALIBRATION
            bindContext(scopedContext("PROJECT_B", "SHEN_TIE"));
            var fullList = svc.listCameras("SCS", null, null, null, null);
            assertThat(fullList.total()).isEqualTo(25);
            assertThat(fullList.cameras()).hasSize(25);
            assertThat(fullList.cameras()).extracting(VideoSegmentService.VideoCameraMeta::cameraCode)
                    .doesNotContain("CAM-02")
                    .contains("CAM-04", "CAM-01", "CAM-08", "CAM-09", "CAM-25");

            var cam04 = fullList.cameras().stream().filter(c -> "CAM-04".equals(c.cameraCode())).findFirst().orElseThrow();
            assertThat(cam04.nameZh()).isEqualTo("钢筋库 07 跨装车通道高清监控");
            assertThat(cam04.nameEn()).isEqualTo("Rebar Bay 07 Loading Lane");
            assertThat(cam04.deviceCodes()).containsExactly("BC-07", "CR-02");
            assertThat(cam04.cadX()).isEqualTo(3726.0);
            assertThat(cam04.cadY()).isEqualTo(1720.0);
            assertThat(cam04.cadZ()).isEqualTo(11.2);
            assertThat(cam04.online()).isTrue();
            assertThat(cam04.calibrationStatus()).isEqualTo(VideoSegmentService.CALIBRATION_CALIBRATED);

            var cam25 = fullList.cameras().stream().filter(c -> "CAM-25".equals(c.cameraCode())).findFirst().orElseThrow();
            assertThat(cam25.calibrationStatus()).isEqualTo(VideoSegmentService.CALIBRATION_PENDING);
            assertThat(cam25.online()).isFalse();
            assertThat(cam25.cadX()).isNull();

            // 2) deviceCode=BC-07 精准反查只命中 CAM-04
            var byDevice = svc.listCameras("SCS", null, null, null, "BC-07");
            assertThat(byDevice.cameras()).extracting(VideoSegmentService.VideoCameraMeta::cameraCode)
                    .containsExactly("CAM-04");

            // 3) 动态扩展点位 CAM-25 可通过授权检查，已停用 CAM-02 被 404 拒绝
            var rec25 = svc.searchRecordings("SCS", "CAM-25",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "ALL");
            assertThat(rec25.cameraCode()).isEqualTo("CAM-25");
            assertThatThrownBy(() -> svc.searchRecordings("SCS", "CAM-02",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "ALL"))
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("不在当前授权范围");

            // 4) 跨项目隔离：PROJECT_C/SITE_C1 严禁命中沈铁 25 路动态清单或 CAD
            bindContext(scopedContext("PROJECT_C", "SITE_C1"));
            var camsC = svc.listCameras("SCS", null, null, null, null);
            assertThat(camsC.cameras()).extracting(VideoSegmentService.VideoCameraMeta::cameraCode)
                    .containsExactly("CAM-C1");
            assertThat(svc.listCameras("SCS", "PROJECT_B", "SHEN_TIE", null, null).cameras()).isEmpty();
            assertThatThrownBy(() -> svc.issuePlaybackUrl("SCS", "CAM-25",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "MP4", null, null))
                    .isInstanceOf(ApiException.class);

            // 5) L1_SUPER 查非沈铁区域 XIZANG_TIE：严禁泄露沈铁动态清单或 CAD
            bindContext(globalContext());
            assertThat(svc.listCameras("SCS", "PROJECT_B", "XIZANG_TIE", null, null).cameras()).isEmpty();

            // 6) 空作用域与 Mode.DENY 严格拦截
            bindContext(emptyScopeContext());
            assertThat(svc.listCameras("SCS", null, null, null, null).cameras()).isEmpty();
            assertThatThrownBy(() -> svc.issuePlaybackUrl("SCS", "CAM-04",
                    null, null, "MP4", null, "2026-12-25T09:05:30+08:00"))
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("禁止访问");

            bindContext(denyContext());
            assertThat(svc.listCameras("SCS", null, null, null, null).cameras()).isEmpty();
            assertThatThrownBy(() -> svc.issuePlaybackUrl("SCS", "CAM-04",
                    null, null, "MP4", null, "2026-12-25T09:05:30+08:00"))
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("禁止访问");
        } finally {
            sysClient.shutdown();
            sysServer.stop(0);
        }
    }

    // ==================== 适配 2：DTS 只读 MP4 切片网关（Mock HTTP Server 全量契约与安全校验） ====================

    @Test
    @DisplayName("方案 A Mock DTS 网关联测：recordings + targetTime(startOffsetSec=150)、禁泄 svc.cluster.local、RECORDING_GAP、超时/5xx/超大响应降级与仅带 X-SSO-Service-Token")
    void dtsGatewayMockServerRecordingsPlaybackGapAndDegradation() throws Exception {
        AtomicReference<String> lastServiceToken = new AtomicReference<>();
        AtomicReference<String> lastAuthHeader = new AtomicReference<>();
        AtomicReference<String> lastCookieHeader = new AtomicReference<>();
        AtomicReference<String> lastPlaybackQuery = new AtomicReference<>();
        AtomicReference<String> mockMode = new AtomicReference<>("READY");

        HttpServer dtsMock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        dtsMock.createContext("/api/v1/dts/video/recordings", ex -> {
            lastServiceToken.set(ex.getRequestHeaders().getFirst("X-SSO-Service-Token"));
            lastAuthHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            lastCookieHeader.set(ex.getRequestHeaders().getFirst("Cookie"));
            String mode = mockMode.get();
            if ("HTTP_500".equals(mode)) {
                byte[] b = "{\"ok\":false,\"message\":\"dts error\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(500, b.length);
                ex.getResponseBody().write(b);
                ex.close();
                return;
            }
            if ("OVERSIZED".equals(mode)) {
                byte[] b = ("{\"ok\":true,\"note\":\"" + "X".repeat(20_000) + "\"}").getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
                return;
            }
            String body = """
                    {
                      "ok": true,
                      "contract": "SYS-E-12:VIDEO_CLIP",
                      "upstreamStatus": "READY",
                      "segments": [
                        {
                          "cameraId": "CAM-04",
                          "cameraCode": "CAM-04",
                          "clipId": "2026-12-25/CAM-04/CAM-04_20261225T090300_20261225T090600.mp4",
                          "startTime": "2026-12-25T09:03:00+08:00",
                          "endTime": "2026-12-25T09:06:00+08:00",
                          "durationSec": 180,
                          "sizeBytes": 1883784,
                          "profile": "SUB",
                          "codec": "H264",
                          "type": "TIMED",
                          "playUrl": "/api/v1/dts/video/media/playback/CAM-04?clipId=2026-12-25%2FCAM-04%2FCAM-04_20261225T090300_20261225T090600.mp4"
                        }
                      ],
                      "note": "命中 1 段录像"
                    }
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });

        dtsMock.createContext("/api/v1/dts/video/playback-url", ex -> {
            lastServiceToken.set(ex.getRequestHeaders().getFirst("X-SSO-Service-Token"));
            lastAuthHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            lastCookieHeader.set(ex.getRequestHeaders().getFirst("Cookie"));
            lastPlaybackQuery.set(ex.getRequestURI().getRawQuery());
            String mode = mockMode.get();
            if ("HTTP_500".equals(mode)) {
                byte[] b = "{\"ok\":false}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(500, b.length);
                ex.getResponseBody().write(b);
                ex.close();
                return;
            }
            if ("TIMEOUT".equals(mode)) {
                try { Thread.sleep(1500L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                byte[] b = "{\"ok\":true,\"status\":\"RECORDING_GAP\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
                return;
            }
            if ("GAP".equals(mode)) {
                String gapBody = """
                        {
                          "ok": true,
                          "status": "RECORDING_GAP",
                          "playUrl": null,
                          "format": "MP4",
                          "durationSec": 45,
                          "startOffsetSec": 0,
                          "seekable": false,
                          "speedSupported": [0.5, 1, 2, 4],
                          "message": "检索窗口内无录像切片（RECORDING_GAP）"
                        }
                        """;
                byte[] b = gapBody.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
                return;
            }
            String playUrl = "CLUSTER_ECHO".equals(mode)
                    ? "http://dts-api.bpoc-cloud.svc.cluster.local:20989/api/v1/dts/video/media/playback/CAM-04?clipId=2026-12-25%2FCAM-04%2FCAM-04_20261225T090300_20261225T090600.mp4"
                    : "/api/v1/dts/video/media/playback/CAM-04?clipId=2026-12-25%2FCAM-04%2FCAM-04_20261225T090300_20261225T090600.mp4";
            String readyBody = """
                    {
                      "ok": true,
                      "contract": "SYS-E-12:VIDEO_CLIP",
                      "cameraCode": "CAM-04",
                      "clipId": "2026-12-25/CAM-04/CAM-04_20261225T090300_20261225T090600.mp4",
                      "durationSec": 180,
                      "startOffsetSec": 150,
                      "windowStartOffsetSec": 135,
                      "status": "READY",
                      "playUrl": "%s",
                      "format": "MP4",
                      "seekable": true,
                      "speedSupported": [0.5, 1, 2, 4],
                      "message": "命中只读 MP4 切片"
                    }
                    """.formatted(playUrl);
            byte[] b = readyBody.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        dtsMock.start();

        String gwUrl = "http://127.0.0.1:" + dtsMock.getAddress().getPort();
        DtsVideoGatewayClient gwWithPublic = new DtsVideoGatewayClient(
                gwUrl, "https://dts.bproject.de5.net", "svc-secret-tok-xyz",
                DtsVideoGatewayClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, true, 500, 400, 8192, MAPPER);
        DtsVideoGatewayClient gwNoPublic = new DtsVideoGatewayClient(
                gwUrl, "", "svc-secret-tok-xyz",
                DtsVideoGatewayClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, true, 500, 400, 8192, MAPPER);

        VideoSegmentService svc = new VideoSegmentService(null, MAPPER, FIXED_CLOCK, "CAD-ZSB-V1.1");
        ReflectionTestUtils.setField(svc, "dtsVideoGatewayClient", gwWithPublic);
        VideoSegmentController controller = new VideoSegmentController(svc);

        try {
            // 1) GET /recordings 命中真实切片，且严格仅发 X-SSO-Service-Token（禁 Authorization / Cookie）
            bindContext(scopedContext("PROJECT_B", "SHEN_TIE"), "https://scs.bproject.de5.net");
            var recRes = controller.recordings("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "ALL");
            assertThat(recRes.segments()).hasSize(1);
            assertThat(recRes.segments().get(0).clipId())
                    .isEqualTo("2026-12-25/CAM-04/CAM-04_20261225T090300_20261225T090600.mp4");
            assertThat(recRes.segments().get(0).sizeBytes()).isEqualTo(1883784L);
            assertThat(lastServiceToken.get()).isEqualTo("svc-secret-tok-xyz");
            assertThat(lastAuthHeader.get()).isNull();
            assertThat(lastCookieHeader.get()).isNull();

            // 2) GET /playback-url（仅传 targetTime）返回 startOffsetSec=150、durationSec=180、公网安全 URL（绝不含 svc.cluster.local）
            var pbPublic = controller.playbackUrl("SCS", "CAM-04", null, null, null, null, "2026-12-25T09:05:30+08:00");
            assertThat(pbPublic.status()).isEqualTo("READY");
            assertThat(pbPublic.startOffsetSec()).isEqualTo(150L);
            assertThat(pbPublic.windowStartOffsetSec()).isEqualTo(135L);
            assertThat(pbPublic.durationSec()).isEqualTo(180L);
            assertThat(pbPublic.seekable()).isTrue();
            assertThat(pbPublic.speedSupported()).isTrue();
            assertThat(pbPublic.playUrl())
                    .startsWith("https://dts.bproject.de5.net/api/v1/dts/video/media/playback/CAM-04?clipId=")
                    .doesNotContain("svc.cluster.local");
            assertThat(lastPlaybackQuery.get()).contains("targetTime=");

            // 3) 内网浏览器来源（https://scs.bpoc.internal）自动映射至内网 https://dts.bpoc.internal
            bindContext(scopedContext("PROJECT_B", "SHEN_TIE"), "https://scs.bpoc.internal");
            var pbInternal = controller.playbackUrl("SCS", "CAM-04", null, null, "MP4",
                    "2026-12-25/CAM-04/CAM-04_20261225T090300_20261225T090600.mp4", "2026-12-25T09:05:30+08:00");
            assertThat(pbInternal.status()).isEqualTo("READY");
            assertThat(pbInternal.playUrl())
                    .startsWith("https://dts.bpoc.internal/api/v1/dts/video/media/playback/CAM-04?clipId=")
                    .doesNotContain("svc.cluster.local");

            // 4) 上游误回 *.svc.cluster.local 且未配 public-base-url 时：
            //    a) 标准 BPOC 域名（含 Referer 识别）自动映射为固定常量域名，绝不泄露 svc.cluster.local；
            //    b) 非标准域（无 Origin/Host/Referer 命中标准域）诚实降级 RECORDING_GAP 并提示配置 APP_VIDEO_MEDIA_PUBLIC_BASE_URL
            mockMode.set("CLUSTER_ECHO");
            ReflectionTestUtils.setField(svc, "dtsVideoGatewayClient", gwNoPublic);
            bindContextWithReferer(scopedContext("PROJECT_B", "SHEN_TIE"), "https://scs.bproject.de5.net/operations/task-review");
            var pbByReferer = controller.playbackUrl("SCS", "CAM-04",
                    "2026-12-25T09:03:00+08:00", "2026-12-25T09:06:00+08:00", "MP4", null, "2026-12-25T09:05:30+08:00");
            assertThat(pbByReferer.status()).isEqualTo("READY");
            assertThat(pbByReferer.playUrl())
                    .startsWith("https://dts.bproject.de5.net/api/v1/dts/video/media/playback/CAM-04?clipId=")
                    .doesNotContain("svc.cluster.local")
                    .doesNotContain("dts-api");

            bindContextWithReferer(scopedContext("PROJECT_B", "SHEN_TIE"), "https://custom-lan.example.org/alarms");
            var pbNoPublicNonStandard = controller.playbackUrl("SCS", "CAM-04",
                    "2026-12-25T09:03:00+08:00", "2026-12-25T09:06:00+08:00", "MP4", null, "2026-12-25T09:05:30+08:00");
            assertThat(pbNoPublicNonStandard.status()).isEqualTo("RECORDING_GAP");
            assertThat(pbNoPublicNonStandard.playUrl()).isNull();
            assertThat(pbNoPublicNonStandard.seekable()).isFalse();
            assertThat(pbNoPublicNonStandard.fallbackHint()).contains("APP_VIDEO_MEDIA_PUBLIC_BASE_URL");
            assertThat(pbNoPublicNonStandard.fallbackHint()).doesNotContain("custom-lan.example.org");

            // 5) RECORDING_GAP 诚实透传
            ReflectionTestUtils.setField(svc, "dtsVideoGatewayClient", gwWithPublic);
            mockMode.set("GAP");
            var pbGap = controller.playbackUrl("SCS", "CAM-04", null, null, null, null, "2026-12-25T15:00:00+08:00");
            assertThat(pbGap.status()).isEqualTo("RECORDING_GAP");
            assertThat(pbGap.playUrl()).isNull();
            assertThat(pbGap.seekable()).isFalse();
            assertThat(pbGap.speedSupported()).isFalse();

            // 6) 上游 HTTP 500、读超时、响应体超限均优雅降级（绝不 500）
            mockMode.set("HTTP_500");
            var rec500 = controller.recordings("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "ALL");
            assertThat(rec500.segments()).isEmpty();
            assertThat(rec500.warnings()).isNotEmpty();

            var pb500 = controller.playbackUrl("SCS", "CAM-04", null, null, null, null, "2026-12-25T09:05:30+08:00");
            assertThat(pb500.status()).isEqualTo("RECORDING_GAP");
            assertThat(pb500.playUrl()).isNull();

            mockMode.set("TIMEOUT");
            var pbTimeout = controller.playbackUrl("SCS", "CAM-04", null, null, null, null, "2026-12-25T09:05:30+08:00");
            assertThat(pbTimeout.status()).isEqualTo("RECORDING_GAP");
            assertThat(pbTimeout.playUrl()).isNull();

            mockMode.set("OVERSIZED");
            var recOversized = controller.recordings("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "ALL");
            assertThat(recOversized.segments()).isEmpty();
            assertThat(recOversized.warnings()).isNotEmpty();

            // 7) 路径穿越、双斜杠、/./、末尾 / 与 URL 混入 clipId 均被 400 拦截
            for (String badClipId : List.of(
                    "../../etc/passwd.mp4",
                    "2026-12-25//CAM-04/a.mp4",
                    "2026-12-25/./CAM-04/a.mp4",
                    "2026-12-25/CAM-04/",
                    "http://evil.example.com/a.mp4",
                    "http:/evil.example.com/a.mp4")) {
                assertThatThrownBy(() -> controller.playbackUrl("SCS", "CAM-04",
                        "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "MP4", badClipId, null))
                        .as("非法 clipId 必须被 400 拦截: %s", badClipId)
                        .isInstanceOf(ApiException.class)
                        .hasMessageContaining("clipId");
            }
        } finally {
            dtsMock.stop(0);
        }
    }

    @Test
    @DisplayName("DtsVideoGatewayClient SSRF 防护与公开媒体地址净化：放行受控 dts-api 与公网 HTTPS，拦截云元数据/未授权私网/账密")
    void dtsGatewaySsrfAndPublicMediaUrlProtection() {
        Set<String> allowed = Set.of("dts-api", "dts-api.bpoc-cloud.svc.cluster.local");

        // 放行受控集群内 DTS 与公网 HTTPS
        DtsVideoGatewayClient.validateGatewayBaseUrl("http://dts-api.bpoc-cloud.svc.cluster.local:20989", allowed, false);
        DtsVideoGatewayClient.validateGatewayBaseUrl("http://dts-api:20989", allowed, false);
        DtsVideoGatewayClient.validateGatewayBaseUrl("https://dts.bproject.de5.net", allowed, false);

        // 拦截云元数据、FQDN 尾点、2/3 段 BSD IPv4、十六进制/八进制 IPv4、特殊 IPv6、未白名单内网、明文账密、非法协议、外网明文 HTTP
        for (String dangerous : List.of(
                "http://169.254.169.254/latest/meta-data",
                "http://100.100.100.200/latest/meta-data",
                "http://metadata.google.internal/computeMetadata/v1",
                "http://metadata.google.internal./computeMetadata/v1",
                "http://localhost.:20989",
                "http://other-service.bpoc-cloud.svc.cluster.local.:8080",
                "http://127.1:20989",
                "http://10.1:20989",
                "http://169.254.43518/latest/meta-data",
                "https://169.254.43518/latest/meta-data",
                "https://0x7f.0.0.1/x",
                "https://0177.0.0.1/x",
                "https://[::10.0.0.1]:20989",
                "https://[64:ff9b::10.0.0.1]:20989",
                "https://[100::1]:20989",
                "https://[2001:db8::1]:20989",
                "http://10.0.0.8:20989",
                "http://192.168.1.50:20989",
                "http://172.16.0.10:20989",
                "http://127.0.0.1:20989",
                "http://other-service.bpoc-cloud.svc.cluster.local:8080",
                "https://admin:SecretPass@dts.bproject.de5.net",
                "file:///etc/passwd",
                "rtsp://10.0.0.1:554/stream1",
                "http://dts.bproject.de5.net")) {
            assertThatThrownBy(() -> DtsVideoGatewayClient.validateGatewayBaseUrl(dangerous, allowed, false))
                    .as("SSRF 必须阻断: %s", dangerous)
                    .isInstanceOf(IllegalArgumentException.class);
            DtsVideoGatewayClient rejected = new DtsVideoGatewayClient(
                    dangerous, "", "tok", DtsVideoGatewayClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, false, 1000, 1000, 65536, MAPPER);
            assertThat(rejected.isConfigured()).as("非法地址 %s 必须禁用客户端", dangerous).isFalse();
        }

        // 禁止将 *.svc.cluster.local 或含凭据地址配置为 media-public-base-url
        DtsVideoGatewayClient badPublic = new DtsVideoGatewayClient(
                "http://dts-api.bpoc-cloud.svc.cluster.local:20989",
                "http://dts-api.bpoc-cloud.svc.cluster.local:20989",
                "tok", DtsVideoGatewayClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, false, 1000, 1000, 65536, MAPPER);
        assertThat(badPublic.isConfigured()).isTrue();
        assertThat(badPublic.mediaPublicBaseUrl()).isEmpty();
        // 非标准域（无请求上下文）且无公开媒体基址时返回 null，绝不返回必 404 的相对 /api/v1/dts/video/media/... 路径
        assertThat(badPublic.resolveBrowserPlayUrl("/api/v1/dts/video/media/playback/CAM-04?clipId=a.mp4")).isNull();
        // 内网标准 Referer 下映射为固定常量 https://dts.bpoc.internal
        bindContextWithReferer(scopedContext("PROJECT_B", "SHEN_TIE"), "https://scs.bpoc.internal/alarms");
        assertThat(badPublic.resolveBrowserPlayUrl("/api/v1/dts/video/media/playback/CAM-04?clipId=a.mp4"))
                .isEqualTo("https://dts.bpoc.internal/api/v1/dts/video/media/playback/CAM-04?clipId=a.mp4")
                .doesNotContain("svc.cluster.local");

        // 含敏感查询参数、编码绕过（%2e%2e / %252e%252e / %5c / %74oken=）或账密的回放 URL 拒绝透出
        for (String unsafePlayUrl : List.of(
                "/api/v1/dts/video/media/playback/CAM-04?token=secret123",
                "/api/v1/dts/video/media/playback/CAM-04?%74oken=secret123",
                "/api/v1/dts/video/media/playback/CAM-04?%2574oken=secret123",
                "/api/v1/dts/video/media/playback/%2e%2e/%2e%2e/secret",
                "/api/v1/dts/video/media/playback/%252e%252e/%252e%252e/secret",
                "/api/v1/dts/video/media/playback/..%5csecret",
                "/api/v1/dts/video/media/playback/CAM-04?clipId=%252e%252e%252fetc%252fpasswd",
                "https://admin:pass@dts.bproject.de5.net/api/v1/dts/video/media/playback/CAM-04",
                "rtsp://10.0.0.1/live")) {
            assertThat(badPublic.resolveBrowserPlayUrl(unsafePlayUrl))
                    .as("非法或编码绕过回放地址必须拒收: %s", unsafePlayUrl)
                    .isNull();
        }
        // VideoSegmentService.sanitizeLegacySegmentStreamUrl 同步封死编码穿越与解码后敏感参数
        assertThat(VideoSegmentService.sanitizeLegacySegmentStreamUrl("/api/v1/video/stream/01.m3u8"))
                .isEqualTo("/api/v1/video/stream/01.m3u8");
        assertThat(VideoSegmentService.sanitizeLegacySegmentStreamUrl("/api/v1/video/%252e%252e/secret.m3u8")).isNull();
        assertThat(VideoSegmentService.sanitizeLegacySegmentStreamUrl("/api/v1/video/stream/01.m3u8?%74oken=leak")).isNull();
        assertThat(VideoSegmentService.sanitizeLegacySegmentStreamUrl("/other/arbitrary/path.mp4")).isNull();
    }

    // ==================== Carbon High Review 8 项缺陷精准回归 ====================

    @Test
    @DisplayName("P1-1 & P3-1：videoServiceToken 优先于 sys/legacy token；401/403 与 404 状态码提示精准区分")
    void p11ServiceTokenPrecedenceAndP31UpstreamStatusDistinction() throws Exception {
        AtomicReference<String> receivedToken = new AtomicReference<>();
        AtomicInteger statusToReturn = new AtomicInteger(200);

        HttpServer dtsMock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        dtsMock.createContext("/api/v1/dts/video/recordings", ex -> {
            receivedToken.set(ex.getRequestHeaders().getFirst("X-SSO-Service-Token"));
            int st = statusToReturn.get();
            byte[] b = (st == 200
                    ? "{\"ok\":true,\"upstreamStatus\":\"READY\",\"segments\":[]}"
                    : "{\"ok\":false,\"message\":\"err\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(st, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        dtsMock.createContext("/api/v1/dts/video/playback-url", ex -> {
            receivedToken.set(ex.getRequestHeaders().getFirst("X-SSO-Service-Token"));
            int st = statusToReturn.get();
            byte[] b = "{\"ok\":false}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(st, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        dtsMock.start();
        String gwUrl = "http://127.0.0.1:" + dtsMock.getAddress().getPort();
        try {
            // 1) videoServiceToken 优先于 sysServiceToken 与 legacyIamServiceToken
            DtsVideoGatewayClient videoFirst = new DtsVideoGatewayClient(
                    gwUrl, "https://dts.bproject.de5.net",
                    "video-dedicated-tok", "sys-tok", "legacy-iam-tok",
                    DtsVideoGatewayClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, true, 500, 500, 65536, MAPPER);
            videoFirst.searchRecordings("SCS", "CAM-04", "2026-12-25T09:00:00+08:00", "2026-12-25T09:05:00+08:00", "ALL", "PROJECT_B", "SHEN_TIE");
            assertThat(receivedToken.get()).isEqualTo("video-dedicated-tok");

            // 2) videoServiceToken 为空时回退 sysServiceToken
            DtsVideoGatewayClient sysFallback = new DtsVideoGatewayClient(
                    gwUrl, "https://dts.bproject.de5.net",
                    "   ", "sys-tok", "legacy-iam-tok",
                    DtsVideoGatewayClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, true, 500, 500, 65536, MAPPER);
            sysFallback.searchRecordings("SCS", "CAM-04", "2026-12-25T09:00:00+08:00", "2026-12-25T09:05:00+08:00", "ALL", "PROJECT_B", "SHEN_TIE");
            assertThat(receivedToken.get()).isEqualTo("sys-tok");

            // 3) 两者皆空时回退 legacyIamServiceToken
            DtsVideoGatewayClient legacyFallback = new DtsVideoGatewayClient(
                    gwUrl, "https://dts.bproject.de5.net",
                    "", "", "legacy-iam-tok",
                    DtsVideoGatewayClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, true, 500, 500, 65536, MAPPER);
            legacyFallback.searchRecordings("SCS", "CAM-04", "2026-12-25T09:00:00+08:00", "2026-12-25T09:05:00+08:00", "ALL", "PROJECT_B", "SHEN_TIE");
            assertThat(receivedToken.get()).isEqualTo("legacy-iam-tok");

            // 4) P3-1：401 / 403 / 404 / 503 上游状态码提示精准区分
            statusToReturn.set(401);
            var rec401 = videoFirst.searchRecordings("SCS", "CAM-04", "2026-12-25T09:00:00+08:00", "2026-12-25T09:05:00+08:00", "ALL", "PROJECT_B", "SHEN_TIE");
            assertThat(rec401.upstreamStatus()).isEqualTo("AUTH_FAILED");
            assertThat(rec401.note()).contains("APP_VIDEO_MEDIA_GATEWAY_SERVICE_TOKEN");
            var pb401 = videoFirst.getPlaybackUrl("SCS", "CAM-04", "2026-12-25T09:00:00+08:00", "2026-12-25T09:05:00+08:00", null, null, null, null, "PROJECT_B", "SHEN_TIE", 60);
            assertThat(pb401.status()).isEqualTo("RECORDING_GAP");
            assertThat(pb401.message()).contains("APP_VIDEO_MEDIA_GATEWAY_SERVICE_TOKEN");

            statusToReturn.set(404);
            var rec404 = videoFirst.searchRecordings("SCS", "CAM-99", "2026-12-25T09:00:00+08:00", "2026-12-25T09:05:00+08:00", "ALL", "PROJECT_B", "SHEN_TIE");
            assertThat(rec404.upstreamStatus()).isEqualTo("RESOURCE_NOT_FOUND");
            assertThat(rec404.note()).contains("404").contains("尚未同步");
            var pb404 = videoFirst.getPlaybackUrl("SCS", "CAM-99", "2026-12-25T09:00:00+08:00", "2026-12-25T09:05:00+08:00", null, null, null, null, "PROJECT_B", "SHEN_TIE", 60);
            assertThat(pb404.status()).isEqualTo("RECORDING_GAP");
            assertThat(pb404.message()).contains("404").contains("尚未同步");

            statusToReturn.set(503);
            var rec503 = videoFirst.searchRecordings("SCS", "CAM-04", "2026-12-25T09:00:00+08:00", "2026-12-25T09:05:00+08:00", "ALL", "PROJECT_B", "SHEN_TIE");
            assertThat(rec503.upstreamStatus()).isEqualTo("GATEWAY_UNAVAILABLE");
            assertThat(rec503.note()).contains("503").contains("暂不可达");
        } finally {
            dtsMock.stop(0);
        }
    }

    @Test
    @DisplayName("P1-2 & P1-3：异租户同名 CAM-04 不穿透 DTS、拆分 totalCount/mappingsJson 作用域、多 activeScope 同条匹配与 L1_SUPER 查 CAM-25")
    void p12CrossTenantSameCameraNoDtsPenetrationAndP13ScopedSplitAndSuperLookup() throws Exception {
        AtomicInteger dtsCallCount = new AtomicInteger(0);
        HttpServer dtsMock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        dtsMock.createContext("/api/v1/dts/video/recordings", ex -> {
            dtsCallCount.incrementAndGet();
            byte[] b = """
                    {"ok":true,"upstreamStatus":"READY","segments":[{"cameraId":"CAM-04","clipId":"2026-12-25/CAM-04/c.mp4","startTime":"2026-12-25T09:03:00+08:00","endTime":"2026-12-25T09:06:00+08:00","profile":"SUB","codec":"H264","sizeBytes":1024,"type":"TIMED"}]}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        dtsMock.createContext("/api/v1/dts/video/playback-url", ex -> {
            dtsCallCount.incrementAndGet();
            byte[] b = """
                    {"ok":true,"status":"READY","playUrl":"/api/v1/dts/video/media/playback/CAM-04?clipId=2026-12-25%2FCAM-04%2Fc.mp4","format":"MP4","durationSec":180,"startOffsetSec":150,"seekable":true,"speedSupported":[0.5,1,2,4]}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        dtsMock.start();

        String shenTieMappings = """
                [{"cameraCode":"CAM-04","nameZh":"沈铁钢筋库07跨","nameEn":"ShenTie Bay 07","areaCode":"REBAR_HANDOVER","deviceCodes":["BC-07"],"enabled":true}]
                """;
        AtomicReference<String> lastSysQuery = new AtomicReference<>();
        HttpServer sysMock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sysMock.createContext("/api/v1/sys/configs/business-params", ex -> {
            String rawQuery = ex.getRequestURI().getRawQuery();
            lastSysQuery.set(rawQuery);
            String body;
            if (rawQuery != null && rawQuery.contains("projectId=PROJECT_B") && rawQuery.contains("regionId=SHEN_TIE")) {
                // 沈铁：REGION_SYSTEM 25 路配置
                body = MAPPER.writeValueAsString(Map.of("code", 0, "data", Map.of(
                        "items", List.of(
                                Map.of("key", "video.camera.totalCount", "value", "25", "scopeKind", "REGION_SYSTEM"),
                                Map.of("key", "video.camera.mappingsJson", "value", shenTieMappings, "scopeKind", "REGION_SYSTEM")
                        ))));
            } else if (rawQuery != null && rawQuery.contains("projectId=PROJECT_C")) {
                // PROJECT_C：仅在 REGION_SYSTEM 改了 totalCount=4，mappingsJson 继承自 GLOBAL 沈铁清单 -> 绝不能污染 PROJECT_C
                body = MAPPER.writeValueAsString(Map.of("code", 0, "data", Map.of(
                        "items", List.of(
                                Map.of("key", "video.camera.totalCount", "value", "4", "scopeKind", "REGION_SYSTEM"),
                                Map.of("key", "video.camera.mappingsJson", "value", shenTieMappings, "scopeKind", "GLOBAL")
                        ))));
            } else if (rawQuery != null && rawQuery.contains("projectId=PROJECT_B") && rawQuery.contains("regionId=XIZANG_TIE")) {
                // PROJECT_B/XIZANG_TIE：PROJECT 级（PROJECT_B）配置绝不能污染 XIZANG_TIE
                body = MAPPER.writeValueAsString(Map.of("code", 0, "data", Map.of(
                        "items", List.of(
                                Map.of("key", "video.camera.totalCount", "value", "25", "scopeKind", "PROJECT"),
                                Map.of("key", "video.camera.mappingsJson", "value", shenTieMappings, "scopeKind", "PROJECT")
                        ))));
            } else {
                // 未传 projectId/regionId 时 SYS 只返 GLOBAL 默认 8 路（模拟线上未命中 REGION_SYSTEM）
                body = MAPPER.writeValueAsString(Map.of("code", 0, "data", Map.of(
                        "items", List.of(
                                Map.of("key", "video.camera.totalCount", "value", "8", "scopeKind", "GLOBAL")
                        ))));
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        sysMock.start();

        var ds = new DriverManagerDataSource(
                "jdbc:h2:mem:vid_p123_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate h2 = new JdbcTemplate(ds);
        h2.execute("CREATE SCHEMA safety");
        h2.execute("""
                CREATE TABLE safety.device_camera (
                    id BIGSERIAL PRIMARY KEY,
                    camera_code VARCHAR(64) NOT NULL,
                    camera_name VARCHAR(128),
                    area_code VARCHAR(64),
                    rtsp_url VARCHAR(256),
                    health_code VARCHAR(32),
                    external_channel_id VARCHAR(64),
                    project_id VARCHAR(64),
                    region_id VARCHAR(64),
                    subsystem_code VARCHAR(32),
                    is_deleted BOOLEAN DEFAULT FALSE
                )
                """);
        // 三个租户都拥有同名机位 CAM-04
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, external_channel_id, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-04", "沈铁04相机", "REBAR_HANDOVER", null, "ONLINE", "NVR-ST-04", "PROJECT_B", "SHEN_TIE", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, external_channel_id, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-04", "C项目同名04相机", "EAST_GATE", null, "ONLINE", "NVR-C-04", "PROJECT_C", "SITE_C1", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, external_channel_id, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-04", "藏铁同名04相机", "TIPPER_WORKZONE", null, "ONLINE", "NVR-XZ-04", "PROJECT_B", "XIZANG_TIE", "SCS");
        ScsDatabaseSchemas.configure("safety", "safety");

        SysEffectiveConfigClient sysClient = new SysEffectiveConfigClient(
                "http://127.0.0.1:" + sysMock.getAddress().getPort(), "sys-tok", "SCS", 1500, 30, MAPPER);
        DtsVideoGatewayClient dtsClient = new DtsVideoGatewayClient(
                "http://127.0.0.1:" + dtsMock.getAddress().getPort(), "https://dts.bproject.de5.net",
                "video-tok", "", "",
                DtsVideoGatewayClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, true, 500, 500, 65536, MAPPER);
        VideoSegmentService svc = new VideoSegmentService(
                h2, MAPPER, FIXED_CLOCK, "CAD-ZSB-V1.1", null, 15L, 30L, "", "", 300L, "PROJECT_B", "SHEN_TIE");
        ReflectionTestUtils.setField(svc, "sysEffectiveConfigClient", sysClient);
        ReflectionTestUtils.setField(svc, "dtsVideoGatewayClient", dtsClient);
        VideoSegmentController controller = new VideoSegmentController(svc);

        try {
            // 1) P1-2：异租户 PROJECT_C/SITE_C1 查询同名 CAM-04 -> 走本地诚实降级，绝不穿透调 DTS（dtsCallCount 保持 0）
            bindContext(scopedContext("PROJECT_C", "SITE_C1"), "https://scs.bproject.de5.net");
            var recC = controller.recordings("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "ALL", null, null);
            assertThat(recC.segments()).isEmpty();
            var pbC = controller.playbackUrl("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "MP4", null, null, null, null);
            assertThat(pbC.status()).isEqualTo("RECORDING_GAP");
            assertThat(pbC.playUrl()).isNull();
            assertThat(dtsCallCount.get()).isZero();

            // 1b) 异租户 PROJECT_B/XIZANG_TIE 查询同名 CAM-04 同样绝不穿透 DTS，且不受 PROJECT_B PROJECT 级配置污染
            bindContext(scopedContext("PROJECT_B", "XIZANG_TIE"), "https://scs.bproject.de5.net");
            var camsXz = svc.listCameras("SCS", null, null, null, null);
            assertThat(camsXz.cameras()).extracting(VideoSegmentService.VideoCameraMeta::cameraCode)
                    .containsExactly("CAM-04");
            assertThat(camsXz.cameras().get(0).nameZh()).isEqualTo("藏铁同名04相机");
            var pbXz = controller.playbackUrl("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "MP4", null, null, null, null);
            assertThat(pbXz.status()).isEqualTo("RECORDING_GAP");
            assertThat(dtsCallCount.get()).isZero();

            // 2) P1-3（拆分 totalCount / mappingsJson）：PROJECT_C 仅改 totalCount=4，绝不带入 GLOBAL 沈铁 mappingsJson（名称与 deviceCodes）
            bindContext(scopedContext("PROJECT_C", "SITE_C1"), "https://scs.bproject.de5.net");
            var camsC = svc.listCameras("SCS", null, null, null, null);
            assertThat(camsC.total()).isEqualTo(4);
            var cam04C = camsC.cameras().stream().filter(c -> "CAM-04".equals(c.cameraCode())).findFirst().orElseThrow();
            assertThat(cam04C.nameZh()).isEqualTo("C项目同名04相机");
            assertThat(cam04C.nameZh()).doesNotContain("沈铁");
            assertThat(cam04C.deviceCodes()).isEmpty();
            // 同时验证 VideoDynamicConfig 精确拆分覆盖字段
            var dynC = sysClient.videoDynamicConfig("PROJECT_C", "SITE_C1");
            assertThat(dynC.totalCountScopedOverride()).isTrue();
            assertThat(dynC.totalCountScopeKind()).isEqualTo("REGION_SYSTEM");
            assertThat(dynC.mappingsScopedOverride()).isFalse();
            assertThat(dynC.mappingsScopeKind()).isEqualTo("GLOBAL");

            // 3) P1-3（受限用户跨租户探测拦截）：PROJECT_C 传 projectId=PROJECT_B, regionId=SHEN_TIE 调三接口全返 403
            assertThatThrownBy(() -> controller.liveUrl("SCS", "CAM-04", "SUB", "WEBRTC", "PROJECT_B", "SHEN_TIE"))
                    .isInstanceOf(ApiException.class).hasMessageContaining("不在当前授权作用域");
            assertThatThrownBy(() -> controller.recordings("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "ALL", "PROJECT_B", "SHEN_TIE"))
                    .isInstanceOf(ApiException.class).hasMessageContaining("不在当前授权作用域");
            assertThatThrownBy(() -> controller.playbackUrl("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "MP4", null, null, "PROJECT_B", "SHEN_TIE"))
                    .isInstanceOf(ApiException.class).hasMessageContaining("不在当前授权作用域");
            assertThat(dtsCallCount.get()).isZero();

            // 4) P1-3（多 activeScope 统一同条 ScopeTriple）：不拼出未授权混合元组 (PROJECT_B, SITE_C1) 或 (PROJECT_C, SHEN_TIE)
            bindContext(multiScopeContext("PROJECT_B", "SHEN_TIE", List.of(
                    new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS"),
                    new ScopeTriple("PROJECT_C", "SITE_C1", "SCS")
            )), "https://scs.bproject.de5.net");
            // 仅传 projectId=PROJECT_C -> 匹配第 2 条 (PROJECT_C, SITE_C1)，不混拼第 1 条的 SHEN_TIE，且不穿透 DTS
            var multiOnlyProjC = svc.listCameras("SCS", "PROJECT_C", null, null, null);
            assertThat(multiOnlyProjC.projectId()).isEqualTo("PROJECT_C");
            assertThat(multiOnlyProjC.regionId()).isEqualTo("SITE_C1");
            var multiOnlyRegC = svc.listCameras("SCS", null, "SITE_C1", null, null);
            assertThat(multiOnlyRegC.projectId()).isEqualTo("PROJECT_C");
            assertThat(multiOnlyRegC.regionId()).isEqualTo("SITE_C1");
            var multiPbOnlyProjC = controller.playbackUrl("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "MP4", null, null, "PROJECT_C", null);
            assertThat(multiPbOnlyProjC.status()).isEqualTo("RECORDING_GAP");
            assertThat(dtsCallCount.get()).isZero();
            // 故意跨条混传 (PROJECT_B, SITE_C1) -> 直接拦截
            assertThat(svc.listCameras("SCS", "PROJECT_B", "SITE_C1", null, null).cameras()).isEmpty();
            assertThatThrownBy(() -> controller.playbackUrl("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "MP4", null, null, "PROJECT_B", "SITE_C1"))
                    .isInstanceOf(ApiException.class).hasMessageContaining("不在当前授权作用域");

            // 5) P1-3（L1_SUPER 查 CAM-25 带/不带 projectId/regionId）：
            //    不传参走沈铁基线按 (PROJECT_B, SHEN_TIE) 拉取 SYS 25 路配置，绝不误报 404
            bindContext(globalContext(), "https://scs.bproject.de5.net");
            var superCam25NoParam = controller.recordings("SCS", "CAM-25",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "ALL", null, null);
            assertThat(superCam25NoParam.cameraCode()).isEqualTo("CAM-25");
            assertThat(lastSysQuery.get()).contains("projectId=PROJECT_B").contains("regionId=SHEN_TIE");
            assertThat(dtsCallCount.get()).isEqualTo(1);

            var superCam25WithParam = controller.playbackUrl("SCS", "CAM-25",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "MP4", null, null, "PROJECT_B", "SHEN_TIE");
            assertThat(superCam25WithParam.status()).isEqualTo("READY");
            assertThat(superCam25WithParam.playUrl()).startsWith("https://dts.bproject.de5.net/");
            assertThat(dtsCallCount.get()).isEqualTo(2);

            // L1_SUPER 显式查 PROJECT_B/XIZANG_TIE：不读沈铁 25 路（CAM-25 应 404），查同名 CAM-04 绝不穿透 DTS
            assertThatThrownBy(() -> controller.recordings("SCS", "CAM-25",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "ALL", "PROJECT_B", "XIZANG_TIE"))
                    .isInstanceOf(ApiException.class).hasMessageContaining("不在当前授权范围");
            int callsBeforeSuperXz = dtsCallCount.get();
            var superXzCam04 = controller.playbackUrl("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "MP4", null, null, "PROJECT_B", "XIZANG_TIE");
            assertThat(superXzCam04.status()).isEqualTo("RECORDING_GAP");
            assertThat(dtsCallCount.get()).isEqualTo(callsBeforeSuperXz);

            // 6) 正向验证：沈铁租户查 CAM-04 正常命中 DTS 网关
            bindContext(scopedContext("PROJECT_B", "SHEN_TIE"), "https://scs.bproject.de5.net");
            var stPb = controller.playbackUrl("SCS", "CAM-04",
                    "2026-12-25T09:00:00+08:00", "2026-12-25T09:10:00+08:00", "MP4", null, null, "PROJECT_B", "SHEN_TIE");
            assertThat(stPb.status()).isEqualTo("READY");
            assertThat(stPb.playUrl()).startsWith("https://dts.bproject.de5.net/api/v1/dts/video/media/playback/CAM-04");
            assertThat(dtsCallCount.get()).isEqualTo(callsBeforeSuperXz + 1);
        } finally {
            sysClient.shutdown();
            sysMock.stop(0);
            dtsMock.stop(0);
        }
    }

    // ==================== 上下文构造辅助 ====================

    private static UserContext scopedContext(String projectId, String regionId) {
        ScopeTriple scope = new ScopeTriple(projectId, regionId, "SCS");
        var f = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(scope));
        return new UserContext(
                2, "u-" + projectId, "op_" + projectId, "u-" + projectId, "op_" + projectId,
                "L4_OPERATOR", false, "SCS", projectId, regionId, "SCS",
                ScopeSql.Mode.SCOPED, List.of(scope), List.of(scope),
                Set.of("OPERATOR"), Set.of("SCS:alarms"), Map.of("SCS:alarms", Set.of("VIEW")), Set.of(), "v1",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(),
                f.my_project_zone_info_template(), f.scope_params());
    }

    private static UserContext globalContext() {
        var f = ScopeSql.build(ScopeSql.Mode.GLOBAL, List.of());
        return new UserContext(
                2, "u-super", "l1_super", "u-super", "l1_super",
                "L1_SUPER", false, "SCS", null, null, "SCS",
                ScopeSql.Mode.GLOBAL, List.of(), List.of(),
                Set.of("SUPER_ADMIN"), Set.of("SCS:alarms"), Map.of("SCS:alarms", Set.of("VIEW")), Set.of(), "v1",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(),
                f.my_project_zone_info_template(), f.scope_params());
    }

    private static UserContext emptyScopeContext() {
        var f = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of());
        return new UserContext(
                2, "u-empty", "u-empty", "u-empty", "u-empty",
                "L4_OPERATOR", false, "SCS", "PROJECT_B", "SHEN_TIE", "SCS",
                ScopeSql.Mode.SCOPED, List.of(), List.of(),
                Set.of("OPERATOR"), Set.of("SCS:alarms"), Map.of("SCS:alarms", Set.of("VIEW")), Set.of(), "v1",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(),
                f.my_project_zone_info_template(), f.scope_params());
    }

    private static UserContext denyContext() {
        var f = ScopeSql.build(ScopeSql.Mode.DENY, List.of());
        return new UserContext(
                2, "u-deny", "u-deny", "u-deny", "u-deny", "L4_OPERATOR", true, "SCS",
                null, null, "SCS", ScopeSql.Mode.DENY, List.of(), List.of(),
                Set.of(), Set.of(), Map.of(), Set.of(), "v1",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(),
                f.my_project_zone_info_template(), f.scope_params());
    }

    private static UserContext multiScopeContext(String primaryProject, String primaryRegion, List<ScopeTriple> activeScope) {
        var f = ScopeSql.build(ScopeSql.Mode.SCOPED, activeScope);
        return new UserContext(
                2, "u-multi", "op_multi", "u-multi", "op_multi",
                "L2_PROJECT", false, "SCS", primaryProject, primaryRegion, "SCS",
                ScopeSql.Mode.SCOPED, activeScope, activeScope,
                Set.of("OPERATOR"), Set.of("SCS:alarms"), Map.of("SCS:alarms", Set.of("VIEW")), Set.of(), "v1",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(),
                f.my_project_zone_info_template(), f.scope_params());
    }

    private static void bindContext(UserContext ctx) {
        bindContext(ctx, null);
    }

    private static void bindContext(UserContext ctx, String originHeader) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/video/cameras");
        if (originHeader != null) {
            req.addHeader("Origin", originHeader);
        }
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    private static void bindContextWithReferer(UserContext ctx, String refererHeader) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/video/playback-url");
        if (refererHeader != null) {
            req.addHeader("Referer", refererHeader);
        }
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }
}
