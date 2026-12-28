package com.bproject.safety.module.psms;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Set;

/**
 * SCS ↔ PSMS（S1）对接地址与服务凭据边界校验器。
 *
 * <p>核心安全约束：
 * <ul>
 *   <li>读工艺根地址可独立配置，不重复拼接接口前缀，严禁指向旧调度路径或禁用保留端口（如 {@code bpoc-node6:18444}、
 *       历史回环端口 {@code 5182/5193/20910}）。</li>
 *   <li>默认（{@code allowLoopbackHttp=false}）强制要求可信 {@code https://} 源且拒绝回环/本地/{@code .invalid} 域名。</li>
 *   <li>严禁三方向 PSMS 令牌互相复用，亦严禁复用 DTS（{@code SCS_DTS_INBOUND_SERVICE_TOKEN} / {@code GY_DTS_READ_TOKEN}）、
 *       IAM 或 SYS 令牌。</li>
 * </ul>
 */
final class PsmsEndpointGuard {

    static final String REVOCATION_CALLBACK_PATH = "/api/integrations/scs/permit-revocations";
    static final int MAX_REVOCATION_PAYLOAD_CHARS = 16_384;
    private static final Set<Integer> FORBIDDEN_LEGACY_LOCAL_PORTS = Set.of(5182, 5193, 20910);

    private PsmsEndpointGuard() {
    }

    /** 校验并规范化工艺只读服务根地址（不含路径后缀、查询串与凭据）。 */
    static String validateProcessBaseUrl(String rawUrl, boolean allowLoopbackHttp) {
        URI uri = parseAndValidateOrigin(rawUrl, allowLoopbackHttp, "工艺只读服务地址");
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            throw new IllegalArgumentException(
                    "工艺只读服务地址必须为根源地址（不含 /api 或旧调度路径前缀）");
        }
        return formatOrigin(uri);
    }

    /** 校验工艺撤销回调完整地址（须匹配精确回调路径，禁止默认或旧调度路径）。 */
    static URI validateRevocationCallbackUrl(String rawUrl, boolean allowLoopbackHttp) {
        URI uri = parseAndValidateOrigin(rawUrl, allowLoopbackHttp, "S1 撤销回调地址");
        String path = uri.getRawPath();
        if (!REVOCATION_CALLBACK_PATH.equals(path)) {
            throw new IllegalArgumentException(
                    "S1 撤销回调地址路径必须精确为 " + REVOCATION_CALLBACK_PATH);
        }
        return uri;
    }

    /** 校验安全标识符（taskId / sourceEventId 等）不含空白、路径穿越或控制字符。 */
    static boolean isSafeIdentifier(String value) {
        if (value == null || value.isBlank() || value.length() > 128) {
            return false;
        }
        String trimmed = value.trim();
        if (".".equals(trimmed) || "..".equals(trimmed)) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (Character.isWhitespace(ch) || Character.isISOControl(ch)
                    || ch == '/' || ch == '\\' || ch == '?' || ch == '#') {
                return false;
            }
        }
        return true;
    }

    /** 常量时间比对：确认候选令牌不与任一禁止复用令牌相同（绝不输出明文）。 */
    static boolean equalsAnySecret(String candidate, String... forbiddenSecrets) {
        if (candidate == null || candidate.isBlank() || forbiddenSecrets == null) {
            return false;
        }
        byte[] left = candidate.trim().getBytes(StandardCharsets.UTF_8);
        for (String other : forbiddenSecrets) {
            if (other != null && !other.isBlank()
                    && MessageDigest.isEqual(left, other.trim().getBytes(StandardCharsets.UTF_8))) {
                return true;
            }
        }
        return false;
    }

    private static URI parseAndValidateOrigin(String rawUrl, boolean allowLoopbackHttp, String label) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("未配置" + label);
        }
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(label + "格式不合法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new IllegalArgumentException(label + "仅支持 https（隔离回环测试显式允许时方可用 http）");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(label + "禁止携带内嵌账密、查询参数或片段");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException(label + "缺少合法主机名");
        }
        String hostLower = host.endsWith(".") ? host.substring(0, host.length() - 1).toLowerCase(Locale.ROOT)
                : host.toLowerCase(Locale.ROOT);
        int port = uri.getPort();

        // 严禁复用专项试点端口 bpoc-node6:18444 及旧调度命名/路径
        if (("bpoc-node6".equals(hostLower) || hostLower.startsWith("bpoc-node6.")) && port == 18444) {
            throw new IllegalArgumentException(label + "禁止指向保留试点端口 bpoc-node6:18444");
        }
        if (hostLower.contains("shared-dispatch")
                || (uri.getRawPath() != null && uri.getRawPath().toLowerCase(Locale.ROOT).contains("shared-dispatch"))) {
            throw new IllegalArgumentException(label + "禁止指向旧调度共享通道");
        }

        boolean loopbackOrLocal = isLoopbackOrLocalHost(hostLower);
        if (loopbackOrLocal && FORBIDDEN_LEGACY_LOCAL_PORTS.contains(port)) {
            throw new IllegalArgumentException(label + "禁止指向历史本地开发端口 " + port);
        }

        if (!allowLoopbackHttp) {
            if (!"https".equals(scheme)) {
                throw new IllegalArgumentException(label + "在非隔离回环模式下必须使用 https");
            }
            if (loopbackOrLocal || hostLower.endsWith(".invalid") || "invalid".equals(hostLower)) {
                throw new IllegalArgumentException(label + "在非隔离回环模式下禁止使用回环、localhost 或 .invalid 地址");
            }
        } else if ("http".equals(scheme)) {
            // 隔离回环测试仅允许 http://127.0.0.1:<explicit-port>，不允许跨机明文 HTTP
            if (!"127.0.0.1".equals(hostLower) || port <= 0) {
                throw new IllegalArgumentException(label + "在隔离回环模式下仅允许 http://127.0.0.1:<port>");
            }
        }
        return uri;
    }

    private static boolean isLoopbackOrLocalHost(String hostLower) {
        if ("localhost".equals(hostLower) || hostLower.endsWith(".localhost")
                || "0.0.0.0".equals(hostLower) || "::1".equals(hostLower) || "[::1]".equals(hostLower)) {
            return true;
        }
        if (hostLower.startsWith("127.")) {
            return true;
        }
        return hostLower.startsWith("[::ffff:7f") || hostLower.startsWith("::ffff:7f");
    }

    private static String formatOrigin(URI uri) {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        int port = uri.getPort();
        return port > 0 ? scheme + "://" + host + ":" + port : scheme + "://" + host;
    }
}
