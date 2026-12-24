package com.bproject.safety.module.dts;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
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
                .andExpect(jsonPath("$.alerts[?(@.event_id=='ALM-DTS-TEST-001')].detail_deep_link",
                        everyItem(startsWith("https://scs.bpoc.internal/safety/alerts?eventId=ALM-DTS-TEST-001&source=dts"))))
                .andExpect(jsonPath("$.items", hasSize(greaterThanOrEqualTo(1))));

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
                .andExpect(jsonPath("$.cameras").isArray())
                .andExpect(jsonPath("$.anti_collision_pairs", hasSize(greaterThanOrEqualTo(3))))
                .andExpect(jsonPath("$.interlocks", hasSize(greaterThanOrEqualTo(3))));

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
    }
}
