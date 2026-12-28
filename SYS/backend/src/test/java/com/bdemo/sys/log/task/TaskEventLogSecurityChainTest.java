package com.bdemo.sys.log.task;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.bdemo.sys.common.GlobalExceptionHandler;
import com.bdemo.sys.config.AppProperties;
import com.bdemo.sys.config.SecurityConfig;
import com.bdemo.sys.log.LogService;
import com.bdemo.sys.log.task.dto.TaskEventBatchRequest;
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
 * 真实 Spring Security 过滤器链测试：TaskID 日志写入与查询的鉴权边界。
 */
@SpringBootTest(
        classes = TaskEventLogSecurityChainTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "server.address=127.0.0.1",
                "sys.sso.enabled=false",
                "sys.sso.inbound-service-tokens=task-log-test-token-0123456789abcdef0123456789",
        })
class TaskEventLogSecurityChainTest {

    private static final String TOKEN = "task-log-test-token-0123456789abcdef0123456789";

    @LocalServerPort int port;
    private final HttpClient http = HttpClient.newHttpClient();

    @Configuration
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class})
    @Import({SecurityConfig.class, TaskEventLogController.class, GlobalExceptionHandler.class})
    static class TestApplication {
        @Bean
        TaskEventLogService taskEventLogService() {
            TaskEventLogService mock = mock(TaskEventLogService.class);
            when(mock.ingestBatch(any(), any())).thenReturn(Map.of("inserted", 1, "duplicated", 0));
            when(mock.ingestBatch(any(), any(), any())).thenReturn(Map.of("inserted", 1, "duplicated", 0));
            when(mock.queryTimeline(eq("TL-GY000001"), any(), any(), any())).thenReturn(List.of(Map.of("taskId", "TL-GY000001", "stepSeq", 1)));
            when(mock.queryTasks(any(), any(), any(), any(), anyInt())).thenReturn(List.of(Map.of("taskId", "TL-GY000001", "stepCount", 1)));
            when(mock.queryEvents(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyInt()))
                    .thenReturn(List.of(Map.of("clientEventId", "ehms-wo-1", "objectId", "WO-001", "actionCode", "MAINTENANCE_ORDER_CREATED")));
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
    void machineIngestAndQueryRequireValidTokenAndRejectAnonymous() throws Exception {
        String base = "http://127.0.0.1:" + port + "/api/v1/sys";
        String payload = "{\"events\":[{\"clientEventId\":\"c-0001\",\"taskId\":\"TL-GY000001\",\"subsystemCode\":\"WMS\",\"actionType\":\"BIZ_STEP\",\"actionCode\":\"STEP1\",\"eventTime\":\"2026-12-25T10:00:00+08:00\"}]}";

        // 1. 匿名写入 -> 401
        var rAnonPost = http.send(HttpRequest.newBuilder(URI.create(base + "/logs/task-events"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, rAnonPost.statusCode(), rAnonPost.body());

        // 2. 错误令牌写入 -> 403
        var rBadPost = http.send(HttpRequest.newBuilder(URI.create(base + "/logs/task-events"))
                .header("Content-Type", "application/json")
                .header("X-SSO-Service-Token", "wrong-token-value")
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, rBadPost.statusCode(), rBadPost.body());

        // 3. 合法服务令牌写入 -> 200
        var rOkPost = http.send(HttpRequest.newBuilder(URI.create(base + "/logs/task-events"))
                .header("Content-Type", "application/json")
                .header("X-SSO-Service-Token", TOKEN)
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rOkPost.statusCode(), rOkPost.body());
        assertTrue(rOkPost.body().contains("inserted"), rOkPost.body());

        // 4. 匿名查询 timeline -> 401
        var rAnonGet = http.send(HttpRequest.newBuilder(URI.create(base + "/logs/task-events/tasks/TL-GY000001/timeline")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, rAnonGet.statusCode(), rAnonGet.body());

        // 5. 合法服务令牌查询 timeline（供 DTS 网关代拉回放） -> 200
        var rOkGet = http.send(HttpRequest.newBuilder(URI.create(base + "/logs/task-events/tasks/TL-GY000001/timeline"))
                .header("X-SSO-Service-Token", TOKEN).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rOkGet.statusCode(), rOkGet.body());
        assertTrue(rOkGet.body().contains("TL-GY000001"), rOkGet.body());

        // 6. 无作业审计明细查询口 /logs/task-events/events：匿名 401、错令牌 403、合法服务令牌 200
        var rEvAnon = http.send(HttpRequest.newBuilder(URI.create(base + "/logs/task-events/events?tasklessOnly=true")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, rEvAnon.statusCode(), rEvAnon.body());

        var rEvBad = http.send(HttpRequest.newBuilder(URI.create(base + "/logs/task-events/events?tasklessOnly=true"))
                .header("X-SSO-Service-Token", "wrong-token").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, rEvBad.statusCode(), rEvBad.body());

        var rEvOk = http.send(HttpRequest.newBuilder(URI.create(base + "/logs/task-events/events?tasklessOnly=true&objectId=WO-001"))
                .header("X-SSO-Service-Token", TOKEN).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rEvOk.statusCode(), rEvOk.body());
        assertTrue(rEvOk.body().contains("MAINTENANCE_ORDER_CREATED"), rEvOk.body());
    }
}
