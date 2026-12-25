package com.bproject.safety.module.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsDatabaseSchemas;
import com.bproject.safety.config.ScsLocalPolicy;
import com.bproject.safety.config.ScsRoutePermissions;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 契约三（SYS-E-12）四个标准只读视频接口专项安全与多租户隔离集成测试（app.security.enabled=true）。
 */
@SpringBootTest(properties = {
        "app.security.enabled=true",
        "app.security.browser-sso-only=false",
        "app.security.api-key=video-contract3-unit-api-key-0123456789",
        "app.security.jwt-secret=video-contract3-unit-jwt-secret-0123456789abcdef",
        "app.security.jwt-issuer=iam",
        "app.demo.seed-enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("契约三 SYS-E-12 四只读视频接口安全、多租户隔离与 Mode.DENY 短路测试")
class VideoContract3SecurityIntegrationTest {

    private static final String JWT_SECRET = "video-contract3-unit-jwt-secret-0123456789abcdef";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;

    @BeforeEach
    void resetSchemas() {
        ScsDatabaseSchemas.resetDefaults();
    }

    @AfterEach
    void cleanup() {
        ScsDatabaseSchemas.resetDefaults();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("app.security.enabled=true：无凭据 401、合法 JWT 放行 4 个只读口、严禁任何写/PTZ 控制方法")
    void securityEnabledProtectsAllFourVideoEndpointsAndRejectsWrites() throws Exception {
        // 无凭据全部 401
        for (String uri : List.of(
                "/api/v1/video/cameras",
                "/api/v1/video/live-url?cameraCode=CAM-07",
                "/api/v1/video/recordings?cameraCode=CAM-07&startTime=2026-12-25T10:00:00%2B08:00&endTime=2026-12-25T10:30:00%2B08:00",
                "/api/v1/video/playback-url?cameraCode=CAM-07&startTime=2026-12-25T10:00:00%2B08:00&endTime=2026-12-25T10:00:45%2B08:00")) {
            mvc.perform(get(uri)).andExpect(status().isUnauthorized());
        }

        String validJwt = signHs256("u-scs-op", List.of("OPERATOR"), "scs");
        String wrongAudJwt = signHs256("u-wms-op", List.of("OPERATOR"), "wms");
        String readonlyJwt = signHs256("u-audit-ro", List.of("PLATFORM_AUDITOR_READONLY"), "scs");

        // 跨受众 JWT -> 403
        mvc.perform(get("/api/v1/video/cameras").header(HttpHeaders.AUTHORIZATION, "Bearer " + wrongAudJwt))
                .andExpect(status().isForbidden());

        // 合法 JWT：4 个只读口全部 200 且满足契约结构
        mvc.perform(get("/api/v1/video/cameras")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt)
                        .param("deviceCode", "TIPPER-02"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cameras[*].cameraCode", containsInAnyOrder("CAM-02", "CAM-07")))
                .andExpect(jsonPath("$.cameras[?(@.cameraCode=='CAM-07')].cadX", everyItem(is(3862.0))))
                .andExpect(jsonPath("$.cameras[?(@.cameraCode=='CAM-07')].cadY", everyItem(is(1528.0))))
                .andExpect(jsonPath("$.cameras[?(@.cameraCode=='CAM-07')].cadZ", everyItem(is(12.4))));

        mvc.perform(get("/api/v1/video/live-url")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt)
                        .param("cameraCode", "CAM-08"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cameraCode", is("CAM-08")))
                .andExpect(jsonPath("$.playUrl", nullValue()))
                .andExpect(jsonPath("$.protocol", is("UNBOUND")))
                .andExpect(jsonPath("$.profile", is("SUB")));

        // 支持 epoch 毫秒时间戳与 10 位 Unix 秒时间戳（P2-2）
        mvc.perform(get("/api/v1/video/recordings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt)
                        .param("cameraCode", "CAM-08")
                        .param("startTime", "1798164000000")
                        .param("endTime", "1798164060000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.segments", empty()));

        long secStart = Instant.parse("2026-12-25T02:00:00Z").getEpochSecond();
        long secEnd = secStart + 45L;
        mvc.perform(get("/api/v1/video/recordings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt)
                        .param("cameraCode", "CAM-08")
                        .param("startTime", String.valueOf(secStart))
                        .param("endTime", String.valueOf(secEnd)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startTime", is("2026-12-25T10:00+08:00")))
                .andExpect(jsonPath("$.endTime", is("2026-12-25T10:00:45+08:00")));

        mvc.perform(get("/api/v1/video/playback-url")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt)
                        .param("cameraCode", "CAM-08")
                        .param("startTime", String.valueOf(secStart))
                        .param("endTime", String.valueOf(secEnd))
                        .param("format", "HLS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.durationSec", is(45)));

        mvc.perform(get("/api/v1/video/playback-url")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt)
                        .param("cameraCode", "CAM-08")
                        .param("startTime", "2026-12-25T10:00:00+08:00")
                        .param("endTime", "2026-12-25T10:01:00+08:00")
                        .param("format", "HLS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.playUrl", nullValue()))
                .andExpect(jsonPath("$.durationSec", is(60)))
                .andExpect(jsonPath("$.seekable", is(false)))
                .andExpect(jsonPath("$.speedSupported", is(false)))
                .andExpect(jsonPath("$.status", is("RECORDING_GAP")));

        // 只读审计角色：读放行、视频写路径无任何写处理器 405，其余写路径硬拦截 403
        mvc.perform(get("/api/v1/video/cameras").header(HttpHeaders.AUTHORIZATION, "Bearer " + readonlyJwt))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/video/cameras")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + readonlyJwt)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/api/v1/fences")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + readonlyJwt)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());

        // ★1.3.1 零云台/控制接口：POST/PUT/DELETE 一律 404/405 拒绝
        mvc.perform(post("/api/v1/video/cameras")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(put("/api/v1/video/live-url")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(delete("/api/v1/video/cameras")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/api/v1/video/ptz")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt))
                .andExpect(status().isNotFound());

        // 参数校验 400
        mvc.perform(get("/api/v1/video/live-url").header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/video/recordings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt)
                        .param("cameraCode", "CAM-01")
                        .param("startTime", "2026-12-25T11:00:00+08:00")
                        .param("endTime", "2026-12-25T10:00:00+08:00"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("ScsCentralScope / ScsRoutePermissions / ScsLocalPolicy：四只读视频口完整接入权限边界")
    void centralScopeAndLocalPolicyBoundaries() {
        UserContext alarmViewer = scopedContext("PROJECT_C", "SITE_C1", Map.of("SCS:alarms", Set.of("VIEW")), false);
        UserContext ruleOnlyViewer = scopedContext("PROJECT_C", "SITE_C1", Map.of("SCS:rules", Set.of("VIEW")), false);
        var policy = new ScsLocalPolicy(mapper, "");
        var okActor = new ScsLocalPolicy.Actor("u1", "op1", Set.of("OPERATOR"),
                Set.of("safety:module:alert:view"), false, false, alarmViewer);
        var deniedActor = new ScsLocalPolicy.Actor("u2", "op2", Set.of("OPERATOR"),
                Set.of("safety:module:rule:view"), false, false, ruleOnlyViewer);

        for (String path : List.of(
                "/api/v1/video/cameras",
                "/api/v1/video/live-url",
                "/api/v1/video/recordings",
                "/api/v1/video/playback-url",
                "/api/v1/video/segments")) {
            assertThat(ScsRoutePermissions.required("GET", path)).isEqualTo("safety:module:alert:view");
            assertThat(ScsCentralScope.permits(alarmViewer, "GET", path)).isTrue();
            assertThat(ScsCentralScope.permits(ruleOnlyViewer, "GET", path)).isFalse();
            assertThat(ScsCentralScope.permits(alarmViewer, "POST", path)).isFalse();
            assertThat(policy.permits(okActor, "GET", path)).isTrue();
            assertThat(policy.permits(deniedActor, "GET", path)).isFalse();
            assertThat(policy.permits(okActor, "POST", path)).isFalse();
        }
    }

    @Test
    @DisplayName("真实 H2 多租户隔离 + Mode.DENY 短路 + 严禁泄露摄像头账密 + 可配流媒体网关签发")
    void multiTenantIsolationModeDenyAndCredentialProtection() {
        var ds = new DriverManagerDataSource(
                "jdbc:h2:mem:vid_c3_" + UUID.randomUUID().toString().replace("-", "")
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
                """, "CAM-07", "2#翻箱棚监控", "TIPPER_WORKZONE",
                "rtsp://admin:SuperSecretPass@10.99.0.7:554/stream1", "ONLINE", "NVR-CH07",
                "PROJECT_B", "SHEN_TIE", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, external_channel_id, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-C1", "C项目门吊监控", "REBAR_HANDOVER",
                "rtsp://camuser:AnotherSecret@10.88.0.1:554/stream1", "ONLINE", "NVR-C01",
                "PROJECT_C", "SITE_C1", "SCS");

        ScsDatabaseSchemas.configure("safety", "safety");
        Clock clock = Clock.fixed(Instant.parse("2026-12-25T07:00:00Z"), ZoneId.of("Asia/Shanghai"));
        VideoSegmentService unconfiguredGatewaySvc = new VideoSegmentService(
                h2, mapper, clock, "CAD-ZSB-V1.1", null, 15L, 30L, "", "", 300L);
        VideoSegmentService configuredGatewaySvc = new VideoSegmentService(
                h2, mapper, clock, "CAD-ZSB-V1.1", null, 15L, 30L, "", "https://media.example.invalid/gw", 300L);
        // 含 userInfo 的流媒体网关配置必须被安全拒绝并降级为 UNBOUND
        VideoSegmentService credGatewaySvc = new VideoSegmentService(
                h2, mapper, clock, "CAD-ZSB-V1.1", null, 15L, 30L, "", "https://admin:leak@media.example.invalid/gw", 300L);

        // 1. PROJECT_C 租户：只看到 CAM-C1，看不到 PROJECT_B 的 CAM-07，且绝不泄露 RTSP 明文账密
        bindContext(scopedContext("PROJECT_C", "SITE_C1", Map.of("SCS:alarms", Set.of("VIEW")), false));
        var camsC = unconfiguredGatewaySvc.listCameras("SCS", null, null, null, null);
        assertThat(camsC.cameras()).extracting(VideoSegmentService.VideoCameraMeta::cameraCode)
                .containsExactly("CAM-C1");
        assertThat(camsC.cameras().get(0).externalChannelId()).isEqualTo("NVR-C01");
        // PROJECT_C 不混入沈铁 CAD 坐标
        assertThat(camsC.cameras().get(0).cadX()).isNull();

        // 篡改 projectId=PROJECT_B 探测跨租户摄像头 -> 返回空
        var crossProbe = unconfiguredGatewaySvc.listCameras("SCS", "PROJECT_B", "SHEN_TIE", null, null);
        assertThat(crossProbe.cameras()).isEmpty();

        // 跨租户拉 CAM-07 实时流/录像/回放 -> 404 拒绝
        assertThatThrownBy(() -> unconfiguredGatewaySvc.issueLiveUrl("SCS", "CAM-07", "SUB", "WEBRTC"))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> unconfiguredGatewaySvc.searchRecordings(
                "SCS", "CAM-07", "2026-12-25T10:00:00+08:00", "2026-12-25T10:10:00+08:00", "ALL"))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> unconfiguredGatewaySvc.issuePlaybackUrl(
                "SCS", "CAM-07", "2026-12-25T10:00:00+08:00", "2026-12-25T10:10:00+08:00", "HLS", null))
                .isInstanceOf(ApiException.class);

        // 未配置流媒体网关时，即使 DB 有 rtsp_url 含明文账密，live-url 仍诚实返回 playUrl=null, protocol=UNBOUND
        var unboundLive = unconfiguredGatewaySvc.issueLiveUrl("SCS", "CAM-C1", "SUB", "WEBRTC");
        assertThat(unboundLive.playUrl()).isNull();
        assertThat(unboundLive.protocol()).isEqualTo("UNBOUND");

        // 含明文凭据的网关配置自动拒收并降级 UNBOUND
        var credRejectedLive = credGatewaySvc.issueLiveUrl("SCS", "CAM-C1", "SUB", "WEBRTC");
        assertThat(credRejectedLive.playUrl()).isNull();
        assertThat(credRejectedLive.protocol()).isEqualTo("UNBOUND");

        // 合法外部流媒体网关：签发短期无凭据播放地址，绝不包含摄像头密码或 rtsp://
        var signedLive = configuredGatewaySvc.issueLiveUrl("SCS", "CAM-C1", "SUB", "WEBRTC");
        assertThat(signedLive.protocol()).isEqualTo("WEBRTC");
        assertThat(signedLive.playUrl()).startsWith("https://media.example.invalid/gw/live/whep/CAM-C1?");
        assertThat(signedLive.playUrl()).doesNotContain("AnotherSecret").doesNotContain("camuser").doesNotContain("rtsp");

        // 2. PROJECT_B/SHEN_TIE 租户：融合 DB 台账与 CAD-ZSB-V1.1 三维锚点
        bindContext(scopedContext("PROJECT_B", "SHEN_TIE", Map.of("SCS:alarms", Set.of("VIEW")), false));
        var camsB = unconfiguredGatewaySvc.listCameras("SCS", null, null, null, "TIPPER-02");
        assertThat(camsB.cameras()).hasSize(1);
        assertThat(camsB.cameras().get(0).cameraCode()).isEqualTo("CAM-07");
        assertThat(camsB.cameras().get(0).cadX()).isEqualTo(3862.0);
        assertThat(camsB.cameras().get(0).cadY()).isEqualTo(1528.0);
        assertThat(camsB.cameras().get(0).cadZ()).isEqualTo(12.4);

        // 3. Mode.DENY 短路：零数据泄露
        bindContext(denyContext());
        assertThat(unconfiguredGatewaySvc.listCameras("SCS", null, null, null, null).cameras()).isEmpty();
        assertThat(unconfiguredGatewaySvc.searchRecordings(
                "SCS", "CAM-07", "2026-12-25T10:00:00+08:00", "2026-12-25T10:10:00+08:00", "ALL").segments()).isEmpty();
        assertThatThrownBy(() -> unconfiguredGatewaySvc.issueLiveUrl("SCS", "CAM-07", "SUB", "WEBRTC"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("禁止访问");
        assertThatThrownBy(() -> unconfiguredGatewaySvc.issuePlaybackUrl(
                "SCS", "CAM-07", "2026-12-25T10:00:00+08:00", "2026-12-25T10:10:00+08:00", "HLS", null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("禁止访问");
    }

    @Test
    @DisplayName("P1-V1：真实 DB 下 listCameras 严格下推 projectId/regionId（L1_SUPER、多区域 L2、JWT 及无归属表 fail-closed）")
    void p1V1RealDbFiltersByProjectAndRegionAndFailsClosedWhenUnattributed() {
        var ds = new DriverManagerDataSource(
                "jdbc:h2:mem:vid_p1v1_" + UUID.randomUUID().toString().replace("-", "")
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
                """, "CAM-07", "2#翻箱棚监控", "TIPPER_WORKZONE",
                "rtsp://media.local/cam07", "ONLINE", "NVR-CH07", "PROJECT_B", "SHEN_TIE", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, external_channel_id, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-XZ1", "藏铁翻箱棚监控", "TIPPER_WORKZONE",
                "rtsp://media.local/camxz1", "ONLINE", "NVR-XZ01", "PROJECT_B", "XIZANG_TIE", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, external_channel_id, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-C1", "C项目门吊监控", "REBAR_HANDOVER",
                "rtsp://media.local/camc1", "ONLINE", "NVR-C01", "PROJECT_C", "SITE_C1", "SCS");

        ScsDatabaseSchemas.configure("safety", "safety");
        Clock clock = Clock.fixed(Instant.parse("2026-12-25T07:00:00Z"), ZoneId.of("Asia/Shanghai"));
        VideoSegmentService svc = new VideoSegmentService(
                h2, mapper, clock, "CAD-ZSB-V1.1", null, 15L, 30L, "", "", 300L);

        // 1. L1_SUPER（Mode.GLOBAL）查 XIZANG_TIE：只命中 CAM-XZ1，不混入 SHEN_TIE/PROJECT_C，不贴沈铁 CAD
        bindContext(globalContext());
        var superXz = svc.listCameras("SCS", "PROJECT_B", "XIZANG_TIE", null, null);
        assertThat(superXz.cameras()).extracting(VideoSegmentService.VideoCameraMeta::cameraCode)
                .containsExactly("CAM-XZ1");
        assertThat(superXz.cameras().get(0).cadX()).isNull();
        // 查不存在区域返回空
        assertThat(svc.listCameras("SCS", "PROJECT_B", "EMPTY_REGION", null, null).cameras()).isEmpty();
        // 查 PROJECT_C 只命中 CAM-C1
        var superC = svc.listCameras("SCS", "PROJECT_C", "SITE_C1", null, null);
        assertThat(superC.cameras()).extracting(VideoSegmentService.VideoCameraMeta::cameraCode)
                .containsExactly("CAM-C1");
        assertThat(superC.cameras().get(0).cadX()).isNull();

        // 2. 多区域 L2（activeScope=[SHEN_TIE, XIZANG_TIE]）查 XIZANG_TIE 不混入 SHEN_TIE
        bindContext(multiScopeContext("PROJECT_B", "SHEN_TIE", List.of(
                new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS"),
                new ScopeTriple("PROJECT_B", "XIZANG_TIE", "SCS"))));
        var l2Xz = svc.listCameras("SCS", "PROJECT_B", "XIZANG_TIE", null, null);
        assertThat(l2Xz.cameras()).extracting(VideoSegmentService.VideoCameraMeta::cameraCode)
                .containsExactly("CAM-XZ1");
        assertThat(l2Xz.cameras().get(0).cadX()).isNull();
        var l2St = svc.listCameras("SCS", "PROJECT_B", "SHEN_TIE", null, null);
        assertThat(l2St.cameras()).extracting(VideoSegmentService.VideoCameraMeta::cameraCode)
                .containsExactly("CAM-07");
        assertThat(l2St.cameras().get(0).cadX()).isEqualTo(3862.0);

        // 3. JWT 无中央上下文（ctx == null）查 XIZANG_TIE 同样精准下推过滤
        RequestContextHolder.resetRequestAttributes();
        var jwtXz = svc.listCameras("SCS", "PROJECT_B", "XIZANG_TIE", null, null);
        assertThat(jwtXz.cameras()).extracting(VideoSegmentService.VideoCameraMeta::cameraCode)
                .containsExactly("CAM-XZ1");

        // 4. 缺归属列的旧表（!hasAttribution）：传入 projectId/regionId 时必须 fail-closed 返回空
        h2.execute("CREATE SCHEMA legacy_no_attr");
        h2.execute("""
                CREATE TABLE legacy_no_attr.device_camera (
                    id BIGSERIAL PRIMARY KEY,
                    camera_code VARCHAR(64) NOT NULL,
                    camera_name VARCHAR(128),
                    area_code VARCHAR(64),
                    rtsp_url VARCHAR(256),
                    health_code VARCHAR(32)
                )
                """);
        h2.update("INSERT INTO legacy_no_attr.device_camera (camera_code, camera_name, area_code, rtsp_url, health_code) VALUES (?, ?, ?, ?, ?)",
                "CAM-07", "无归属摄像头", "TIPPER_WORKZONE", "rtsp://media.local/cam07", "ONLINE");
        ScsDatabaseSchemas.configure("legacy_no_attr", "legacy_no_attr");
        bindContext(globalContext());
        var noAttrFiltered = svc.listCameras("SCS", "PROJECT_B", "XIZANG_TIE", null, null);
        assertThat(noAttrFiltered.cameras()).isEmpty();
        assertThat(noAttrFiltered.warnings()).anyMatch(w -> w.contains("缺少归属列"));
    }

    @Test
    @DisplayName("P1-V2：/api/v1/video/segments 彻底屏蔽含明文账密或密码查询参数的 rtsp_url，保留无凭据测试流兼容")
    void p1V2LegacySegmentsMasksCredentialsAndInvalidUrls() {
        var ds = new DriverManagerDataSource(
                "jdbc:h2:mem:vid_p1v2_" + UUID.randomUUID().toString().replace("-", "")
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
                    project_id VARCHAR(64),
                    region_id VARCHAR(64),
                    subsystem_code VARCHAR(32),
                    is_deleted BOOLEAN DEFAULT FALSE
                )
                """);
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-CRED", "含账密摄像头", "TIPPER_WORKZONE",
                "rtsp://admin:SuperSecretPass@10.99.0.7:554/stream1", "ONLINE", "PROJECT_B", "SHEN_TIE", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-QPWD", "含查询密码摄像头", "TIPPER_WORKZONE",
                "rtsp://10.99.0.8:554/stream1?password=QuerySecret123", "ONLINE", "PROJECT_B", "SHEN_TIE", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-CLEAN", "无凭据摄像头", "TIPPER_WORKZONE",
                "rtsp://media.local/cam-clean", "ONLINE", "PROJECT_B", "SHEN_TIE", "SCS");

        ScsDatabaseSchemas.configure("safety", "safety");
        Clock clock = Clock.fixed(Instant.parse("2026-12-25T07:00:00Z"), ZoneId.of("Asia/Shanghai"));
        VideoSegmentService svc = new VideoSegmentService(
                h2, mapper, clock, "CAD-ZSB-V1.1", null, 15L, 30L, "", "", 300L);

        bindContext(scopedContext("PROJECT_B", "SHEN_TIE", Map.of("SCS:alarms", Set.of("VIEW")), false));
        var res = svc.query(VideoSegmentQuery.of("SCS", null, "TIPPER-02", null, null, null));
        assertThat(res.segments()).hasSize(3);

        var singleCred = svc.query(VideoSegmentQuery.of("SCS", "CAM-CRED", null, null, null, null));
        assertThat(singleCred.segments()).hasSize(1);
        assertThat(singleCred.segments().get(0).streamUrl()).isNull();
        assertThat(singleCred.segments().get(0).playbackAvailable()).isFalse();

        var credSeg = res.segments().stream().filter(s -> "CAM-CRED".equals(s.cameraCode())).findFirst().orElseThrow();
        assertThat(credSeg.streamUrl()).isNull();
        assertThat(credSeg.playbackAvailable()).isFalse();
        assertThat(credSeg.sourceStatus()).isEqualTo(VideoSegmentService.SOURCE_NO_STREAM);

        var qpwdSeg = res.segments().stream().filter(s -> "CAM-QPWD".equals(s.cameraCode())).findFirst().orElseThrow();
        assertThat(qpwdSeg.streamUrl()).isNull();
        assertThat(qpwdSeg.playbackAvailable()).isFalse();
        assertThat(qpwdSeg.sourceStatus()).isEqualTo(VideoSegmentService.SOURCE_NO_STREAM);

        var cleanSeg = res.segments().stream().filter(s -> "CAM-CLEAN".equals(s.cameraCode())).findFirst().orElseThrow();
        assertThat(cleanSeg.streamUrl()).isEqualTo("rtsp://media.local/cam-clean");
        // P1-08：裸 rtsp:// 不可直接由浏览器播放，仅 http/https 或站内 / 路径标 playbackAvailable=true
        assertThat(cleanSeg.playbackAvailable()).isFalse();
        assertThat(cleanSeg.sourceStatus()).isEqualTo(VideoSegmentService.SOURCE_ONLINE);

        assertThat(res.warnings()).anyMatch(w -> w.contains("明文凭据"));
        assertThat(res.toString()).doesNotContain("SuperSecretPass").doesNotContain("QuerySecret123");
    }

    @Test
    @DisplayName("P1-V3：受限租户仅认 activeScope（主归属 SHEN_TIE 切到 XIZANG_TIE 或空 activeScope 均严禁越权命中沈铁 CAD）")
    void p1V3ScopedActiveScopeOverridesPrimaryAndEmptyActiveScopeShortCircuits() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-25T07:00:00Z"), ZoneId.of("Asia/Shanghai"));
        // 无 DB 场景：重点验证不会通过 CAD 兜底泄露沈铁 CAM-01~08
        VideoSegmentService noDbSvc = new VideoSegmentService(
                null, mapper, clock, "CAD-ZSB-V1.1", null, 15L, 30L, "", "", 300L);

        // 1. 主归属 PROJECT_B/SHEN_TIE，但 activeScope 切到 PROJECT_B/XIZANG_TIE
        bindContext(multiScopeContext("PROJECT_B", "SHEN_TIE",
                List.of(new ScopeTriple("PROJECT_B", "XIZANG_TIE", "SCS"))));
        var switched = noDbSvc.listCameras("SCS", null, null, null, null);
        assertThat(switched.cameras()).isEmpty();
        assertThat(switched.projectId()).isEqualTo("PROJECT_B");
        assertThat(switched.regionId()).isEqualTo("XIZANG_TIE");
        assertThatThrownBy(() -> noDbSvc.issueLiveUrl("SCS", "CAM-07", "SUB", "WEBRTC"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("不在当前授权范围");
        assertThatThrownBy(() -> noDbSvc.searchRecordings(
                "SCS", "CAM-07", "2026-12-25T10:00:00+08:00", "2026-12-25T10:10:00+08:00", "ALL"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("不在当前授权范围");
        assertThatThrownBy(() -> noDbSvc.issuePlaybackUrl(
                "SCS", "CAM-07", "2026-12-25T10:00:00+08:00", "2026-12-25T10:10:00+08:00", "HLS", null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("不在当前授权范围");

        // 2. 主归属 PROJECT_B/SHEN_TIE，但 activeScope 为空 -> 四接口全量短路拒绝
        bindContext(multiScopeContext("PROJECT_B", "SHEN_TIE", List.of()));
        assertThat(noDbSvc.listCameras("SCS", null, null, null, null).cameras()).isEmpty();
        assertThat(noDbSvc.searchRecordings(
                "SCS", "CAM-07", "2026-12-25T10:00:00+08:00", "2026-12-25T10:10:00+08:00", "ALL").segments()).isEmpty();
        assertThatThrownBy(() -> noDbSvc.issueLiveUrl("SCS", "CAM-07", "SUB", "WEBRTC"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("禁止访问");
        assertThatThrownBy(() -> noDbSvc.issuePlaybackUrl(
                "SCS", "CAM-07", "2026-12-25T10:00:00+08:00", "2026-12-25T10:10:00+08:00", "HLS", null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("禁止访问");

        // 3. 多区域 L2（[XIZANG_TIE, SHEN_TIE]）：查 XIZANG_TIE 不返回沈铁 CAD，查 SHEN_TIE 正常返回
        bindContext(multiScopeContext("PROJECT_B", "XIZANG_TIE", List.of(
                new ScopeTriple("PROJECT_B", "XIZANG_TIE", "SCS"),
                new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS"))));
        assertThat(noDbSvc.listCameras("SCS", "PROJECT_B", "XIZANG_TIE", null, null).cameras()).isEmpty();
        assertThat(noDbSvc.listCameras("SCS", "PROJECT_B", "SHEN_TIE", null, null).cameras()).hasSize(8);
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

    private static UserContext multiScopeContext(String primaryProject, String primaryRegion,
                                                 List<ScopeTriple> activeScopes) {
        var f = ScopeSql.build(ScopeSql.Mode.SCOPED, activeScopes);
        return new UserContext(
                2, "u-multi", "l2_multi", "u-multi", "l2_multi",
                "L2_ADMIN", false, "SCS", primaryProject, primaryRegion, "SCS",
                ScopeSql.Mode.SCOPED, activeScopes, activeScopes,
                Set.of("OPERATOR"), Set.of("SCS:alarms"), Map.of("SCS:alarms", Set.of("VIEW")), Set.of(), "v1",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(),
                f.my_project_zone_info_template(), f.scope_params());
    }

    private static UserContext scopedContext(String projectId, String regionId,
                                             Map<String, Set<String>> menus, boolean readOnly) {
        ScopeTriple scope = new ScopeTriple(projectId, regionId, "SCS");
        var f = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(scope));
        return new UserContext(
                2, "u-" + projectId, "op_" + projectId, "u-" + projectId, "op_" + projectId,
                "L4_OPERATOR", readOnly, "SCS", projectId, regionId, "SCS",
                ScopeSql.Mode.SCOPED, List.of(scope), List.of(scope),
                Set.of("OPERATOR"), menus.keySet(), menus, Set.of(), "v1",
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

    private static void bindContext(UserContext ctx) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/video/cameras");
        ScsCentralScope.bind(req, ctx);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    private static String signHs256(String sub, List<String> roles, String aud) throws Exception {
        long exp = System.currentTimeMillis() / 1000 + 3600;
        String rolesJson = roles.stream().map(r -> "\"" + r + "\"").reduce((a, b) -> a + "," + b).orElse("");
        String payload = "{\"sub\":\"" + sub + "\",\"iss\":\"iam\",\"roles\":[" + rolesJson + "],\"aud\":\"" + aud + "\",\"exp\":" + exp + "}";
        String h = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String p = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String s = Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal((h + "." + p).getBytes(StandardCharsets.UTF_8)));
        return h + "." + p + "." + s;
    }
}
