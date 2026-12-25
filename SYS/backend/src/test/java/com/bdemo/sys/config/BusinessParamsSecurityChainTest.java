package com.bdemo.sys.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.bdemo.sys.auth.AuthController;
import com.bdemo.sys.config.ConfigController;
import com.bdemo.sys.config.ConfigService;
import com.bdemo.sys.log.LogService;
import com.bdemo.sys.log.LogController;
import com.bdemo.sys.dict.DictController;
import com.bdemo.sys.diagnosis.LogDiagnosisController;
import com.bdemo.sys.auth.SysSsoController;
import com.bdemo.sys.security.*;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * 真实 Spring Security 过滤器链测试：
 * 确保 /configs/business-params 已加入 URL 安全白名单（否则服务令牌请求会在进 Controller 前被拦截返回 401）。
 */
@SpringBootTest(
        classes = BusinessParamsSecurityChainTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "server.address=127.0.0.1",
                "sys.sso.enabled=false",
                "sys.sso.inbound-service-tokens=biz-test-inbound-token-0123456789abcdef012345",
        })
class BusinessParamsSecurityChainTest {

    @LocalServerPort int port;
    private final HttpClient http = HttpClient.newHttpClient();

    @Configuration
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class})
    @Import({SecurityConfig.class, ConfigController.class, com.bdemo.sys.common.GlobalExceptionHandler.class})
    static class TestApplication {
        @Bean
        ConfigService configService() {
            ConfigService mock = mock(ConfigService.class);
            when(mock.effectiveBundle(any(), any(), any())).thenReturn(Map.of("count", 1, "values", Map.of("monitor.heartbeat.intervalMs", "5000")));
            when(mock.subsystemEffectiveBundle(any(), any(), eq("WMS"))).thenReturn(Map.of("count", 1, "values", Map.of("wms.steel.spanCount", "13")));
            return mock;
        }

        @Bean
        LogService logService() { return mock(LogService.class); }

        @Bean
        SysSsoSessions sysSsoSessions(LoginUserLoader loader,
                                      @org.springframework.beans.factory.annotation.Value("${sys.sso.inbound-service-tokens:}") String inbound) {
            return new SysSsoSessions(loader, "http://127.0.0.1:1", "outbound-test-token-0123456789abcdef012345", true, "", inbound);
        }

        @Bean
        PermInterceptor permInterceptor() { return new PermInterceptor(); }

        @Bean
        JwtService jwtService(@org.springframework.beans.factory.annotation.Value("${app.jwt.secret:jwt-secret-test-0123456789012345678901234567890123456789}") String secret) {
            AppProperties p = new AppProperties();
            p.getJwt().setSecret(secret);
            return new JwtService(p);
        }

        @Bean
        LoginUserLoader loginUserLoader() { return mock(LoginUserLoader.class); }
    }

    @Test
    void serviceTokenCanCallBusinessParamsThroughRealSpringSecurityChain() throws Exception {
        String base = "http://127.0.0.1:" + port + "/api/v1/sys";

        // 1. 无令牌 -> 401
        var r1 = http.send(HttpRequest.newBuilder(URI.create(base + "/configs/business-params?subsystemCode=WMS")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, r1.statusCode(), r1.body());

        // 2. 带合法服务令牌 -> 200 且返回 WMS 参数（证明未被 SecurityConfig URL 白名单拦截）
        var r2 = http.send(HttpRequest.newBuilder(URI.create(base + "/configs/business-params?projectId=PROJECT_B&subsystemCode=WMS"))
                .header("X-SSO-Service-Token", "biz-test-inbound-token-0123456789abcdef012345")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r2.statusCode(), r2.body());
        assertTrue(r2.body().contains("wms.steel.spanCount"), r2.body());

        // 3. 原 /configs/effective 回归不受影响（200）
        var r3 = http.send(HttpRequest.newBuilder(URI.create(base + "/configs/effective?projectId=PROJECT_B&regionId=SHEN_TIE&subsystemCode=SCS"))
                .header("X-SSO-Service-Token", "biz-test-inbound-token-0123456789abcdef012345")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r3.statusCode(), r3.body());
    }
}
