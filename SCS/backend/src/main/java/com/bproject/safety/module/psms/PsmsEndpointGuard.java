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

    /**
     * 校验用于 HTTP 请求头（如 {@code Idempotency-Key}）的安全 ASCII 标识符：
     * 仅允许可见 US-ASCII（0x21~0x7E）且禁止路径分隔符、控制字符、空白或非 ASCII 字符。
     */
    static boolean isSafeAsciiIdentifier(String value) {
        if (value == null || value.isBlank() || value.length() > 128) {
            return false;
        }
        String trimmed = value.trim();
        if (".".equals(trimmed) || "..".equals(trimmed)) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < 0x21 || ch > 0x7E || ch == '/' || ch == '\\' || ch == '?' || ch == '#') {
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

    static boolean isLoopbackOrLocalHost(String hostLower) {
        if (hostLower == null || hostLower.isBlank()) {
            return true;
        }
        String normalized = hostLower.trim().toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if ("localhost".equals(normalized) || normalized.endsWith(".localhost")
                || "0.0.0.0".equals(normalized) || "::1".equals(normalized) || "[::1]".equals(normalized)) {
            return true;
        }
        if (normalized.startsWith("127.") || normalized.startsWith("0.")) {
            return true;
        }
        String bare = normalized;
        boolean bracketed = bare.startsWith("[") && bare.endsWith("]");
        if (bracketed) {
            bare = bare.substring(1, bare.length() - 1);
        }
        int zoneIdx = bare.indexOf('%');
        if (zoneIdx >= 0) {
            bare = bare.substring(0, zoneIdx);
        }
        if (bare.startsWith("::ffff:7f") || bare.startsWith("::ffff:127.")) {
            return true;
        }
        byte[] ipv4 = parseIpv4Literal(bare);
        if (ipv4 != null) {
            return isLoopbackOrLocalIpv4(ipv4[0], ipv4[1], ipv4[2], ipv4[3]);
        }
        if (bracketed || bare.indexOf(':') >= 0) {
            byte[] ipv6 = parseIpv6Literal(bare);
            // 畸形 IPv6 字面量按 fail-closed 拒绝，不做 DNS 解析
            return ipv6 == null || isLoopbackOrLocalIpv6(ipv6);
        }
        return false;
    }

    private static boolean isLoopbackOrLocalIpv4(byte b0, byte b1, byte b2, byte b3) {
        int o0 = b0 & 0xFF;
        int o1 = b1 & 0xFF;
        // 127.0.0.0/8 (loopback), 0.0.0.0/8 (unspecified/current-network), 169.254.0.0/16 (link-local)
        return o0 == 127 || o0 == 0 || (o0 == 169 && o1 == 254);
    }

    private static boolean isLoopbackOrLocalIpv6(byte[] b) {
        if (b == null || b.length != 16) {
            return true;
        }
        boolean first15Zero = true;
        for (int i = 0; i < 15; i++) {
            if (b[i] != 0) {
                first15Zero = false;
                break;
            }
        }
        // :: (unspecified) and ::1 (loopback, including 0:0:0:0:0:0:0:1 / 0000:...:0001)
        if (first15Zero && (b[15] == 0 || b[15] == 1)) {
            return true;
        }
        // fe80::/10 (link-local)
        if ((b[0] & 0xFF) == 0xFE && (b[1] & 0xC0) == 0x80) {
            return true;
        }
        // ::ffff:0:0/96 (IPv4-mapped IPv6, both dotted and hex forms)
        boolean first10Zero = true;
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                first10Zero = false;
                break;
            }
        }
        if (first10Zero && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
            return isLoopbackOrLocalIpv4(b[12], b[13], b[14], b[15]);
        }
        // ::/96 (deprecated IPv4-compatible IPv6)
        if (first10Zero && b[10] == 0 && b[11] == 0) {
            return isLoopbackOrLocalIpv4(b[12], b[13], b[14], b[15]);
        }
        // ::ffff:0:0:0/96 (IPv4-translated IPv6)
        boolean first8Zero = true;
        for (int i = 0; i < 8; i++) {
            if (b[i] != 0) {
                first8Zero = false;
                break;
            }
        }
        if (first8Zero && (b[8] & 0xFF) == 0xFF && (b[9] & 0xFF) == 0xFF && b[10] == 0 && b[11] == 0) {
            return isLoopbackOrLocalIpv4(b[12], b[13], b[14], b[15]);
        }
        return false;
    }

    /** 纯字面量 IPv4 解析（绝不触发 DNS 解析）。 */
    private static byte[] parseIpv4Literal(String s) {
        if (s == null || s.isEmpty() || s.indexOf(':') >= 0) {
            return null;
        }
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
            }
            int v = Integer.parseInt(p);
            if (v < 0 || v > 255) {
                return null;
            }
            out[i] = (byte) v;
        }
        return out;
    }

    /** 纯字面量 IPv6 解析（支持全展开、前导零、双冒号压缩及尾部点分 IPv4 映射，绝不触发 DNS）。 */
    private static byte[] parseIpv6Literal(String s) {
        if (s == null || s.isEmpty() || s.indexOf(':') < 0) {
            return null;
        }
        String work = s;
        if (work.indexOf('.') >= 0) {
            int lastColon = work.lastIndexOf(':');
            if (lastColon < 0) {
                return null;
            }
            byte[] v4 = parseIpv4Literal(work.substring(lastColon + 1));
            if (v4 == null) {
                return null;
            }
            int hi = ((v4[0] & 0xFF) << 8) | (v4[1] & 0xFF);
            int lo = ((v4[2] & 0xFF) << 8) | (v4[3] & 0xFF);
            work = work.substring(0, lastColon + 1) + Integer.toHexString(hi) + ":" + Integer.toHexString(lo);
        }
        int doubleColon = work.indexOf("::");
        if (doubleColon >= 0 && work.indexOf("::", doubleColon + 2) >= 0) {
            return null;
        }
        int[] groups = new int[8];
        if (doubleColon >= 0) {
            String leftPart = work.substring(0, doubleColon);
            String rightPart = work.substring(doubleColon + 2);
            String[] left = leftPart.isEmpty() ? new String[0] : leftPart.split(":", -1);
            String[] right = rightPart.isEmpty() ? new String[0] : rightPart.split(":", -1);
            if (left.length + right.length > 7) {
                return null;
            }
            for (int i = 0; i < left.length; i++) {
                int v = parseHex16(left[i]);
                if (v < 0) return null;
                groups[i] = v;
            }
            int rightStart = 8 - right.length;
            for (int i = 0; i < right.length; i++) {
                int v = parseHex16(right[i]);
                if (v < 0) return null;
                groups[rightStart + i] = v;
            }
        } else {
            String[] parts = work.split(":", -1);
            if (parts.length != 8) {
                return null;
            }
            for (int i = 0; i < 8; i++) {
                int v = parseHex16(parts[i]);
                if (v < 0) return null;
                groups[i] = v;
            }
        }
        byte[] out = new byte[16];
        for (int i = 0; i < 8; i++) {
            out[i * 2] = (byte) ((groups[i] >>> 8) & 0xFF);
            out[i * 2 + 1] = (byte) (groups[i] & 0xFF);
        }
        return out;
    }

    private static int parseHex16(String group) {
        if (group == null || group.isEmpty() || group.length() > 4) {
            return -1;
        }
        int val = 0;
        for (int i = 0; i < group.length(); i++) {
            int digit = Character.digit(group.charAt(i), 16);
            if (digit < 0) {
                return -1;
            }
            val = (val << 4) | digit;
        }
        return val;
    }

    private static String formatOrigin(URI uri) {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        int port = uri.getPort();
        return port > 0 ? scheme + "://" + host + ":" + port : scheme + "://" + host;
    }
}
