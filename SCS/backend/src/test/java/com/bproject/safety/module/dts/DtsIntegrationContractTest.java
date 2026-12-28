package com.bproject.safety.module.dts;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsScopedReferenceData;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.repository.AlertRepository;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "app.security.enabled=true",
        "app.security.browser-sso-only=true",
        "app.security.api-key=dts-contract-unit-api-key-0123456789",
        "app.security.jwt-secret=dts-contract-unit-jwt-secret-0123456789abcdef",
        "app.security.jwt-issuer=iam",
        "app.dts-integration.enabled=true",
        "app.dts-integration.inbound-service-token=test-dts-readonly-service-token-001",
        "app.dts-integration.inbound-allowed-scopes=PROJECT_B:SHEN_TIE,PROJECT_B:XIZANG_TIE",
        "app.dts-integration.web-origin=https://scs.bpoc.internal"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("SCS ↔ S5(DTS) 服务端只读通道与标准视图契约测试")
class DtsIntegrationContractTest {

    private static final String DTS_AUTH = "Bearer test-dts-readonly-service-token-001";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AlertRepository alertRepository;

    @MockitoBean
    private ScsScopedReferenceData centralReferences;

    @BeforeEach
    void seedAlert() {
        Mockito.when(centralReferences.visible(
                ArgumentMatchers.eq(ScsCentralScope.Root.CAMERA),
                ArgumentMatchers.<Collection<Object>>any(),
                ArgumentMatchers.<Function<Object, String>>any()))
                .thenAnswer(inv -> {
                    var ctx = ScsCentralScope.current();
                    if (ctx != null && ctx.activeScope().stream().noneMatch(s -> "SHEN_TIE".equals(s.regionId()))) {
                        return List.of();
                    }
                    Collection<Object> input = inv.getArgument(1);
                    return List.copyOf(input);
                });

        DemoAlert alert = new DemoAlert();
        alert.id = "ALM-DTS-TEST-001";
        alert.title = "钢筋库07跨交接区人员越界告警";
        alert.riskCode = RiskLevels.SEVERE;
        alert.eventType = "电子围栏越界";
        alert.area = "钢筋库07跨交接区";
        alert.target = "CR-02";
        alert.source = "人员安全";
        alert.statusCode = "PENDING_CONFIRM";
        alert.decisionSourceType = DecisionSources.FENCE;
        alert.decisionSourceCode = "FENCE-REBAR-HANDOVER";
        alert.occurredAt = OffsetDateTime.parse("2026-12-24T08:00:00+08:00");
        alert.updatedAt = OffsetDateTime.parse("2026-12-24T08:00:05+08:00");
        alertRepository.save(alert);

        // 带工单号（TaskID）的告警，用于验证 DTS alerts 透出 task_id 与弹窗资格
        DemoAlert taskAlert = new DemoAlert();
        taskAlert.id = "ALM-DTS-TASK-002";
        taskAlert.title = "钢材卸车工单 TL-GY000001 区域提示";
        taskAlert.dedupKey = "TASK:TL-GY000001:FENCE";
        taskAlert.riskCode = RiskLevels.NORMAL;
        taskAlert.eventType = "电子围栏提示";
        taskAlert.area = "1# 移动翻箱卸料室";
        taskAlert.target = "TIPPER-02";
        taskAlert.source = "人员安全";
        taskAlert.statusCode = "PENDING_CONFIRM";
        taskAlert.decisionSourceType = DecisionSources.FENCE;
        taskAlert.decisionSourceCode = "FENCE-TIPPER-ZONE";
        taskAlert.occurredAt = OffsetDateTime.parse("2026-12-25T09:00:00+08:00");
        taskAlert.updatedAt = OffsetDateTime.parse("2026-12-25T09:00:05+08:00");
        alertRepository.save(taskAlert);

        // 联锁监视告警：带括号展示后缀的 target + 中文紧邻 TaskID 的首条时间线
        DemoAlert interlockAlert = new DemoAlert();
        interlockAlert.id = "ALM-DTS-INTERLOCK-003";
        interlockAlert.title = "CRANE-01检修联锁状态异常";
        interlockAlert.dedupKey = "COLLISION:CRANE-01:INTERLOCK:L6_MAINTENANCE";
        interlockAlert.riskCode = RiskLevels.URGENT;
        interlockAlert.eventType = "六层联锁节点异常";
        interlockAlert.target = "CRANE-01（检修联锁）";
        interlockAlert.source = "联锁监视";
        interlockAlert.statusCode = "PENDING_CONFIRM";
        interlockAlert.decisionSourceType = DecisionSources.FENCE;
        interlockAlert.occurredAt = OffsetDateTime.parse("2026-12-28T19:54:36+08:00");
        interlockAlert.updatedAt = OffsetDateTime.parse("2026-12-28T19:54:36+08:00");
        interlockAlert.timeline = List.of(com.bproject.safety.module.alert.model.TimelineEvent.event(
                interlockAlert.occurredAt, "19:54:36",
                "联锁节点CRANE-01:L6:TASK-SCS-JOINT-20261228状态异常：状态异常",
                "done", "CREATED", 1));
        alertRepository.save(interlockAlert);
    }

    @Test
    @DisplayName("browserSsoOnly=true 下：DTS 只读 Bearer 可访问标准口与全部白名单回退口")
    void dtsBearerAllowsReadonlyWhitelistUnderBrowserSsoOnly() throws Exception {
        mockMvc.perform(get("/api/v1/safety/dts/alerts")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("project_id", "PROJECT_B")
                        .param("region_id", "SHEN_TIE")
                        .param("site_id", "SITE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.project_id", is("PROJECT_B")))
                .andExpect(jsonPath("$.region_id", is("SHEN_TIE")))
                .andExpect(jsonPath("$.site_id", is("SITE-01")))
                .andExpect(jsonPath("$.coordinate_version", is("CAD-ZSB-V1.1")))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TEST-001')].severity",
                        everyItem(is("HIGH"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TEST-001')].summary",
                        everyItem(containsString("钢筋库07跨"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TEST-001')].zone_id",
                        everyItem(is("REBAR_HANDOVER"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TEST-001')].task_id",
                        everyItem(nullValue())))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TEST-001')].dts_popup_eligible",
                        everyItem(is(true))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TEST-001')].dtsPopupEligible",
                        everyItem(is(true))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TEST-001')].dts_push_min_level",
                        everyItem(is("WARNING"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TEST-001')].detail_deep_link",
                        everyItem(startsWith("https://scs.bpoc.internal/safety/alerts?eventId=ALM-DTS-TEST-001&source=dts"))))
                // 低于默认 WARNING 门槛的 NORMAL 告警必须仍保留在列表（绝不删除），仅标 dts_popup_eligible=false，且准确透出 task_id
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TASK-002')].task_id",
                        everyItem(is("TL-GY000001"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TASK-002')].dts_popup_eligible",
                        everyItem(is(false))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TASK-002')].dtsPopupEligible",
                        everyItem(is(false))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TASK-002')].detail_deep_link",
                        everyItem(containsString("taskId=TL-GY000001"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TASK-002')].camera_refs[0]",
                        everyItem(is("CAM-02"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TASK-002')].camera_refs[1]",
                        everyItem(is("CAM-07"))))
                // 联锁监视告警：TaskID 完整不截断，且 asset_id / device_code / asset_ids 均归一化为纯设备编码 CRANE-01
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-INTERLOCK-003')].task_id",
                        everyItem(is("TASK-SCS-JOINT-20261228"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-INTERLOCK-003')].detail_deep_link",
                        everyItem(containsString("taskId=TASK-SCS-JOINT-20261228"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-INTERLOCK-003')].asset_id",
                        everyItem(is("CRANE-01"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-INTERLOCK-003')].device_code",
                        everyItem(is("CRANE-01"))))
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-INTERLOCK-003')].asset_ids[0]",
                        everyItem(is("CRANE-01"))))
                .andExpect(jsonPath("$.items", hasSize(greaterThanOrEqualTo(3))));

        mockMvc.perform(get("/api/v1/safety/dts/overlay")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("project_id", "PROJECT_B")
                        .param("region_id", "SHEN_TIE")
                        .param("site_id", "SITE-ZSB-01")
                        .param("coordinate_version", "CAD-ZSB-V1.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.site_id", is("SITE-ZSB-01")))
                .andExpect(jsonPath("$.coordinate_version", is("CAD-ZSB-V1.1")))
                .andExpect(jsonPath("$.fences").isArray())
                // 8 路摄像头 CAM-01..08 全部携带完整三维锚点，WEBRTC 位于首位
                .andExpect(jsonPath("$.cameras", hasSize(8)))
                .andExpect(jsonPath("$.cameras[*].pose.x_m", hasSize(8)))
                .andExpect(jsonPath("$.cameras[*].heading_deg", hasSize(8)))
                .andExpect(jsonPath("$.cameras[*].pitch_deg", hasSize(8)))
                .andExpect(jsonPath("$.cameras[*].fov_deg", hasSize(8)))
                .andExpect(jsonPath("$.cameras[*].range_m", hasSize(8)))
                .andExpect(jsonPath("$.cameras[*].supported_stream_protocols[0]", everyItem(is("WEBRTC"))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-07')].zone_code", everyItem(is("TIPPER_WORKZONE"))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-07')].pose.x_m", everyItem(is(3862.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-07')].pose.y_m", everyItem(is(1528.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-07')].pose.z_m", everyItem(is(12.4))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-07')].heading_deg", everyItem(is(145.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-07')].pitch_deg", everyItem(is(-22.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-07')].fov_deg", everyItem(is(54.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-07')].range_m", everyItem(is(56.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-08')].zone_code", everyItem(is("SILO_LOADING"))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-08')].pose.x_m", everyItem(is(3816.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-08')].pose.y_m", everyItem(is(1582.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-08')].pose.z_m", everyItem(is(9.6))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-08')].heading_deg", everyItem(is(-90.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-08')].pitch_deg", everyItem(is(-16.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-08')].fov_deg", everyItem(is(52.0))))
                .andExpect(jsonPath("$.cameras[?(@.camera_id=='CAM-08')].range_m", everyItem(is(62.0))))
                .andExpect(jsonPath("$.anti_collision_pairs", hasSize(greaterThanOrEqualTo(3))))
                .andExpect(jsonPath("$.interlocks", hasSize(greaterThanOrEqualTo(3))));

        // 契约三：DTS 只读服务令牌可查询 SYS-E-12 四个视频只读口；deviceCode=TIPPER-02 返回 CAM-02 & CAM-07
        mockMvc.perform(get("/api/v1/video/cameras")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("systemCode", "DTS")
                        .param("projectId", "PROJECT_B")
                        .param("regionId", "SHEN_TIE")
                        .param("deviceCode", "TIPPER-02"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cameras[*].cameraCode", containsInAnyOrder("CAM-02", "CAM-07")));

        mockMvc.perform(get("/api/v1/video/cameras")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("projectId", "PROJECT_B")
                        .param("regionId", "XIZANG_TIE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cameras", empty()));

        mockMvc.perform(get("/api/v1/video/live-url")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("systemCode", "DTS")
                        .param("cameraCode", "CAM-07"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.playUrl", nullValue()))
                .andExpect(jsonPath("$.protocol", is("UNBOUND")));

        mockMvc.perform(get("/api/v1/video/recordings")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("cameraCode", "CAM-07")
                        .param("startTime", "2026-12-25T10:00:00+08:00")
                        .param("endTime", "2026-12-25T10:30:00+08:00"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.segments", empty()));

        mockMvc.perform(get("/api/v1/video/playback-url")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("cameraCode", "CAM-07")
                        .param("startTime", "2026-12-25T10:00:00+08:00")
                        .param("endTime", "2026-12-25T10:00:45+08:00"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.playUrl", nullValue()))
                .andExpect(jsonPath("$.durationSec", is(45)))
                .andExpect(jsonPath("$.seekable", is(false)))
                .andExpect(jsonPath("$.speedSupported", is(false)))
                .andExpect(jsonPath("$.status", is("RECORDING_GAP")));

        for (String path : new String[]{
                "/api/v1/fences",
                "/api/v1/ai-events",
                "/api/v1/cameras",
                "/api/v1/alerts",
                "/api/v1/collision/devices"
        }) {
            mockMvc.perform(get(path)
                            .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                            .param("regionId", "SHEN_TIE"))
                    .andExpect(status().isOk());
        }
    }

    @Test
    @DisplayName("非沈铁区域严格隔离，且坐标版本不匹配返回 400")
    void isolatedRegionAndCoordinateVersionValidation() throws Exception {
        mockMvc.perform(get("/api/v1/safety/dts/overlay")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("project_id", "PROJECT_B")
                        .param("region_id", "XIZANG_TIE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.region_id", is("XIZANG_TIE")))
                .andExpect(jsonPath("$.site_id", is("SITE-02")))
                .andExpect(jsonPath("$.anti_collision_pairs[?(@.pair_id=='ILK-CR02-BC07')]", empty()));

        mockMvc.perform(get("/api/v1/safety/dts/overlay")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("project_id", "PROJECT_B")
                        .param("region_id", "SHEN_TIE")
                        .param("coordinate_version", "CAD-ZSB-V1.0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("CAD-ZSB-V1.1")));
    }

    @Test
    @DisplayName("安全红线：写方法、非白名单路径、非法区域参数与错误/缺失凭据一律拦截")
    void enforcesReadOnlyAndWhitelistBoundaries() throws Exception {
        // 无凭据与错误凭据 -> 401
        mockMvc.perform(get("/api/v1/safety/dts/alerts"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/safety/dts/alerts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer wrong-dts-token"))
                .andExpect(status().isUnauthorized());

        // 写方法 -> 403
        mockMvc.perform(post("/api/v1/fences")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is("FORBIDDEN_READONLY_ROLE")));

        mockMvc.perform(put("/api/v1/fences/F-001")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/fences/F-001/disable")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is("FORBIDDEN_READONLY_ROLE")));

        mockMvc.perform(delete("/api/v1/fences/F-001")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH))
                .andExpect(status().isMethodNotAllowed());

        mockMvc.perform(post("/api/v1/alerts/ALM-DTS-TEST-001/confirm")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        // 白名单外 GET -> 403
        for (String forbiddenPath : new String[]{
                "/api/v1/rules",
                "/api/v1/ops/overview",
                "/api/v1/auth/me",
                "/api/v1/psms/active-orders"
        }) {
            mockMvc.perform(get(forbiddenPath)
                            .header(HttpHeaders.AUTHORIZATION, DTS_AUTH))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is("FORBIDDEN_READONLY_ROLE")));
        }

        // 非法 scope 参数 -> 403
        mockMvc.perform(get("/api/v1/fences")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("regionId", "UNASSIGNED"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is("FORBIDDEN_SCOPE_MISMATCH")));

        mockMvc.perform(get("/api/v1/fences")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("project_id", "PROJECT_B;DROP TABLE"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is("FORBIDDEN_SCOPE_MISMATCH")));

        // P1-03：未列入服务端 inbound-allowed-scopes 白名单的其他项目/区域参数一律 403 拒绝自铸越权
        mockMvc.perform(get("/api/v1/safety/dts/alerts")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("project_id", "PROJECT_C")
                        .param("region_id", "SHEN_TIE"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is("FORBIDDEN_SCOPE_MISMATCH")));

        mockMvc.perform(get("/api/v1/safety/dts/overlay")
                        .header(HttpHeaders.AUTHORIZATION, DTS_AUTH)
                        .param("project_id", "PROJECT_B")
                        .param("region_id", "HA_TIE"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is("FORBIDDEN_SCOPE_MISMATCH")));
    }
}
