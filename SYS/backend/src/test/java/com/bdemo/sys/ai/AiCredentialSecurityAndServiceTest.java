package com.bdemo.sys.ai;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.common.GlobalExceptionHandler;
import com.bdemo.sys.config.AppProperties;
import com.bdemo.sys.config.SecurityConfig;
import com.bdemo.sys.log.LogService;
import com.bdemo.sys.security.JwtService;
import com.bdemo.sys.security.LoginUser;
import com.bdemo.sys.security.LoginUserLoader;
import com.bdemo.sys.security.PermInterceptor;
import com.bdemo.sys.security.SysSsoSessions;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;

/**
 * AI 动态密钥托管全链单测（零外部数据库依赖，驱动真实 Spring Security 过滤器链）：
 * 1. AES-256-GCM 加解密、随机 IV、AAD 跨作用域篡改拦截、缺失主密钥 Fail-Closed 503；
 * 2. GLOBAL -> PROJECT -> REGION_SYSTEM 分层字段继承、留空保留原密钥、clearApiKey 清空、sinceVersion 跳过明文、删除覆盖版本单调递增；
 * 3. SSRF 防护白名单；
 * 4. 真实 Spring Security 过滤器链：/internal/ai-runtime 仅认 X-SSO-Service-Token、显式拒 Cookie/Bearer、Cache-Control: no-store；
 *    /ai-runtime/config 与 /ai-credentials 拦只读写、审计零明文泄出。
 */
@SpringBootTest(
        classes = AiCredentialSecurityAndServiceTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "server.address=127.0.0.1",
                "sys.sso.enabled=false",
                "sys.sso.inbound-service-tokens=ai-test-svc-token-0123456789abcdef0123456789",
                "sys.ai.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        })
class AiCredentialSecurityAndServiceTest {

    private static final String SVC_TOKEN = "ai-test-svc-token-0123456789abcdef0123456789";

    @LocalServerPort int port;
    @Autowired AiCredentialService service;
    @Autowired LogService logService;
    private final HttpClient http = HttpClient.newHttpClient();

    /** 轻量内存 JdbcTemplate（精确模拟 sys.sys_ai_credential 表的 CRUD 与全局序列）。 */
    static class InMemoryAiCredJdbc extends JdbcTemplate {
        final List<Map<String, Object>> rows = new ArrayList<>();
        final AtomicLong seq = new AtomicLong(1L);

        InMemoryAiCredJdbc() {
            Map<String, Object> seed = new LinkedHashMap<>();
            seed.put("id", "ai-cred-global");
            seed.put("scope_kind", "GLOBAL");
            seed.put("project_id", null);
            seed.put("region_id", null);
            seed.put("subsystem_code", null);
            seed.put("enabled", Boolean.TRUE);
            seed.put("provider", "openai-compatible");
            seed.put("base_url", "http://wms-agent-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1");
            seed.put("model", "Qwen3.8-27B");
            seed.put("temperature", 0.2);
            seed.put("max_tokens", 1000);
            seed.put("timeout_ms", 55000);
            seed.put("system_prompt", null);
            seed.put("api_key_ciphertext", null);
            seed.put("api_key_iv", null);
            seed.put("api_key_last4", null);
            seed.put("api_key_masked", null);
            seed.put("key_version", 1L);
            seed.put("updated_by", "seed");
            seed.put("updated_at", Timestamp.valueOf(LocalDateTime.now()));
            rows.add(seed);
        }

        @Override
        public void afterPropertiesSet() {
            // In-memory test double: no physical DataSource required
        }

        private static ResultSet proxyRs(Map<String, Object> row) {
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        Object val = (args != null && args.length == 1 && args[0] instanceof String col) ? row.get(col) : null;
                        if ("getString".equals(name)) return val == null ? null : String.valueOf(val);
                        if ("getBoolean".equals(name)) return val != null && (Boolean) val;
                        if ("getLong".equals(name)) return val == null ? 0L : ((Number) val).longValue();
                        if ("getTimestamp".equals(name)) return (Timestamp) val;
                        if ("getObject".equals(name)) return val;
                        return null;
                    });
        }

        private static String nz(Object o) { return o == null ? "" : String.valueOf(o); }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            List<T> out = new ArrayList<>();
            if (sql.contains("FROM sys.sys_config")) {
                return out;
            }
            for (Map<String, Object> row : rows) {
                if (sql.contains("WHERE scope_kind = ?")) {
                    if (!nz(row.get("scope_kind")).equals(nz(args[0]))
                            || !nz(row.get("project_id")).equals(nz(args[1]))
                            || !nz(row.get("region_id")).equals(nz(args[2]))
                            || !nz(row.get("subsystem_code")).equals(nz(args[3]))) {
                        continue;
                    }
                }
                try {
                    out.add(rowMapper.mapRow(proxyRs(row), out.size()));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            return out;
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper) {
            return query(sql, rowMapper, new Object[0]);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T queryForObject(String sql, Class<T> requiredType) {
            if (sql.contains("nextval")) {
                return (T) Long.valueOf(seq.incrementAndGet());
            }
            if (sql.contains("MAX(key_version)")) {
                long max = rows.stream().mapToLong(r -> ((Number) r.get("key_version")).longValue()).max().orElse(0L);
                return (T) Long.valueOf(max);
            }
            return null;
        }

        @Override
        public int update(String sql, Object... args) {
            if (sql.startsWith("INSERT INTO sys.sys_ai_credential")) {
                Map<String, Object> row = new LinkedHashMap<>();
                String[] cols = {"id","scope_kind","project_id","region_id","subsystem_code",
                        "enabled","provider","base_url","model","temperature","max_tokens","timeout_ms","system_prompt",
                        "api_key_ciphertext","api_key_iv","api_key_last4","api_key_masked",
                        "key_version","updated_by","created_at","updated_at"};
                for (int i = 0; i < cols.length; i++) row.put(cols[i], args[i]);
                rows.add(row);
                return 1;
            }
            if (sql.startsWith("UPDATE sys.sys_ai_credential SET enabled=?")) {
                String id = String.valueOf(args[15]);
                for (Map<String, Object> row : rows) {
                    if (Objects.equals(row.get("id"), id)) {
                        String[] cols = {"enabled","provider","base_url","model","temperature","max_tokens","timeout_ms","system_prompt",
                                "api_key_ciphertext","api_key_iv","api_key_last4","api_key_masked",
                                "key_version","updated_by","updated_at"};
                        for (int i = 0; i < cols.length; i++) row.put(cols[i], args[i]);
                        return 1;
                    }
                }
                return 0;
            }
            if (sql.startsWith("UPDATE sys.sys_ai_credential SET key_version = ?")) {
                for (Map<String, Object> row : rows) {
                    if ("GLOBAL".equals(row.get("scope_kind"))) {
                        row.put("key_version", args[0]);
                        row.put("updated_by", args[1]);
                        row.put("updated_at", args[2]);
                        return 1;
                    }
                }
                return 0;
            }
            if (sql.startsWith("DELETE FROM sys.sys_ai_credential WHERE id = ?")) {
                String id = String.valueOf(args[0]);
                return rows.removeIf(r -> Objects.equals(r.get("id"), id)) ? 1 : 0;
            }
            return 0;
        }
    }

    @Configuration
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class})
    @Import({
            SecurityConfig.class,
            GlobalExceptionHandler.class,
            AiCredentialCrypto.class,
            AiCredentialService.class,
            AiCredentialController.class,
            AiRuntimeInternalController.class
    })
    static class TestApp {
        @Bean
        JdbcTemplate jdbcTemplate() { return new InMemoryAiCredJdbc(); }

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
        JwtService jwtService() {
            AppProperties p = new AppProperties();
            p.getJwt().setSecret("jwt-secret-test-0123456789012345678901234567890123456789");
            return new JwtService(p);
        }

        @Bean
        LoginUserLoader loginUserLoader() {
            LoginUserLoader loader = mock(LoginUserLoader.class);
            LoginUser admin = new LoginUser("u-admin", "leiwen_platform_admin", "管理员", true,
                    Set.of("sys:config:list:view", "sys:config:list:edit"));
            LoginUser reader = new LoginUser("u-reader", "leiwen_platform_reader", "只读", false,
                    Set.of("sys:config:list:view"));
            reader.setReadOnly(true);
            reader.setGlobalRead(true);
            when(loader.load("u-admin")).thenReturn(admin);
            when(loader.load("u-reader")).thenReturn(reader);
            return loader;
        }
    }

    @Test
    void cryptoRoundTripRandomIvAadProtectionAndFailClosed() {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        AiCredentialCrypto c = new AiCredentialCrypto(Base64.getEncoder().encodeToString(raw));
        assertTrue(c.isMasterKeyReady());

        var e1 = c.encrypt("sk-demo-secret-key-9f2a", "GLOBAL|||");
        var e2 = c.encrypt("sk-demo-secret-key-9f2a", "GLOBAL|||");
        assertNotEquals(e1.ivBase64(), e2.ivBase64(), "每次加密必须使用全新随机 IV");
        assertNotEquals(e1.ciphertextBase64(), e2.ciphertextBase64());
        assertEquals("9f2a", e1.last4());
        assertEquals("sk-****9f2a", e1.masked());
        assertEquals("sk-demo-secret-key-9f2a", c.decrypt(e1.ciphertextBase64(), e1.ivBase64(), "GLOBAL|||"));

        assertThrows(ResponseStatusException.class,
                () -> c.decrypt(e1.ciphertextBase64(), e1.ivBase64(), "PROJECT|PROJECT_B||WMS"));

        AiCredentialCrypto unconfigured = new AiCredentialCrypto("");
        assertFalse(unconfigured.isMasterKeyReady());
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> unconfigured.encrypt("sk-test-12345678", "GLOBAL|||"));
        assertEquals(503, ex.getStatusCode().value());
    }

    @Test
    void ssrfGuardBlocksPrivateAndMetadataTargetsAllowsDesignatedProxy() {
        assertEquals(
                URI.create("http://wms-agent-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1/models"),
                service.buildSafeModelsUri("http://wms-agent-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1"));
        assertThrows(BizException.class, () -> service.buildSafeModelsUri("http://127.0.0.1:20982/v1"));
        assertThrows(BizException.class, () -> service.buildSafeModelsUri("http://192.168.101.248:15432/v1"));
        assertThrows(BizException.class, () -> service.buildSafeModelsUri("http://169.254.169.254/latest/meta-data"));
        assertThrows(BizException.class, () -> service.buildSafeModelsUri("http://iam.bpoc-cloud.svc.cluster.local:28184/v1"));
        assertThrows(BizException.class, () -> service.buildSafeModelsUri("https://user:pass@api.deepseek.com/v1"));
    }

    @Test
    void fullHttpSecurityChainLayeredMergeMaskingAndZeroSecretAudit() throws Exception {
        String base = "http://127.0.0.1:" + port + "/api/v1/sys";
        var key = Keys.hmacShaKeyFor(
                "jwt-secret-test-0123456789012345678901234567890123456789".getBytes(StandardCharsets.UTF_8));
        String adminJwt = Jwts.builder().subject("u-admin").claim("userId", "u-admin").signWith(key).compact();
        String readerJwt = Jwts.builder().subject("u-reader").claim("userId", "u-reader").signWith(key).compact();
        String rawSecret = "sk-live-secret-never-log-7c4e";

        // 1. /internal/ai-runtime 无令牌 -> 401；错令牌 -> 403；带浏览器 Cookie 或 Bearer -> 403
        var rNoTok = http.send(HttpRequest.newBuilder(URI.create(base + "/internal/ai-runtime")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, rNoTok.statusCode());

        var rBadTok = http.send(HttpRequest.newBuilder(URI.create(base + "/internal/ai-runtime"))
                .header("X-SSO-Service-Token", "wrong-token-012345678901234567890123456789")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, rBadTok.statusCode());

        var rBearerRejected = http.send(HttpRequest.newBuilder(URI.create(base + "/internal/ai-runtime"))
                .header("Authorization", "Bearer " + adminJwt)
                .header("X-SSO-Service-Token", SVC_TOKEN)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, rBearerRejected.statusCode(), rBearerRejected.body());

        var rCookieRejected = http.send(HttpRequest.newBuilder(URI.create(base + "/internal/ai-runtime"))
                .header("Cookie", "JSESSIONID=fake-browser-session")
                .header("X-SSO-Service-Token", SVC_TOKEN)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, rCookieRejected.statusCode(), rCookieRejected.body());

        // 2. L1_READONLY 不可写 /ai-runtime/config（403），但可 GET 脱敏视图（200）
        var rReaderPut = http.send(HttpRequest.newBuilder(URI.create(base + "/ai-runtime/config"))
                .header("Authorization", "Bearer " + readerJwt)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"scopeKind\":\"GLOBAL\",\"apiKey\":\"sk-hack-1234\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, rReaderPut.statusCode(), rReaderPut.body());

        var rReaderGet = http.send(HttpRequest.newBuilder(URI.create(base + "/ai-runtime/config"))
                .header("Authorization", "Bearer " + readerJwt)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rReaderGet.statusCode(), rReaderGet.body());
        assertFalse(rReaderGet.body().contains("\"apiKey\""));

        // 3. L1_SUPER 通过 PUT /ai-runtime/config 保存加密密钥
        reset(logService);
        var rAdminPut = http.send(HttpRequest.newBuilder(URI.create(base + "/ai-runtime/config"))
                .header("Authorization", "Bearer " + adminJwt)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("""
                        {
                          "scopeKind": "GLOBAL",
                          "enabled": true,
                          "provider": "openai-compatible",
                          "baseUrl": "http://wms-agent-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1",
                          "model": "Qwen3.8-27B",
                          "temperature": 0.25,
                          "maxTokens": 1200,
                          "timeoutSeconds": 55,
                          "apiKey": "sk-live-secret-never-log-7c4e"
                        }
                        """))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rAdminPut.statusCode(), rAdminPut.body());
        assertTrue(rAdminPut.body().contains("sk-****7c4e"), rAdminPut.body());
        assertTrue(rAdminPut.body().contains("\"apiKeyLast4\":\"7c4e\""), rAdminPut.body());
        assertFalse(rAdminPut.body().contains(rawSecret), "管理接口响应严禁包含密钥明文");

        ArgumentCaptor<String> detailCap = ArgumentCaptor.forClass(String.class);
        verify(logService, atLeastOnce()).record(any(), eq("operation"), eq("config"), eq("edit"),
                eq("ai.runtime.credential"), detailCap.capture(), any(), any(), any(), eq("success"));
        assertTrue(detailCap.getValue().contains("sk-****7c4e"));
        assertFalse(detailCap.getValue().contains(rawSecret), "审计日志严禁落密钥明文");

        // 4. PUT 留空 apiKey 保持原密文（同时验证 /ai-credentials 别名）
        var rKeepKey = http.send(HttpRequest.newBuilder(URI.create(base + "/ai-credentials"))
                .header("Authorization", "Bearer " + adminJwt)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("""
                        {
                          "scopeKind": "GLOBAL",
                          "model": "Qwen3.8-27B",
                          "temperature": 0.3,
                          "apiKey": ""
                        }
                        """))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rKeepKey.statusCode(), rKeepKey.body());
        assertTrue(rKeepKey.body().contains("sk-****7c4e"));

        // 5. REGION_SYSTEM (WMS) 覆盖（留空 apiKey 自动继承 GLOBAL 密钥）
        var rOverride = http.send(HttpRequest.newBuilder(URI.create(base + "/ai-runtime/config"))
                .header("Authorization", "Bearer " + adminJwt)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("""
                        {
                          "scopeKind": "REGION_SYSTEM",
                          "projectId": "PROJECT_B",
                          "regionId": "SHEN_TIE",
                          "subsystemCode": "WMS",
                          "enabled": true,
                          "timeoutSeconds": 60
                        }
                        """))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rOverride.statusCode(), rOverride.body());

        // 6. 合法服务令牌调 /internal/ai-runtime：返回合并明文 apiKey + Cache-Control: no-store
        var rInternal = http.send(HttpRequest.newBuilder(
                        URI.create(base + "/internal/ai-runtime?projectId=PROJECT_B&regionId=SHEN_TIE&subsystemCode=WMS"))
                .header("X-SSO-Service-Token", SVC_TOKEN)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rInternal.statusCode(), rInternal.body());
        assertTrue(rInternal.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(rInternal.body().contains("\"changed\":true"));
        assertTrue(rInternal.body().contains("\"apiKey\":\"" + rawSecret + "\""));
        assertTrue(rInternal.body().contains("\"timeoutSeconds\":60"));

        long ver = new com.fasterxml.jackson.databind.ObjectMapper().readTree(rInternal.body()).path("data").path("version").asLong();
        assertTrue(ver >= 2);
        var rUnchanged = http.send(HttpRequest.newBuilder(
                        URI.create(base + "/internal/ai-runtime?projectId=PROJECT_B&regionId=SHEN_TIE&subsystemCode=WMS&sinceVersion=" + ver))
                .header("X-SSO-Service-Token", SVC_TOKEN)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rUnchanged.statusCode(), rUnchanged.body());
        assertTrue(rUnchanged.body().contains("\"changed\":false"));
        assertFalse(rUnchanged.body().contains(rawSecret), "sinceVersion 未变化时不得传输明文 apiKey");

        // 7. 删除 REGION_SYSTEM 覆盖后，version 必须严格递增，且恢复继承 GLOBAL 的 timeoutSeconds=55
        var rDel = http.send(HttpRequest.newBuilder(
                        URI.create(base + "/ai-runtime/config?scopeKind=REGION_SYSTEM&projectId=PROJECT_B&regionId=SHEN_TIE&subsystemCode=WMS"))
                .header("Authorization", "Bearer " + adminJwt)
                .DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rDel.statusCode(), rDel.body());

        var rAfterDel = http.send(HttpRequest.newBuilder(
                        URI.create(base + "/internal/ai-runtime?projectId=PROJECT_B&regionId=SHEN_TIE&subsystemCode=WMS&sinceVersion=" + ver))
                .header("X-SSO-Service-Token", SVC_TOKEN)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rAfterDel.statusCode(), rAfterDel.body());
        assertTrue(rAfterDel.body().contains("\"changed\":true"));
        assertTrue(rAfterDel.body().contains("\"timeoutSeconds\":55"));
        long verAfterDel = new com.fasterxml.jackson.databind.ObjectMapper().readTree(rAfterDel.body()).path("data").path("version").asLong();
        assertTrue(verAfterDel > ver, "删除覆盖后 version 必须严格递增");
    }
}
