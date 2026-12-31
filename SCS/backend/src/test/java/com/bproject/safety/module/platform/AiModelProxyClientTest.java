package com.bproject.safety.module.platform;

import static org.assertj.core.api.Assertions.assertThat;

import com.bproject.safety.module.platform.AiModelProxyClient.CompletionRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AiModelProxyClient OpenAI 兼容调用、热切换密钥、异常处理与零泄漏测试")
class AiModelProxyClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private HttpServer sysServer;
    private HttpServer proxyServer;
    private SysAiRuntimeClient runtimeClient;

    @AfterEach
    void tearDown() {
        if (runtimeClient != null) {
            runtimeClient.shutdown();
            runtimeClient = null;
        }
        if (sysServer != null) {
            sysServer.stop(0);
            sysServer = null;
        }
        if (proxyServer != null) {
            proxyServer.stop(0);
            proxyServer = null;
        }
    }

    @Test
    @DisplayName("正常调用 /v1/chat/completions 解析正文并剥离 think 标签，密钥随 SYS 热同步切换并自动复位熔断器")
    void normalCompletionKeyRotationAndCircuitReset() throws Exception {
        AtomicInteger proxyStatus = new AtomicInteger(200);
        AtomicReference<String> proxyBody = new AtomicReference<>("""
                {"choices":[{"message":{"role":"assistant","content":"<think>internal</think>1. 请人工核查现场围栏状态\\n2. 请确认作业人员佩戴防护装备"}}],
                 "usage":{"prompt_tokens":120,"completion_tokens":45}}
                """);
        AtomicReference<String> lastAuth = new AtomicReference<>("");
        AtomicReference<String> lastReqBody = new AtomicReference<>("");

        proxyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxyServer.createContext("/v1/chat/completions", ex -> {
            lastAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            lastReqBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = proxyBody.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(proxyStatus.get(), bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        proxyServer.start();

        String proxyBase = "http://127.0.0.1:" + proxyServer.getAddress().getPort() + "/v1";
        AtomicLong sysVersion = new AtomicLong(8L);
        AtomicReference<String> sysKey = new AtomicReference<>("sk-proxy-v8-aaaa");

        sysServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sysServer.createContext("/api/v1/sys/internal/ai-runtime", ex -> {
            String key = sysKey.get();
            String last4 = key.substring(key.length() - 4);
            String json = """
                    {"code":0,"data":{"changed":true,"enabled":true,"provider":"openai-compatible",
                    "baseUrl":"%s","model":"Qwen3.8-27B","apiKey":"%s","apiKeyConfigured":true,
                    "apiKeyMasked":"sk-****%s","apiKeyLast4":"%s","temperature":0.2,"maxTokens":900,
                    "timeoutMs":4000,"version":%d,"effectiveScope":"GLOBAL"}}
                    """.formatted(proxyBase, key, last4, last4, sysVersion.get());
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        sysServer.start();

        runtimeClient = new SysAiRuntimeClient(
                true, "http://127.0.0.1:" + sysServer.getAddress().getPort(), "svc-tok",
                SysAiRuntimeClient.DEFAULT_ENDPOINT, "PROJECT_B", "SHEN_TIE", "SCS",
                15_000L, 2_000L, true, SysAiRuntimeClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, false, MAPPER);
        runtimeClient.refreshNow();

        AiModelProxyClient proxyClient = new AiModelProxyClient(runtimeClient, MAPPER, 4, 2000, 800, 2048, 0.2);

        // 1. v8 正常调用
        var r1 = proxyClient.complete(new CompletionRequest("告警处置场景", "测试告警内容", 600, 0.2));
        assertThat(r1.success()).isTrue();
        assertThat(r1.model()).isEqualTo("Qwen3.8-27B");
        assertThat(r1.configVersion()).isEqualTo(8L);
        assertThat(r1.content()).doesNotContain("<think>").contains("请人工核查现场围栏状态");
        assertThat(r1.promptTokens()).isEqualTo(120);
        assertThat(r1.completionTokens()).isEqualTo(45);
        assertThat(lastAuth.get()).isEqualTo("Bearer sk-proxy-v8-aaaa");
        assertThat(lastReqBody.get()).contains("\"enable_thinking\":false");
        assertThat(lastReqBody.get()).contains("★1.3.1");

        // 2. 连续 3 次 503 触发熔断保护
        proxyStatus.set(503);
        proxyBody.set("upstream unavailable with sk-proxy-v8-aaaa");
        for (int i = 0; i < 3; i++) {
            var fail = proxyClient.complete(new CompletionRequest(null, "hello", null, null));
            assertThat(fail.success()).isFalse();
            assertThat(fail.errorCode()).isEqualTo("PROXY_UPSTREAM_ERROR");
            assertThat(fail.errorMessage()).doesNotContain("sk-proxy-v8-aaaa");
        }
        var circuitOpen = proxyClient.complete(new CompletionRequest(null, "hello", null, null));
        assertThat(circuitOpen.success()).isFalse();
        assertThat(circuitOpen.errorCode()).isEqualTo("PROXY_CIRCUIT_OPEN");
        assertThat(proxyClient.callHealthSnapshot().circuitOpen()).isTrue();
        assertThat(proxyClient.callHealthSnapshot().lastCallError()).doesNotContain("sk-proxy-v8-aaaa");

        // 3. SYS 热同步升版至 v9 并轮换密钥 -> 立即复位熔断并使用新密钥成功调用
        sysVersion.set(9L);
        sysKey.set("sk-proxy-v9-bbbb");
        runtimeClient.refreshNow();
        proxyStatus.set(200);
        proxyBody.set("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"v9 新密钥分析结论\"}}]}");

        var r2 = proxyClient.complete(new CompletionRequest(null, "hello v9", null, null));
        assertThat(r2.success()).isTrue();
        assertThat(r2.configVersion()).isEqualTo(9L);
        assertThat(r2.content()).isEqualTo("v9 新密钥分析结论");
        assertThat(lastAuth.get()).isEqualTo("Bearer sk-proxy-v9-bbbb");
        assertThat(proxyClient.callHealthSnapshot().circuitOpen()).isFalse();
    }

    @Test
    @DisplayName("异常场景完整覆盖：401/429/非 JSON/空正文/超时与未启用态，全程零密钥泄漏")
    void handlesAuthRateLimitInvalidJsonEmptyContentTimeoutAndDisabled() throws Exception {
        AtomicInteger proxyStatus = new AtomicInteger(401);
        AtomicReference<String> proxyBody = new AtomicReference<>("unauthorized sk-edge-leak-7777");
        AtomicLong delayMs = new AtomicLong(0L);

        proxyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxyServer.createContext("/v1/chat/completions", ex -> {
            long d = delayMs.get();
            if (d > 0) {
                try {
                    Thread.sleep(d);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] bytes = proxyBody.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(proxyStatus.get(), bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        proxyServer.start();

        String proxyBase = "http://127.0.0.1:" + proxyServer.getAddress().getPort() + "/v1";
        sysServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sysServer.createContext("/api/v1/sys/internal/ai-runtime", ex -> {
            String json = """
                    {"code":0,"data":{"changed":true,"enabled":true,"provider":"openai-compatible",
                    "baseUrl":"%s","model":"Qwen3.8-27B","apiKey":"sk-edge-leak-7777","apiKeyConfigured":true,
                    "apiKeyMasked":"sk-****7777","apiKeyLast4":"7777","timeoutMs":3000,"version":8}}
                    """.formatted(proxyBase);
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        sysServer.start();

        runtimeClient = new SysAiRuntimeClient(
                true, "http://127.0.0.1:" + sysServer.getAddress().getPort(), "svc-tok",
                SysAiRuntimeClient.DEFAULT_ENDPOINT, "PROJECT_B", "SHEN_TIE", "SCS",
                15_000L, 2_000L, true, SysAiRuntimeClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, false, MAPPER);
        runtimeClient.refreshNow();

        AiModelProxyClient proxyClient = new AiModelProxyClient(runtimeClient, MAPPER, 4, 1500, 800, 2048, 0.2);

        // 401
        var r401 = proxyClient.complete(new CompletionRequest(null, "q", null, null));
        assertThat(r401.success()).isFalse();
        assertThat(r401.errorCode()).isEqualTo("PROXY_AUTH_FAILED");
        assertThat(MAPPER.writeValueAsString(r401)).doesNotContain("sk-edge-leak-7777");

        // 429
        proxyStatus.set(429);
        proxyBody.set("rate limit");
        var r429 = proxyClient.complete(new CompletionRequest(null, "q", null, null));
        assertThat(r429.errorCode()).isEqualTo("PROXY_RATE_LIMITED");

        // 非 JSON
        proxyStatus.set(200);
        proxyBody.set("<html>not json</html>");
        var rBadJson = proxyClient.complete(new CompletionRequest(null, "q", null, null));
        assertThat(rBadJson.errorCode()).isEqualTo("PROXY_INVALID_RESPONSE");

        // 空正文
        proxyBody.set("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"   \"}}]}");
        var rEmpty = proxyClient.complete(new CompletionRequest(null, "q", null, null));
        assertThat(rEmpty.errorCode()).isEqualTo("PROXY_EMPTY_RESPONSE");

        // 超时（timeoutMs 下限为 3000ms，构造 3400ms 延迟触发真实 HttpTimeoutException）
        delayMs.set(3400L);
        proxyBody.set("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"late\"}}]}");
        var rTimeout = proxyClient.complete(new CompletionRequest(null, "q", null, null));
        assertThat(rTimeout.success()).isFalse();
        assertThat(rTimeout.errorCode()).isEqualTo("PROXY_TIMEOUT");
        assertThat(rTimeout.errorMessage()).doesNotContain("sk-edge-leak-7777");

        // 未启用运行时直接返回 AI_RUNTIME_DISABLED 且不污染调用计数
        SysAiRuntimeClient disabledRuntime = new SysAiRuntimeClient(
                false, "", "", SysAiRuntimeClient.DEFAULT_ENDPOINT,
                "PROJECT_B", "SHEN_TIE", "SCS", 15_000L, 2_000L, false,
                SysAiRuntimeClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, false, MAPPER);
        AiModelProxyClient disabledProxy = new AiModelProxyClient(disabledRuntime, MAPPER, 4, 1500, 800, 2048, 0.2);
        var rDisabled = disabledProxy.complete(new CompletionRequest(null, "q", null, null));
        assertThat(rDisabled.success()).isFalse();
        assertThat(rDisabled.errorCode()).isEqualTo("AI_RUNTIME_DISABLED");
        assertThat(disabledProxy.callHealthSnapshot().totalCalls()).isZero();
    }

    @Test
    @DisplayName("P2-1：无 /v1 根地址自动补全 /v1/chat/completions，兼容自定义版本路径，且完整剥离未闭合 think 截断")
    void autoAppendsV1ForRootBaseUrlAndStripsUnclosedThinkTail() throws Exception {
        // 1. 路径拼接兼容性校验
        assertThat(AiModelProxyClient.buildCompletionsUri("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047").toString())
                .isEqualTo("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1/chat/completions");
        assertThat(AiModelProxyClient.buildCompletionsUri("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/").toString())
                .isEqualTo("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1/chat/completions");
        assertThat(AiModelProxyClient.buildCompletionsUri("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1").toString())
                .isEqualTo("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1/chat/completions");
        assertThat(AiModelProxyClient.buildCompletionsUri("https://dashscope.aliyuncs.com/compatible-mode/v1").toString())
                .isEqualTo("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions");
        assertThat(AiModelProxyClient.buildCompletionsUri("https://open.bigmodel.cn/api/paas/v4").toString())
                .isEqualTo("https://open.bigmodel.cn/api/paas/v4/chat/completions");

        // 2. 未闭合 <think> 与孤立 </think> 清洗
        assertThat(AiModelProxyClient.cleanModelContent("1. 核查防撞雷达\n<think>被截断的未闭合内部思考"))
                .isEqualTo("1. 核查防撞雷达");
        assertThat(AiModelProxyClient.cleanModelContent("<THINK>全程未闭合思考没有正文"))
                .isEmpty();
        assertThat(AiModelProxyClient.cleanModelContent("正文</think>补充"))
                .isEqualTo("正文补充");

        // 3. 端到端验证：SYS 下发无 /v1 根地址时自动命中 /v1/chat/completions，纯未闭合思考降级为 PROXY_EMPTY_RESPONSE
        AtomicReference<String> proxyBody = new AtomicReference<>(
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"核查结果如下\\n<think>截断思考\"}}]}");
        proxyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxyServer.createContext("/v1/chat/completions", ex -> {
            byte[] bytes = proxyBody.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        proxyServer.start();

        String rootBaseWithoutV1 = "http://127.0.0.1:" + proxyServer.getAddress().getPort();
        sysServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sysServer.createContext("/api/v1/sys/internal/ai-runtime", ex -> {
            String json = """
                    {"code":0,"data":{"changed":true,"enabled":true,"provider":"openai-compatible",
                    "baseUrl":"%s","model":"Qwen3.8-27B","apiKey":"sk-root-v1-3333","apiKeyConfigured":true,
                    "apiKeyMasked":"sk-****3333","apiKeyLast4":"3333","timeoutMs":4000,"version":8}}
                    """.formatted(rootBaseWithoutV1);
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        sysServer.start();

        runtimeClient = new SysAiRuntimeClient(
                true, "http://127.0.0.1:" + sysServer.getAddress().getPort(), "svc-tok",
                SysAiRuntimeClient.DEFAULT_ENDPOINT, "PROJECT_B", "SHEN_TIE", "SCS",
                15_000L, 2_000L, true, SysAiRuntimeClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, false, MAPPER);
        runtimeClient.refreshNow();

        AiModelProxyClient proxyClient = new AiModelProxyClient(runtimeClient, MAPPER, 4, 2000, 800, 2048, 0.2);
        var okRes = proxyClient.complete(new CompletionRequest(null, "检查根路径", null, null));
        assertThat(okRes.success()).isTrue();
        assertThat(okRes.content()).isEqualTo("核查结果如下");

        proxyBody.set("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"<think>只有未闭合思考\"}}]}");
        var emptyRes = proxyClient.complete(new CompletionRequest(null, "纯未闭合思考", null, null));
        assertThat(emptyRes.success()).isFalse();
        assertThat(emptyRes.errorCode()).isEqualTo("PROXY_EMPTY_RESPONSE");
    }
}
