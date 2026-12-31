package com.bproject.safety.module.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SysAiRuntimeClient 15 秒热同步、版本切换、缓存降级、SSRF 防护与密钥零泄漏测试")
class SysAiRuntimeClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private HttpServer sysServer;
    private SysAiRuntimeClient client;

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.shutdown();
            client = null;
        }
        if (sysServer != null) {
            sysServer.stop(0);
            sysServer = null;
        }
    }

    @Test
    @DisplayName("热同步拉取成功、sinceVersion 增量跳过、版本升版 v8->v9 与密钥轮换、5xx 保留旧快照及密钥零泄漏")
    void hotSyncVersionRotationCacheFallbackAndZeroSecretLeak() throws Exception {
        AtomicInteger httpStatus = new AtomicInteger(200);
        AtomicLong serverVersion = new AtomicLong(8L);
        AtomicReference<String> serverApiKey = new AtomicReference<>("sk-scs-secret-v8-8888");
        AtomicReference<String> serverModel = new AtomicReference<>("Qwen3.8-27B");
        AtomicReference<String> serverBaseUrl = new AtomicReference<>("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1");
        AtomicBoolean serverEnabled = new AtomicBoolean(true);
        AtomicBoolean sawForbiddenHeader = new AtomicBoolean(false);
        AtomicReference<String> lastQuery = new AtomicReference<>("");

        sysServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sysServer.createContext("/api/v1/sys/internal/ai-runtime", ex -> {
            if (!"svc-sys-secret-tok".equals(ex.getRequestHeaders().getFirst("X-SSO-Service-Token"))
                    || ex.getRequestHeaders().containsKey("Authorization")
                    || ex.getRequestHeaders().containsKey("Cookie")) {
                sawForbiddenHeader.set(true);
                ex.sendResponseHeaders(403, -1);
                ex.close();
                return;
            }
            lastQuery.set(ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery());
            int status = httpStatus.get();
            if (status != 200) {
                // 故意在错误报文里混入敏感串，验证客户端强制脱敏
                byte[] err = ("{\"code\":503,\"message\":\"fail sk-scs-secret-v8-8888\"}").getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(status, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            }
            long ver = serverVersion.get();
            String query = lastQuery.get();
            String body;
            if (query.contains("sinceVersion=" + ver)) {
                body = """
                        {"code":0,"data":{"changed":false,"version":%d,"updatedAt":"2026-12-31T10:00:00","effectiveScope":"GLOBAL"}}
                        """.formatted(ver);
            } else {
                String key = serverApiKey.get();
                String last4 = key.length() >= 4 ? key.substring(key.length() - 4) : "";
                body = """
                        {"code":0,"data":{"changed":true,"enabled":%s,"provider":"openai-compatible",
                        "baseUrl":"%s","model":"%s","apiKey":"%s","apiKeyConfigured":true,
                        "apiKeyMasked":"sk-****%s","apiKeyLast4":"%s","temperature":0.2,"maxTokens":1000,
                        "timeoutMs":55000,"timeoutSeconds":55,"version":%d,"updatedAt":"2026-12-31T10:00:00",
                        "effectiveScope":"GLOBAL"}}
                        """.formatted(serverEnabled.get(), serverBaseUrl.get(), serverModel.get(), key, last4, last4, ver);
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        sysServer.start();

        String sysBase = "http://127.0.0.1:" + sysServer.getAddress().getPort();
        client = new SysAiRuntimeClient(
                true, sysBase, "svc-sys-secret-tok", SysAiRuntimeClient.DEFAULT_ENDPOINT,
                "PROJECT_B", "SHEN_TIE", "SCS", 15_000L, 2_000L, false,
                SysAiRuntimeClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, false, MAPPER);

        // 1. 首次拉取 v8 成功
        var st1 = client.refreshNow();
        assertThat(sawForbiddenHeader.get()).isFalse();
        assertThat(lastQuery.get()).contains("subsystemCode=SCS", "projectId=PROJECT_B", "regionId=SHEN_TIE");
        assertThat(st1.configured()).isTrue();
        assertThat(st1.enabled()).isTrue();
        assertThat(st1.ready()).isTrue();
        assertThat(st1.version()).isEqualTo(8L);
        assertThat(st1.model()).isEqualTo("Qwen3.8-27B");
        assertThat(st1.baseUrl()).isEqualTo("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1");
        assertThat(st1.apiKeyLast4()).isEqualTo("8888");
        assertThat(st1.source()).isEqualTo("SYS");
        assertThat(client.currentCredentials().apiKey()).isEqualTo("sk-scs-secret-v8-8888");

        // 密钥零泄漏断言：toString / JSON 序列化 / 对外状态 DTO 均不得含明文密钥或服务令牌
        String credsStr = client.currentCredentials().toString();
        String credsJson = MAPPER.writeValueAsString(client.currentCredentials());
        String statusStr = st1.toString();
        String statusJson = MAPPER.writeValueAsString(st1);
        for (String leakedCandidate : new String[]{credsStr, credsJson, statusStr, statusJson}) {
            assertThat(leakedCandidate).doesNotContain("sk-scs-secret-v8-8888");
            assertThat(leakedCandidate).doesNotContain("svc-sys-secret-tok");
        }

        // 2. 第二次拉取携带 sinceVersion=8，SYS 返回 changed=false，内存密钥保留且仍为 SYS
        var st2 = client.refreshNow();
        assertThat(lastQuery.get()).contains("sinceVersion=8");
        assertThat(st2.source()).isEqualTo("SYS");
        assertThat(st2.version()).isEqualTo(8L);
        assertThat(client.currentCredentials().apiKey()).isEqualTo("sk-scs-secret-v8-8888");

        // 3. SYS 返回 503 时保留 v8 快照并切为 CACHE，错误文案不含明文密钥
        httpStatus.set(503);
        var st3 = client.refreshNow();
        assertThat(st3.ready()).isTrue();
        assertThat(st3.source()).isEqualTo("CACHE");
        assertThat(st3.version()).isEqualTo(8L);
        assertThat(st3.syncFailureCount()).isEqualTo(1L);
        assertThat(st3.lastError()).doesNotContain("sk-scs-secret-v8-8888");
        assertThat(client.currentCredentials().apiKey()).isEqualTo("sk-scs-secret-v8-8888");

        // 4. SYS 恢复并升版 v9 轮换密钥 -> 热切换无缝生效
        httpStatus.set(200);
        serverVersion.set(9L);
        serverApiKey.set("sk-scs-rotated-v9-9999");
        var st4 = client.refreshNow();
        assertThat(st4.source()).isEqualTo("SYS");
        assertThat(st4.version()).isEqualTo(9L);
        assertThat(st4.apiKeyLast4()).isEqualTo("9999");
        assertThat(st4.lastError()).isNull();
        assertThat(client.currentCredentials().apiKey()).isEqualTo("sk-scs-rotated-v9-9999");

        // 5. 若 SYS 下发非法 URL（SSRF 风险地址），拒绝覆盖并保留 v9 旧快照
        serverVersion.set(10L);
        serverBaseUrl.set("http://169.254.169.254/latest/meta-data");
        var st5 = client.refreshNow();
        assertThat(st5.source()).isEqualTo("CACHE");
        assertThat(st5.version()).isEqualTo(9L);
        assertThat(st5.baseUrl()).isEqualTo("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1");
        assertThat(st5.lastError()).contains("元数据");
        assertThat(client.currentCredentials().apiKey()).isEqualTo("sk-scs-rotated-v9-9999");

        // 6. SYS 管理员停用（enabled=false）-> 诚实切换停用态且立即清空堆内明文密钥（P2-3）
        serverVersion.set(11L);
        serverEnabled.set(false);
        serverBaseUrl.set("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1");
        var st6 = client.refreshNow();
        assertThat(st6.enabled()).isFalse();
        assertThat(st6.ready()).isFalse();
        assertThat(st6.version()).isEqualTo(11L);
        assertThat(client.currentCredentials().apiKey()).isEmpty();
    }

    @Test
    @DisplayName("后台异步轮询与热路径非阻塞：慢 SYS 响应期间读取 status/credentials 耗时 < 200ms 且后台自动升版")
    void backgroundPollingIsNonBlockingAndAutoRotates() throws Exception {
        AtomicInteger calls = new AtomicInteger(0);
        AtomicLong version = new AtomicLong(8L);
        sysServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sysServer.createContext("/api/v1/sys/internal/ai-runtime", ex -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                try {
                    Thread.sleep(600L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            long v = version.get();
            String key = v == 8L ? "sk-bg-key-v8-1111" : "sk-bg-key-v9-2222";
            String body = """
                    {"code":0,"data":{"changed":true,"enabled":true,"provider":"openai-compatible",
                    "baseUrl":"http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1",
                    "model":"Qwen3.8-27B","apiKey":"%s","apiKeyConfigured":true,
                    "apiKeyMasked":"sk-****%s","apiKeyLast4":"%s","version":%d}}
                    """.formatted(key, key.substring(key.length() - 4), key.substring(key.length() - 4), v);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        sysServer.start();

        String sysBase = "http://127.0.0.1:" + sysServer.getAddress().getPort();
        client = new SysAiRuntimeClient(
                true, sysBase, "svc-tok", SysAiRuntimeClient.DEFAULT_ENDPOINT,
                "PROJECT_B", "SHEN_TIE", "SCS", 120L, 2_000L, false,
                SysAiRuntimeClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, true, MAPPER);

        long t0 = System.nanoTime();
        client.startBackgroundSync();
        // 首次同步阻塞在 600ms 慢响应上，但调用线程读 status/currentCredentials 必须毫秒级非阻塞返回
        var immediate = client.status();
        var immediateCreds = client.currentCredentials();
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertThat(elapsedMs).as("启动后台轮询与读取状态绝不得阻塞调用线程").isLessThan(200L);
        assertThat(immediate.configured()).isTrue();
        assertThat(immediateCreds).isNull();

        // 等待后台完成首次 v8 同步
        waitUntil(() -> client.status().version() == 8L, 3000L);
        assertThat(client.status().ready()).isTrue();
        assertThat(client.currentCredentials().apiKey()).isEqualTo("sk-bg-key-v8-1111");

        // 模拟服务端热切换 v9，无需重启自动轮询感知
        version.set(9L);
        waitUntil(() -> client.status().version() == 9L, 3000L);
        assertThat(client.currentCredentials().apiKey()).isEqualTo("sk-bg-key-v9-2222");
    }

    @Test
    @DisplayName("URL / SSRF 校验：放行受控内网代理与公网 HTTPS，拦截非法协议、内嵌凭据、元数据及未授权私网")
    void urlAndSsrfGuardValidation() {
        SysAiRuntimeClient prodClient = new SysAiRuntimeClient(
                true, "http://sys.bpoc-cloud.svc.cluster.local:18080", "svc-tok",
                SysAiRuntimeClient.DEFAULT_ENDPOINT, "PROJECT_B", "SHEN_TIE", "SCS",
                15_000L, 3_000L, false, SysAiRuntimeClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, false, MAPPER);
        SysAiRuntimeClient loopbackClient = new SysAiRuntimeClient(
                true, "http://127.0.0.1:18080", "svc-tok",
                SysAiRuntimeClient.DEFAULT_ENDPOINT, "PROJECT_B", "SHEN_TIE", "SCS",
                15_000L, 3_000L, true, SysAiRuntimeClient.DEFAULT_ALLOWED_INTERNAL_HOSTS, false, MAPPER);

        // 放行受控白名单与公网 HTTPS
        assertThatCode(() -> prodClient.validateModelBaseUrl("http://ai-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1"))
                .doesNotThrowAnyException();
        assertThatCode(() -> prodClient.validateModelBaseUrl("http://ai-model-proxy:18047/v1"))
                .doesNotThrowAnyException();
        assertThatCode(() -> prodClient.validateModelBaseUrl("https://api.example.com/v1"))
                .doesNotThrowAnyException();
        assertThatCode(() -> loopbackClient.validateModelBaseUrl("http://127.0.0.1:18047/v1"))
                .doesNotThrowAnyException();

        // 拦截非法 scheme / 内嵌账密 / 查询参数 / 元数据 / 未授权内网（含 .svc 与单标签主机名）/ 私网 IP / 外部明文 HTTP / 生产回环
        String[] badUrls = {
                "",
                "file:///etc/passwd",
                "ftp://ai-model-proxy:21/v1",
                "http://user:pass@ai-model-proxy:18047/v1",
                "http://ai-model-proxy:18047/v1?foo=bar",
                "http://169.254.169.254/latest/meta-data",
                "http://100.100.100.200/latest/meta-data",
                "http://10.0.0.15:8080/v1",
                "http://192.168.1.10:8080/v1",
                "http://opengauss.bpoc-cloud.svc.cluster.local:5432/v1",
                "https://kubernetes.default.svc",
                "https://iam:8443",
                "https://sys:18080/v1",
                "http://unlisted.internal/v1",
                "http://127.0.0.1:18047/v1",
                "http://public-model.example.com/v1"
        };
        for (String bad : badUrls) {
            assertThatThrownBy(() -> prodClient.validateModelBaseUrl(bad))
                    .as("应拦截非法代理地址: %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(40L);
        }
        assertThat(cond.getAsBoolean()).as("等待后台异步热同步超时").isTrue();
    }
}
