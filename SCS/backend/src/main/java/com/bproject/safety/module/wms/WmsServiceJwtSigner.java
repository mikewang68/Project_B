package com.bproject.safety.module.wms;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 第四阶段 WMS 正式只读接口独立短效 HS256 服务 JWT 签发器。
 *
 * <p>严格遵循 R4 规范：
 * <ul>
 *   <li>签名算法固定 {@code HS256}，独立随机密钥不少于 32 字节（RFC 7518 §3.2）；</li>
 *   <li>标准声明：{@code iss=scs}、{@code sub=svc-scs}、单一字符串受众 {@code aud=wms}、
 *       {@code scope=wms:scs:read}；</li>
 *   <li>{@code iat} / {@code exp} 使用真实 UTC Unix 秒，有效期上限 120 秒；</li>
 *   <li>任何异常或诊断输出均不含密钥与令牌明文。</li>
 * </ul>
 */
public final class WmsServiceJwtSigner {

    public static final int MIN_SECRET_BYTES = 32;
    public static final int MAX_TTL_SECONDS = 120;

    private final ObjectMapper mapper;
    private final Clock clock;

    public WmsServiceJwtSigner(ObjectMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 校验签名配置是否满足 R4 强安全门槛；返回空串表示合法，否则返回脱敏原因。 */
    public String validateConfig(WmsIntegrationProperties props) {
        if (props == null) {
            return "WMS 配置对象为空";
        }
        String secret = props.getJwtSecret();
        if (secret == null || secret.isBlank()) {
            return "未配置独立 HS256 服务密钥（app.wms-integration.jwt-secret）";
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            return "独立 HS256 服务密钥长度不足 " + MIN_SECRET_BYTES + " 字节";
        }
        if (isBlank(props.getJwtIssuer()) || isBlank(props.getJwtSubject())
                || isBlank(props.getJwtAudience()) || isBlank(props.getJwtScope())) {
            return "JWT 身份声明（iss/sub/aud/scope）未完整配置";
        }
        int ttl = props.getJwtTtlSeconds();
        if (ttl < 1 || ttl > MAX_TTL_SECONDS) {
            return "短效服务 JWT 有效期须在 1–" + MAX_TTL_SECONDS + " 秒之间";
        }
        return "";
    }

    /** 签发一枚基于真实 UTC 的短效 HS256 服务 JWT。 */
    public String sign(WmsIntegrationProperties props) {
        String issue = validateConfig(props);
        if (!issue.isEmpty()) {
            throw new IllegalStateException(issue);
        }
        long nowSec = clock.instant().getEpochSecond();
        long expSec = nowSec + props.getJwtTtlSeconds();
        try {
            Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("alg", "HS256");
            header.put("typ", "JWT");

            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("iss", props.getJwtIssuer());
            claims.put("sub", props.getJwtSubject());
            claims.put("aud", props.getJwtAudience());
            claims.put("scope", props.getJwtScope());
            claims.put("iat", nowSec);
            claims.put("exp", expSec);

            String encodedHeader = encoder.encodeToString(mapper.writeValueAsBytes(header));
            String encodedPayload = encoder.encodeToString(mapper.writeValueAsBytes(claims));
            String signingInput = encodedHeader + "." + encodedPayload;

            Mac mac = Mac.getInstance("HmacSHA256");
            byte[] keyBytes = props.getJwtSecret().getBytes(StandardCharsets.UTF_8);
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            byte[] signature = mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + encoder.encodeToString(signature);
        } catch (Exception ex) {
            throw new IllegalStateException("签发 WMS 短效服务 JWT 失败");
        }
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }
}
