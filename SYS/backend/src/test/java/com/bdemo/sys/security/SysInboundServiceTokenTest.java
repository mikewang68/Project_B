package com.bdemo.sys.security;

import com.bdemo.sys.config.ConfigController;
import com.bdemo.sys.config.ConfigService;
import com.bdemo.sys.log.LogService;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证内部入站服务令牌（SCS/WMS/IAM 后端拉取配置）与 SYS 回 IAM 验票的出站服务身份解耦：
 * 1. 多个下游调用方各自携带自身 audience 令牌时均可访问 /configs/effective 与 /configs/security-policy；
 * 2. 纯服务调用不依赖 bindings-file、scope-v2 或交互式 SSO 开关（只要显式配置了 ≥32 位入站令牌即可访问只读配置；未配置入站令牌时 Fail-Closed 503）；
 * 3. SYS 回 IAM verify-and-consume 始终使用自身 sys audience 令牌，不受入站令牌影响。
 */
class SysInboundServiceTokenTest {

    private static final String SYS_OUTBOUND_TOKEN = "sys-outbound-token-0123456789abcdef0123456789";
    private static final String SCS_INBOUND_TOKEN = "scs-service-token-0123456789abcdef0123456789abcd";
    private static final String WMS_INBOUND_TOKEN = "wms-service-token-0123456789abcdef0123456789abcd";

    @Test
    void multipleInboundTokensWorkWithoutBindingFileWhileDisabledSsoStaysFailClosed() {
        LoginUserLoader loader = mock(LoginUserLoader.class);
        SysSsoSessions enabled = new SysSsoSessions(
                loader, "http://iam.local/api/v1/iam", SYS_OUTBOUND_TOKEN, true, "",
                SCS_INBOUND_TOKEN + ", " + WMS_INBOUND_TOKEN);
        ReflectionTestUtils.setField(enabled, "scopeV2", false);

        enabled.authorizeService(SCS_INBOUND_TOKEN);
        enabled.authorizeService(WMS_INBOUND_TOKEN);
        enabled.authorizeService(SYS_OUTBOUND_TOKEN);

        assertThatThrownBy(() -> enabled.authorizeService("wrong-token"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode().value())
                .isEqualTo(403);
        assertThatThrownBy(() -> enabled.authorizeService(null))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode().value())
                .isEqualTo(403);
        assertThatThrownBy(() -> enabled.authorizeService("short"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode().value())
                .isEqualTo(403);

        // 交互式 SSO 开关与入站只读配置令牌解耦：SSO 未开启但已配置入站令牌时允许只读配置鉴权（供整合库合库后 IAM/SCS 拉配置）
        SysSsoSessions ssoOffInboundReady = new SysSsoSessions(
                loader, "http://iam.local/api/v1/iam", SYS_OUTBOUND_TOKEN, false, "",
                SCS_INBOUND_TOKEN);
        ssoOffInboundReady.authorizeService(SCS_INBOUND_TOKEN);
        assertThatThrownBy(() -> ssoOffInboundReady.authorizeService("wrong-inbound"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode().value())
                .isEqualTo(403);

        // 未配置任何合法入站令牌时仍 Fail-Closed 503
        SysSsoSessions disabled = new SysSsoSessions(
                loader, "http://iam.local/api/v1/iam", null, false, "", "");
        assertThatThrownBy(() -> disabled.authorizeService(SCS_INBOUND_TOKEN))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode().value())
                .isEqualTo(503);

        // 长度不足 32 的入站令牌不纳入白名单
        SysSsoSessions shortOnly = new SysSsoSessions(
                loader, "http://iam.local/api/v1/iam", SYS_OUTBOUND_TOKEN, true, "", "too-short");
        shortOnly.authorizeService(SYS_OUTBOUND_TOKEN);
    }

    @Test
    void controllerEndpointsAcceptExternalCallerTokensSeparatelyFromIamOutboundIdentity() throws Exception {
        AtomicReference<String> seenAudience = new AtomicReference<>();
        AtomicReference<String> seenToken = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var filters = com.bproject.iam.context.ScopeSql.build(
                com.bproject.iam.context.ScopeSql.Mode.GLOBAL, List.of());
        var ctxMap = new java.util.LinkedHashMap<String, Object>();
        ctxMap.put("contextVersion", 2);
        ctxMap.put("userId", "u-sys-1");
        ctxMap.put("username", "l1-admin");
        ctxMap.put("userCode", "U001");
        ctxMap.put("displayName", "L1 Admin");
        ctxMap.put("adminLevel", "L1_SUPER");
        ctxMap.put("readOnly", false);
        ctxMap.put("serviceAudience", "SYS");
        ctxMap.put("projectId", null);
        ctxMap.put("regionId", null);
        ctxMap.put("subsystemCode", null);
        ctxMap.put("scopeMode", "GLOBAL");
        ctxMap.put("allowedScopes", List.of());
        ctxMap.put("activeScope", List.of());
        ctxMap.put("roles", List.of());
        ctxMap.put("visibleMenuKeys", List.of());
        ctxMap.put("menuOperations", Map.of());
        ctxMap.put("managementCapabilities", List.of());
        ctxMap.put("authorizationVersion", "v");
        ctxMap.put("my_info", filters.my_info());
        ctxMap.put("my_project_zone_info", filters.my_project_zone_info());
        ctxMap.put("my_info_template", filters.my_info_template());
        ctxMap.put("my_project_zone_info_template", filters.my_project_zone_info_template());
        ctxMap.put("scope_params", filters.scope_params());
        var rootMap = new java.util.LinkedHashMap<String, Object>();
        rootMap.put("code", 0);
        rootMap.put("data", Map.of(
                "active", true, "subject", "u-sys-1", "sessionId", "sid-1",
                "localSubject", "l1-admin", "audience", "sys", "username", "l1-admin",
                "readOnly", false, "permissions", List.of("sys:config:list:view"),
                "userContext", ctxMap));
        byte[] resp = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(rootMap);

        server.createContext("/api/v1/iam/auth/sso/verify-and-consume", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seenToken.set(exchange.getRequestHeaders().getFirst("X-SSO-Service-Token"));
            seenAudience.set(body.contains("\"audience\":\"sys\"") ? "sys" : "other");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            LoginUserLoader loader = mock(LoginUserLoader.class);
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/iam";
            SysSsoSessions sessions = new SysSsoSessions(
                    loader, baseUrl, SYS_OUTBOUND_TOKEN, true, "", SCS_INBOUND_TOKEN);
            ReflectionTestUtils.setField(sessions, "scopeV2", true);

            // SYS 自身 SSO 回 IAM 验票仍走自己的 outbound token + audience=sys
            sessions.exchange("ticket-abc-1234567890", new MockHttpServletRequest());
            assertThat(seenToken.get()).isEqualTo(SYS_OUTBOUND_TOKEN);
            assertThat(seenAudience.get()).isEqualTo("sys");

            // 同时 SCS 用 SCS 入站令牌访问两个只读配置端点均成功，无需用户登录态
            ConfigService configService = mock(ConfigService.class);
            LogService logService = mock(LogService.class);
            when(configService.effectiveBundle("PROJECT_C", null, "SCS"))
                    .thenReturn(Map.of("count", 1, "values", Map.of("scs.warn", "18")));
            when(configService.securityPolicy())
                    .thenReturn(Map.of("security.pwdMinLen", "8"));
            ConfigController controller = new ConfigController(configService, logService);
            ReflectionTestUtils.setField(controller, "ssoSessions", sessions);

            assertThat(controller.effective("PROJECT_C", null, "SCS", SCS_INBOUND_TOKEN).getCode()).isEqualTo(0);
            assertThat(controller.securityPolicy(SCS_INBOUND_TOKEN).getCode()).isEqualTo(0);
            assertThatThrownBy(() -> controller.effective("PROJECT_C", null, "SCS", SYS_OUTBOUND_TOKEN + "-invalid"))
                    .isInstanceOf(ResponseStatusException.class);
        } finally {
            server.stop(0);
        }
    }
}
