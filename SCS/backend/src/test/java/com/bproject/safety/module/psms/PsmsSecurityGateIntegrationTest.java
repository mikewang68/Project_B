package com.bproject.safety.module.psms;

import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.module.zone.service.ZoneStateService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 在真实开启 {@code app.security.enabled=true} 与 {@code SecurityInterceptor} 下验证
 * S1 → SCS 独立服务间 Bearer 通道（SCS-01 连通与权限隔离）。
 *
 * <p>验证重点：
 * <ol>
 *   <li>S1 持有合法 {@code SCS_PSMS_INBOUND_SERVICE_TOKEN} 可直通 6 组 S1→SCS 契约路由（无需浏览器 Cookie/CSRF）；</li>
 *   <li>缺凭据、错凭据、DTS 令牌一律 403 拒绝；</li>
 *   <li>S1 服务令牌绝不能调用 SCS 本侧操作员路由（revoke、outbox、active-orders），防止越权写操作。</li>
 * </ol>
 */
@SpringBootTest(properties = {
        "app.security.enabled=true",
        "app.security.browser-sso-only=false",
        "app.security.api-key=test-edge-api-key-security-gate-0123456789",
        "app.security.jwt-secret=test-jwt-secret-key-for-psms-security-gate-32bytes",
        "app.security.jwt-issuer=scs-psms-security-test",
        "app.psms-integration.enabled=true",
        "app.psms-integration.allow-loopback-http=false",
        "app.psms-integration.project-id=PROJECT_B",
        "app.psms-integration.region-id=SHEN_TIE",
        "app.psms-integration.site-id=SITE-ZSB-01",
        "app.psms-integration.inbound-service-token=psms-inbound-distinct-token-0123456789abcdef",
        "app.psms-integration.process-read-token=psms-read-distinct-token-0123456789abcdef",
        "app.psms-integration.revocation-callback-token=psms-callback-distinct-token-0123456789abcdef",
        "app.dts-integration.enabled=true",
        "app.dts-integration.inbound-service-token=dts-inbound-distinct-token-0123456789abcdef"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("SCS ↔ PSMS 真实安全拦截器鉴权与越权边界测试（SCS-01）")
class PsmsSecurityGateIntegrationTest {

    private static final String PSMS_INBOUND = "psms-inbound-distinct-token-0123456789abcdef";
    private static final String DTS_INBOUND = "dts-inbound-distinct-token-0123456789abcdef";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private PsmsZoneSignalService zoneSignalService;
    @Autowired
    private PsmsPermitLedgerService permitLedgerService;
    @Autowired
    private ZoneStateService zoneStateService;

    @BeforeEach
    void reset() {
        zoneSignalService.resetForTest();
        permitLedgerService.resetForTest();
        zoneStateService.apply("LOADING-A", false, false, 0, "隔离清场确认", true, true, true);
    }

    @Test
    @DisplayName("SCS-01 真实拦截器：合法 S1 凭据免 Cookie/CSRF 放行契约路由，无效/缺失/DTS 凭据 403，S1 不能调操作员撤销或发件箱")
    void realSecurityInterceptorEnforcesPsmsTokenSeparationAndRouteBoundaries() throws Exception {
        Map<String, Object> evidence = new LinkedHashMap<>();

        String signalBody = """
                {
                  "eventId": "SIG-SEC-20261228-01",
                  "source": "PSMS",
                  "projectId": "PROJECT_B",
                  "regionId": "SHEN_TIE",
                  "siteId": "SITE-ZSB-01",
                  "taskId": "TL-SEC-20261228-01",
                  "taskVersion": 1,
                  "areaCode": "A1",
                  "workPosition": "P01",
                  "operation": "ENABLE",
                  "effectiveAt": "2026-12-28T10:00:00+08:00"
                }
                """;

        // 1. 缺凭据 -> 403
        int noAuthStatus = mvc.perform(post("/api/v1/psms/zone-signals")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signalBody))
                .andExpect(status().isForbidden())
                .andReturn().getResponse().getStatus();
        evidence.put("missingAuthZoneSignalHttp", noAuthStatus);

        // 2. 错误凭据 -> 403
        int badAuthStatus = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer invalid-probe-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signalBody))
                .andExpect(status().isForbidden())
                .andReturn().getResponse().getStatus();
        evidence.put("invalidAuthZoneSignalHttp", badAuthStatus);

        // 3. DTS 令牌访问 PSMS 路由 -> 403（严禁跨系统令牌混用）
        int dtsOnPsmsStatus = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + DTS_INBOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signalBody))
                .andExpect(status().isForbidden())
                .andReturn().getResponse().getStatus();
        evidence.put("dtsTokenOnPsmsRouteHttp", dtsOnPsmsStatus);

        // 4. 合法 S1 凭据直通 POST /zone-signals（无需 Cookie/CSRF）
        String signalResp = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + PSMS_INBOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signalBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applyStatus", is("APPLIED")))
                .andExpect(jsonPath("$.physicalControlLinked", is(false)))
                .andReturn().getResponse().getContentAsString();
        evidence.put("validPsmsZoneSignal", objectMapper.readTree(signalResp));

        // 5. 合法 S1 凭据查不存在的 permit -> 404（非 403，且跨场站三元组返回 403）
        int missingPermitHttp = mvc.perform(get("/api/v1/psms/permits/P-NON-EXISTENT")
                        .header("Authorization", "Bearer " + PSMS_INBOUND)
                        .param("projectId", "PROJECT_B")
                        .param("regionId", "SHEN_TIE")
                        .param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isNotFound())
                .andReturn().getResponse().getStatus();
        evidence.put("missingPermitLookupHttp", missingPermitHttp);

        int wrongScopeHttp = mvc.perform(get("/api/v1/psms/permits/P-NON-EXISTENT")
                        .header("Authorization", "Bearer " + PSMS_INBOUND)
                        .param("projectId", "PROJECT_OTHER")
                        .param("regionId", "SHEN_TIE")
                        .param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isForbidden())
                .andReturn().getResponse().getStatus();
        evidence.put("crossProjectScopeHttp", wrongScopeHttp);

        // 6. S1 服务令牌调用 SCS 本侧操作员端点（revoke / outbox / active-orders）一律拒绝（非 2xx）
        int s1CallOutboxHttp = mvc.perform(get("/api/v1/psms/revocations/outbox")
                        .header("Authorization", "Bearer " + PSMS_INBOUND))
                .andExpect(status().is4xxClientError())
                .andReturn().getResponse().getStatus();
        int s1CallActiveOrdersHttp = mvc.perform(get("/api/v1/psms/active-orders")
                        .header("Authorization", "Bearer " + PSMS_INBOUND))
                .andExpect(status().is4xxClientError())
                .andReturn().getResponse().getStatus();
        int s1CallRevokeHttp = mvc.perform(post("/api/v1/psms/permits/P-ANY/revoke")
                        .header("Authorization", "Bearer " + PSMS_INBOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-UNAUTH",
                                  "reason": "越权撤销尝试",
                                  "evidenceRef": "EV-UNAUTH",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """))
                .andExpect(status().is4xxClientError())
                .andReturn().getResponse().getStatus();
        evidence.put("s1BlockedFromOperatorOutboxHttp", s1CallOutboxHttp);
        evidence.put("s1BlockedFromOperatorActiveOrdersHttp", s1CallActiveOrdersHttp);
        evidence.put("s1BlockedFromOperatorRevokeHttp", s1CallRevokeHttp);

        java.nio.file.Path out = java.nio.file.Path.of("target/psms-security-gate-evidence.json");
        java.nio.file.Files.createDirectories(out.getParent());
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), evidence);
    }
}
