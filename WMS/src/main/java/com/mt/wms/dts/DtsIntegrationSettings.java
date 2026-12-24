package com.mt.wms.dts;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Independent read-only machine credentials for DTS (SYS-I-11 / WMS-EX02). */
@Component
public final class DtsIntegrationSettings {
    public static final String DEFAULT_ALLOWED_CIDRS = "127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16";
    private final boolean enabled;
    private final String readonlyToken;
    private final String warehouseCode;
    private final List<CidrRule> allowedCidrs;

    public DtsIntegrationSettings(
            @Value("${WMS_DTS_ENABLED:false}") boolean enabled,
            @Value("${WMS_DTS_READONLY_TOKEN:}") String readonlyToken,
            @Value("${WMS_DTS_ALLOWED_CIDRS:" + DEFAULT_ALLOWED_CIDRS + "}") String allowedCidrsRaw,
            @Value("${WMS_DTS_WAREHOUSE_CODE:}") String warehouseCode) {
        this.enabled = enabled;
        this.readonlyToken = readonlyToken == null ? "" : readonlyToken;
        this.warehouseCode = warehouseCode == null ? "" : warehouseCode.trim();
        this.allowedCidrs = parseCidrs(allowedCidrsRaw);
        if (enabled && !validToken(this.readonlyToken)) {
            throw new IllegalStateException("启用 DTS 只读联动必须配置独立的 WMS_DTS_READONLY_TOKEN（32~256 位可见 ASCII 字符）");
        }
    }

    private static boolean validToken(String token) {
        return token.length() >= 32 && token.length() <= 256
                && token.chars().allMatch(c -> c >= 33 && c <= 126);
    }

    public boolean enabled() {
        return enabled;
    }

    public String warehouseCode() {
        return warehouseCode;
    }

    public boolean accepts(HttpServletRequest request) {
        if (!enabled || request == null) return false;
        String candidate = extractToken(request);
        if (candidate == null || candidate.isEmpty()) return false;
        return MessageDigest.isEqual(
                readonlyToken.getBytes(StandardCharsets.UTF_8),
                candidate.getBytes(StandardCharsets.UTF_8));
    }

    private static String extractToken(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            return auth.substring(7);
        }
        String serviceToken = request.getHeader("X-SSO-Service-Token");
        if (serviceToken != null && !serviceToken.isBlank()) {
            return serviceToken.trim();
        }
        return null;
    }

    public boolean isAllowedSource(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank() || allowedCidrs.isEmpty()) return false;
        try {
            byte[] addr = InetAddress.getByName(remoteAddr.trim()).getAddress();
            for (CidrRule rule : allowedCidrs) {
                if (rule.matches(addr)) return true;
            }
            return false;
        } catch (Exception invalid) {
            return false;
        }
    }

    private static List<CidrRule> parseCidrs(String raw) {
        List<CidrRule> rules = new ArrayList<>();
        if (raw == null || raw.isBlank()) return rules;
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) continue;
            String[] pieces = trimmed.split("/", 2);
            try {
                byte[] network = InetAddress.getByName(pieces[0].trim()).getAddress();
                int maxBits = network.length * 8;
                int prefix = pieces.length == 2 ? Integer.parseInt(pieces[1].trim()) : maxBits;
                if (prefix < 0 || prefix > maxBits) {
                    throw new IllegalStateException("WMS_DTS_ALLOWED_CIDRS 前缀长度非法: " + trimmed);
                }
                rules.add(new CidrRule(network, prefix));
            } catch (IllegalStateException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalStateException("WMS_DTS_ALLOWED_CIDRS 格式非法: " + trimmed, ex);
            }
        }
        return List.copyOf(rules);
    }

    private record CidrRule(byte[] network, int prefixBits) {
        boolean matches(byte[] addr) {
            if (addr.length != network.length) return false;
            int fullBytes = prefixBits / 8;
            int remBits = prefixBits % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (addr[i] != network[i]) return false;
            }
            if (remBits > 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                return (addr[fullBytes] & mask) == (network[fullBytes] & mask);
            }
            return true;
        }
    }
}
