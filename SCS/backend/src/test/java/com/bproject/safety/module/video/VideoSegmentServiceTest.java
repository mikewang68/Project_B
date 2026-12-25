package com.bproject.safety.module.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsDatabaseSchemas;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.security.enabled=false",
        "app.demo.seed-enabled=false"
})
@DisplayName("视频片段查询与复盘 videoIndex 适配：降级不 500、schema 容错、新字段齐全、时间窗、耗时与兜底标记")
class VideoSegmentServiceTest {

    @Autowired private MockMvc mvc;
    @Autowired private VideoSegmentService service;
    @Autowired private ObjectMapper mapper;
    @Autowired(required = false) private JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        ScsDatabaseSchemas.resetDefaults();
    }

    @AfterEach
    void restore() {
        ScsDatabaseSchemas.resetDefaults();
    }

    // ---------- 入参校验 ----------

    @Test
    @DisplayName("入参校验：缺摄像头编号与设备编码 400；时间倒挂 400；非法时间格式 400")
    void queryValidation() {
        assertThatThrownBy(() -> VideoSegmentQuery.of(null, null, null, null, null, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> VideoSegmentQuery.of(null, "CAM-01", null, null,
                "2026-12-25T10:00:00+08:00", "2026-12-25T09:00:00+08:00"))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> VideoSegmentQuery.of(null, "CAM-01", null, null, "not-a-time", null))
                .isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("默认系统码为 SCS；时间窗重叠判断正确")
    void defaultsAndOverlap() {
        VideoSegmentQuery q = VideoSegmentQuery.of(null, "CAM-01", null, null,
                "2026-12-25T10:00:00+08:00", "2026-12-25T10:30:00+08:00");
        assertThat(q.systemCode()).isEqualTo("SCS");
        assertThat(q.overlaps(OffsetDateTime.parse("2026-12-25T10:15:00+08:00"),
                OffsetDateTime.parse("2026-12-25T10:45:00+08:00"))).isTrue();
        assertThat(q.overlaps(OffsetDateTime.parse("2026-12-25T11:00:00+08:00"),
                OffsetDateTime.parse("2026-12-25T11:30:00+08:00"))).isFalse();
        assertThat(q.overlaps(null, null)).isTrue();
    }

    // ---------- 降级与 schema 容错 ----------

    @Test
    @DisplayName("无数据库连接时优雅降级为空列表 + warnings，绝不抛异常")
    void noJdbcDegrades() {
        VideoSegmentService isolated = new VideoSegmentService(null, mapper, Clock.systemDefaultZone(), "CAD-ZSB-V1.1");
        var result = isolated.query(VideoSegmentQuery.of(null, "CAM-01", null, null, null, null));
        assertThat(result.segments()).isEmpty();
        assertThat(result.warnings()).isNotEmpty();
        assertThat(result.lookupElapsedMs()).isNotNull();
        assertThat(result.systemCode()).isEqualTo("SCS");
    }

    @Test
    @DisplayName("safety 与 safety_legacy 两套 schema：表不存在时降级为空列表 + warnings，不 500")
    void bothSchemasDegradeWhenTableMissing() {
        for (String legacy : List.of("safety", "safety_legacy")) {
            ScsDatabaseSchemas.configure(legacy, "safety");
            VideoSegmentService scoped = new VideoSegmentService(jdbc, mapper, Clock.systemDefaultZone(), "CAD-ZSB-V1.1");
            var result = scoped.query(VideoSegmentQuery.of(null, "CAM-01", null, null, null, null));
            assertThat(result.segments()).as("schema=%s 不得抛异常且返回列表", legacy).isNotNull();
            assertThat(result.lookupElapsedMs()).isGreaterThanOrEqualTo(0L);
        }
    }

    @Test
    @DisplayName("HTTP 接口：空表/无表也返回 200 + warnings，且带 lookupElapsedMs")
    void httpEndpointDegradesWith200() throws Exception {
        mvc.perform(get("/api/v1/video/segments").param("cameraCode", "CAM-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.segments").isArray())
                .andExpect(jsonPath("$.warnings").isArray())
                .andExpect(jsonPath("$.lookupElapsedMs").isNumber())
                .andExpect(jsonPath("$.systemCode").value("SCS"));

        mvc.perform(get("/api/v1/video/segments").param("deviceCode", "CRANE-01")
                        .param("startTime", "2026-12-25T10:00:00+08:00")
                        .param("endTime", "2026-12-25T10:30:00+08:00"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.segments").isArray());

        mvc.perform(get("/api/v1/video/segments"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("lookupElapsedMs 远小于 3000ms（点设备调视频 ≤3s 指标）")
    void lookupIsFast() {
        var result = service.query(VideoSegmentQuery.of(null, "CAM-01", null, null, null, null));
        assertThat(result.lookupElapsedMs()).isLessThan(3000L);
    }

    @Test
    @DisplayName("权限映射到已登记的 safety:module:alert:view")
    void permissionMapping() {
        assertThat(com.bproject.safety.config.ScsRoutePermissions.required("GET", "/api/v1/video/segments"))
                .isEqualTo("safety:module:alert:view");
    }

    // ---------- review-pack videoIndex 向后兼容增强 ----------

    @Test
    @DisplayName("videoIndex 增强：原有字段全部保留，新增统一入参字段齐全，无流时如实标记不可播放")
    void enrichKeepsLegacyFieldsAndAddsNewOnes() {
        Map<String, Object> legacy = Map.of(
                "cameras", List.of(Map.of(
                        "cameraId", "CAM-01",
                        "clipId", "CLIP-9",
                        "status", "AVAILABLE",
                        "from", "2026-12-25T09:59:45+08:00",
                        "to", "2026-12-25T10:00:30+08:00")),
                "snapshots", List.of("snap-1.jpg"));
        var enriched = service.enrichReviewVideoIndex(legacy, "CRANE-01",
                OffsetDateTime.parse("2026-12-25T10:00:00+08:00"));

        // 原有字段一个不少、语义不变
        assertThat(enriched.path("cameras").get(0).path("cameraId").asText()).isEqualTo("CAM-01");
        assertThat(enriched.path("cameras").get(0).path("clipId").asText()).isEqualTo("CLIP-9");
        assertThat(enriched.path("cameras").get(0).path("status").asText()).isEqualTo("AVAILABLE");
        assertThat(enriched.path("cameras").get(0).path("from").asText()).isEqualTo("2026-12-25T09:59:45+08:00");
        assertThat(enriched.path("cameras").get(0).path("to").asText()).isEqualTo("2026-12-25T10:00:30+08:00");
        assertThat(enriched.path("snapshots").get(0).asText()).isEqualTo("snap-1.jpg");

        // 新增统一字段
        var cam = enriched.path("cameras").get(0);
        assertThat(cam.path("systemCode").asText()).isEqualTo("SCS");
        assertThat(cam.path("cameraCode").asText()).isEqualTo("CAM-01");
        assertThat(cam.path("startTime").asText()).isEqualTo("2026-12-25T09:59:45+08:00");
        assertThat(cam.path("endTime").asText()).isEqualTo("2026-12-25T10:00:30+08:00");
        assertThat(cam.has("streamUrl")).isTrue();
        assertThat(cam.path("playbackAvailable").isBoolean()).isTrue();
        assertThat(cam.path("sourceStatus").asText()).isIn("ONLINE", "NO_STREAM_CONFIGURED", "SIMULATED_PLACEHOLDER");
        assertThat(cam.path("attributionFallback").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("无现成片段时用未标归属的 CAD 锚点兜底，且仅兜底场景 attributionFallback=true")
    void fallbackOnlyWhenNoExistingClips() {
        var enriched = service.enrichReviewVideoIndex(Map.of("snapshots", List.of("snap-1.jpg")), "CRANE-01",
                OffsetDateTime.parse("2026-12-25T10:00:00+08:00"));
        assertThat(enriched.path("snapshots").get(0).asText()).isEqualTo("snap-1.jpg");
        assertThat(enriched.path("cameras").isArray()).isTrue();
        assertThat(enriched.path("cameras")).isNotEmpty();
        assertThat(enriched.path("attributionFallback").asBoolean()).isTrue();
        for (var cam : enriched.path("cameras")) {
            assertThat(cam.path("attributionFallback").asBoolean()).isTrue();
            assertThat(cam.path("playbackAvailable").asBoolean()).isFalse();
            assertThat(cam.path("streamUrl").isNull()).isTrue();
            assertThat(cam.path("sourceStatus").asText()).isEqualTo("NO_STREAM_CONFIGURED");
            assertThat(cam.path("fallbackHint").asText()).contains("暂未接入真实视频流");
            assertThat(cam.path("systemCode").asText()).isEqualTo("SCS");
        }
    }

    @Test
    @DisplayName("有现成片段时不触发兜底，attributionFallback 保持 false")
    void noFallbackWhenClipsExist() {
        var enriched = service.enrichReviewVideoIndex(Map.of("cameras", List.of(
                Map.of("cameraId", "CAM-02", "status", "UNAVAILABLE", "reason", "无片段"))),
                null, null);
        assertThat(enriched.path("cameras").get(0).path("attributionFallback").asBoolean()).isFalse();
        assertThat(enriched.path("cameras").get(0).path("playbackAvailable").asBoolean()).isFalse();
        assertThat(enriched.path("cameras").get(0).path("fallbackHint").asText()).contains("暂未接入真实视频流");
    }

    @Test
    @DisplayName("null 数据也不抛异常（优雅降级为兜底列表）")
    void nullDataIsSafe() {
        var enriched = service.enrichReviewVideoIndex(null, "VEH-07", null);
        assertThat(enriched).isNotNull();
        assertThat(enriched.path("cameras").isArray()).isTrue();
    }

    @Test
    @DisplayName("CAD 锚点相机列表可读且带 attributionFallback=true")
    void cadAnchorsReadable() {
        var anchors = service.cadAnchorCameras();
        assertThat(anchors).isNotEmpty();
        assertThat(anchors.get(0)).containsKeys("cameraCode", "cameraName", "zoneCode", "coordinateVersion",
                "pose", "streamUrl", "playbackAvailable", "sourceStatus", "fallbackHint", "attributionFallback");
    }

    // ---------- P0-01：真实 JDBC 命名参数绑定与多租户作用域隔离 ----------

    @Test
    @DisplayName("P0-01 真实 H2 JDBC：:cameraCode / :areaCode 参数绑定生效，且严格按租户隔离防 rtsp_url 跨租户泄露")
    void realJdbcNamedParamsAndMultiTenantIsolation() {
        var ds = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:vid_p0_01_" + java.util.UUID.randomUUID().toString().replace("-", "")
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
                """, "CAM-B1", "项目B相机", "EAST_GATE", "rtsp://secret-project-b/cam1", "ONLINE", "PROJECT_B", "SHEN_TIE", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-C1", "项目C相机", "GANTRY_WEST", "rtsp://project-c/cam1", "ONLINE", "PROJECT_C", "SITE_C1", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, NULL, NULL, NULL, FALSE)
                """, "CAM-LEGACY", "未归属相机", "EAST_GATE", "rtsp://unassigned/cam", "ONLINE");

        ScsDatabaseSchemas.configure("safety", "safety");
        VideoSegmentService realSvc = new VideoSegmentService(h2, mapper, Clock.systemDefaultZone(), "CAD-ZSB-V1.1");

        try {
            // 1) PROJECT_C 租户：按 cameraCode 查到本租户流（验证 :cameraCode 绑定不崩）
            bindScopedUser("PROJECT_C", "SITE_C1");
            var ownCam = realSvc.query(VideoSegmentQuery.of("SCS", "CAM-C1", null, null, null, null));
            assertThat(ownCam.segments()).hasSize(1);
            assertThat(ownCam.segments().get(0).cameraCode()).isEqualTo("CAM-C1");
            assertThat(ownCam.segments().get(0).streamUrl()).isEqualTo("rtsp://project-c/cam1");
            // P1-08：裸 rtsp:// 不可在浏览器 <video> 直接播放，必须标为 playbackAvailable=false 并给出转封装提示
            assertThat(ownCam.segments().get(0).playbackAvailable()).isFalse();
            assertThat(ownCam.segments().get(0).sourceStatus()).isEqualTo("ONLINE");

            // 2) PROJECT_C 按 deviceCode + areaCode 查询（验证 :areaCode 绑定不崩）
            var ownArea = realSvc.query(VideoSegmentQuery.of("SCS", null, "CRANE-C1", "GANTRY_WEST", null, null));
            assertThat(ownArea.segments()).hasSize(1);
            assertThat(ownArea.segments().get(0).cameraCode()).isEqualTo("CAM-C1");

            // 3) PROJECT_C 越权查 PROJECT_B 与未归属相机：严禁泄露 rtsp_url
            var crossTenant = realSvc.query(VideoSegmentQuery.of("SCS", "CAM-B1", null, null, null, null));
            assertThat(crossTenant.segments()).isEmpty();
            var legacyCam = realSvc.query(VideoSegmentQuery.of("SCS", "CAM-LEGACY", null, null, null, null));
            assertThat(legacyCam.segments()).isEmpty();

            // 4) DENY 作用域：严禁返回任何摄像头
            bindDenyUser();
            var denied = realSvc.query(VideoSegmentQuery.of("SCS", "CAM-C1", null, null, null, null));
            assertThat(denied.segments()).isEmpty();
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    @DisplayName("P0-01 真实 H2 JDBC：device_camera 缺少租户归属列时，对受限租户 fail-closed 返回空列表绝不泄流")
    void missingAttributionColumnsFailClosedForScopedTenant() {
        var ds = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:vid_noattr_" + java.util.UUID.randomUUID().toString().replace("-", "")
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
                    health_code VARCHAR(32)
                )
                """);
        h2.update("INSERT INTO safety.device_camera (camera_code, camera_name, area_code, rtsp_url, health_code) VALUES (?, ?, ?, ?, ?)",
                "CAM-B1", "裸表相机", "EAST_GATE", "rtsp://secret/cam1", "ONLINE");

        ScsDatabaseSchemas.configure("safety", "safety");
        VideoSegmentService realSvc = new VideoSegmentService(h2, mapper, Clock.systemDefaultZone(), "CAD-ZSB-V1.1");
        try {
            bindScopedUser("PROJECT_C", "SITE_C1");
            var res = realSvc.query(VideoSegmentQuery.of("SCS", "CAM-B1", null, null, null, null));
            assertThat(res.segments()).isEmpty();
            assertThat(res.warnings()).anyMatch(w -> w.contains("缺少归属列"));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    @DisplayName("P1-18 / HC-07 / HC-18 支持台账真实 area 优先关联、匹配 CAM-05(REBAR_HANDOVER) 与 CR/BS 前缀、前后扩展窗可配置")
    void matchesRebarHandoverCam05AndLedgerAreaAndCustomWindow() {
        var ds = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:vid_p1_18_" + java.util.UUID.randomUUID().toString().replace("-", "")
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
                """, "CAM-05", "货4线轨道衡与钢材门吊高位球机", "REBAR_HANDOVER", null, "OFFLINE", "PROJECT_B", "SHEN_TIE", "SCS");
        h2.update("""
                INSERT INTO safety.device_camera
                (camera_code, camera_name, area_code, rtsp_url, health_code, project_id, region_id, subsystem_code, is_deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """, "CAM-03", "水泥筒仓库底散装通道枪机", "SILO_LOADING", null, "OFFLINE", "PROJECT_B", "SHEN_TIE", "SCS");

        var collisionRepo = org.mockito.Mockito.mock(com.bproject.safety.module.collision.repository.CollisionRepository.class);
        var eqDevice = new com.bproject.safety.module.collision.model.DemoCollisionDevice();
        eqDevice.id = "EQ-99";
        eqDevice.area = "REBAR_HANDOVER";
        org.mockito.Mockito.when(collisionRepo.findById("EQ-99")).thenReturn(java.util.Optional.of(eqDevice));

        ScsDatabaseSchemas.configure("safety", "safety");
        VideoSegmentService customSvc = new VideoSegmentService(
                h2, mapper, Clock.systemDefaultZone(), "CAD-ZSB-V1.1",
                collisionRepo, 20L, 45L, "");

        assertThat(customSvc.query(VideoSegmentQuery.of("SCS", null, "CRANE-01", null, null, null)).segments())
                .extracting(VideoSegmentService.VideoSegment::cameraCode).contains("CAM-05");
        assertThat(customSvc.query(VideoSegmentQuery.of("SCS", null, "CR-02", null, null, null)).segments())
                .extracting(VideoSegmentService.VideoSegment::cameraCode).contains("CAM-05");
        assertThat(customSvc.query(VideoSegmentQuery.of("SCS", null, "BS-01", null, null, null)).segments())
                .extracting(VideoSegmentService.VideoSegment::cameraCode).contains("CAM-03");
        // 台账真实 area 优先匹配，不依赖编码前缀
        assertThat(customSvc.query(VideoSegmentQuery.of("SCS", null, "EQ-99", null, null, null)).segments())
                .extracting(VideoSegmentService.VideoSegment::cameraCode).contains("CAM-05");

        // 可配置前后窗口 -20s / +45s
        var base = OffsetDateTime.parse("2026-12-25T10:00:00+08:00");
        var enriched = customSvc.enrichReviewVideoIndex(Map.of(), "CRANE-01", base);
        assertThat(enriched.path("cameras").get(0).path("startTime").asText()).isEqualTo(base.minusSeconds(20).toString());
        assertThat(enriched.path("cameras").get(0).path("endTime").asText()).isEqualTo(base.plusSeconds(45).toString());
    }

    private static void bindScopedUser(String projectId, String regionId) {
        var scope = new com.bproject.iam.context.ScopeTriple(projectId, regionId, "SCS");
        var f = com.bproject.iam.context.ScopeSql.build(com.bproject.iam.context.ScopeSql.Mode.SCOPED, List.of(scope));
        var ctx = new com.bproject.iam.context.UserContext(
                2, "u-test", "u-test", "u-test", "u-test", "L4_OPERATOR", false, "SCS",
                projectId, regionId, "SCS", com.bproject.iam.context.ScopeSql.Mode.SCOPED,
                List.of(scope), List.of(scope), java.util.Set.of("OPERATOR"), java.util.Set.of(),
                Map.of("SCS:alarms", java.util.Set.of("VIEW")), java.util.Set.of(), "v1",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(), f.my_project_zone_info_template(), f.scope_params());
        var req = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/video/segments");
        com.bproject.safety.config.ScsCentralScope.bind(req, ctx);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(req));
    }

    private static void bindDenyUser() {
        var f = com.bproject.iam.context.ScopeSql.build(com.bproject.iam.context.ScopeSql.Mode.DENY, List.of());
        var ctx = new com.bproject.iam.context.UserContext(
                2, "u-deny", "u-deny", "u-deny", "u-deny", "L4_OPERATOR", true, "SCS",
                null, null, "SCS", com.bproject.iam.context.ScopeSql.Mode.DENY,
                List.of(), List.of(), java.util.Set.of(), java.util.Set.of(),
                Map.of(), java.util.Set.of(), "v1",
                f.my_info(), f.my_project_zone_info(), f.my_info_template(), f.my_project_zone_info_template(), f.scope_params());
        var req = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/video/segments");
        com.bproject.safety.config.ScsCentralScope.bind(req, ctx);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(req));
    }
}
