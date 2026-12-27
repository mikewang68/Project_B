package com.bproject.safety.common.web;

import com.bproject.safety.common.error.ApiException;
import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 媒体资源（AI 抓拍图 {@code snapshotUrl}、视频流 {@code streamUrl}）协议与同源白名单校验器（P2-07）。
 *
 * <p>阻断恶意外链信标（跨站 {@code http://}/{@code https://} 抓拍图）、协议相对 URL（{@code //evil}）、
 * 伪协议（{@code javascript:}/{@code data:}/{@code file:}）、内嵌凭据（{@code user:pass@}）与路径穿越。
 */
public final class MediaUrlValidator {

    private static final Pattern ALLOWED_SNAPSHOT_PATH =
            Pattern.compile("^/(?:api/v1/ai-events/snapshots|demo-evidence)/[A-Za-z0-9._-]{1,200}$");

    private MediaUrlValidator() {
    }

    /**
     * 校验入站或上报的 AI 抓拍图地址：仅允许为空，或受控同源相对路径
     * {@code /api/v1/ai-events/snapshots/<file>}、{@code /demo-evidence/<file>}。
     */
    public static String validateSnapshotUrlOrThrow(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = rawUrl.trim();
        if (hasControlOrBackslash(trimmed)
                || trimmed.startsWith("//")
                || trimmed.contains("..")
                || !ALLOWED_SNAPSHOT_PATH.matcher(trimmed).matches()) {
            throw ApiException.unprocessable("抓拍图片地址不合法：仅允许同源受控路径（/api/v1/ai-events/snapshots/ 或 /demo-evidence/）");
        }
        return trimmed;
    }

    /**
     * 校验出站或下发的视频流播放地址：仅允许同源 {@code /api/} 相对路径，或不含账密的 {@code https://}/{@code wss://}
     * （以及本地回环开发态 {@code http://127.0.0.1} / {@code http://localhost}）。不合法返回 {@code null}。
     */
    public static String sanitizeStreamUrlOrNull(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = rawUrl.trim();
        if (hasControlOrBackslash(trimmed) || trimmed.startsWith("//") || trimmed.contains("..")) {
            return null;
        }
        if (trimmed.startsWith("/api/")) {
            return trimmed;
        }
        try {
            URI uri = URI.create(trimmed);
            if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) {
                return null;
            }
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) {
                return null;
            }
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            String lowerHost = host.toLowerCase(Locale.ROOT);
            if ("https".equals(lowerScheme) || "wss".equals(lowerScheme)) {
                return trimmed;
            }
            if (("http".equals(lowerScheme) || "ws".equals(lowerScheme))
                    && ("localhost".equals(lowerHost) || "127.0.0.1".equals(lowerHost))) {
                return trimmed;
            }
            return null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean hasControlOrBackslash(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x1F || c == 0x7F || c == '\\') {
                return true;
            }
        }
        return false;
    }
}
