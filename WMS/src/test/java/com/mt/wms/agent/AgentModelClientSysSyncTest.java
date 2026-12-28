package com.mt.wms.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mt.wms.sys.SysClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class AgentModelClientSysSyncTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer sysServer;
    private HttpServer modelServer;
    private SysClient sysClient;

    private volatile int sysStatus = 503;
    private volatile long sysVersion = 4L;
    private volatile boolean sysEnabled = true;
    private volatile String sysApiKey = "";
    private volatile int modelStatus = 200;
    private final AtomicReference<String> lastModelAuth = new AtomicReference<>("");

    @BeforeEach
    void setUp() throws Exception {
        modelServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        modelServer.createContext("/v1/chat/completions", ex -> {
            lastModelAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OK\"}}]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(modelStatus, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        modelServer.start();

        String modelBase = "http://127.0.0.1:" + modelServer.getAddress().getPort() + "/v1";
        sysServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sysServer.createContext("/api/v1/sys/internal/ai-runtime", ex -> {
            if (!"svc-tok".equals(ex.getRequestHeaders().getFirst("X-SSO-Service-Token"))
                    || ex.getRequestHeaders().containsKey("Authorization")
                    || ex.getRequestHeaders().containsKey("Cookie")) {
                ex.sendResponseHeaders(403, -1);
                ex.close();
                return;
            }
            if (sysStatus != 200) {
                ex.sendResponseHeaders(sysStatus, -1);
                ex.close();
                return;
            }
            boolean hasKey = sysApiKey != null && !sysApiKey.isBlank();
            String last4 = hasKey && sysApiKey.length() >= 4 ? sysApiKey.substring(sysApiKey.length() - 4) : "";
            String json = """
                {"code":0,"data":{"changed":true,"enabled":%s,"provider":"openai-compatible","baseUrl":"%s","model":"Qwen3.8-27B","apiKey":"%s","apiKeyConfigured":%s,"apiKeyMasked":"%s","apiKeyLast4":"%s","temperature":0.2,"maxTokens":1000,"timeoutSeconds":55,"version":%d,"updatedAt":"2026-12-28T12:00:00","effectiveScope":"GLOBAL"}}
                """.formatted(sysEnabled, modelBase, hasKey ? sysApiKey : "", hasKey, hasKey ? "sk-****" + last4 : "", last4, sysVersion);
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        sysServer.start();
        sysClient = new SysClient(mapper, "http://127.0.0.1:" + sysServer.getAddress().getPort(), "svc-tok");
    }

    @AfterEach
    void tearDown() {
        if (sysClient != null) sysClient.stop();
        if (sysServer != null) sysServer.stop(0);
        if (modelServer != null) modelServer.stop(0);
    }

    @Test
    void fallsBackToEnvBeforeSysThenHotReloadsAndResetsBreakerOnVersionChange() {
        String modelBase = "http://127.0.0.1:" + modelServer.getAddress().getPort() + "/v1";
        AgentModelClient client = new AgentModelClient(mapper, modelBase, "sk-env-fallback-9999", "fallback-m", true, 30, sysClient);

        // 1. Before SYS succeeds, falls back cleanly to ENV
        assertEquals("ENV", client.snapshot().source());
        assertEquals("9999", client.apiKeyLast4());
        assertTrue(client.configured());

        // 2. SYS comes online with v5 real key -> switches dynamically without restart
        sysStatus = 200;
        sysVersion = 5L;
        sysApiKey = "sk-sys-hot-5555";
        sysClient.refreshAiRuntime();
        assertEquals("LOCAL", client.snapshot().source());
        assertEquals(5L, client.snapshot().version());
        assertEquals("5555", client.apiKeyLast4());
        assertEquals("Qwen3.8-27B", client.model());
        assertEquals(55, client.timeoutSeconds());

        var msg = client.completion(List.of(Map.of("role", "user", "content", "hi")), List.of());
        assertEquals("OK", msg.path("content").asText());
        assertEquals("Bearer sk-sys-hot-5555", lastModelAuth.get());

        // 3. Trip circuit breaker with 3 upstream failures on v5
        modelStatus = 500;
        for (int i = 0; i < 3; i++) {
            assertThrows(IllegalStateException.class, () -> client.completion(List.of(Map.of("role", "user", "content", "hi")), List.of()));
        }
        var openErr = assertThrows(IllegalStateException.class, () -> client.completion(List.of(Map.of("role", "user", "content", "hi")), List.of()));
        assertTrue(openErr.getMessage().contains("模型暂时不可用"));

        // 4. Key rotation to v6 in SYS resets circuit breaker immediately
        modelStatus = 200;
        sysVersion = 6L;
        sysApiKey = "sk-sys-hot-6666";
        sysClient.refreshAiRuntime();
        var recovered = client.completion(List.of(Map.of("role", "user", "content", "hi")), List.of());
        assertEquals("OK", recovered.path("content").asText());
        assertEquals("Bearer sk-sys-hot-6666", lastModelAuth.get());

        // 5. Explicit disable in SYS disables AI immediately
        sysVersion = 7L;
        sysEnabled = false;
        sysClient.refreshAiRuntime();
        assertFalse(client.configured());
        assertEquals(7L, client.snapshot().version());
    }
}
