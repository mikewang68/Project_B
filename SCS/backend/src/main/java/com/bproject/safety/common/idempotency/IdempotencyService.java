package com.bproject.safety.common.idempotency;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 基于 Kvrocks（Redis 协议）的通用幂等服务。
 *
 * <p>前端对所有非 GET 请求自动携带 Idempotency-Key；多实例部署时，
 * 不能使用 JVM 内存做去重，因此以 Kvrocks 为共享存储：</p>
 * <pre>
 *   idempotency:{key} = PROCESSING | 结果摘要，带 TTL
 * </pre>
 * 本阶段只提供通用基础能力（业务写接口在后续阶段接入）。
 * Kvrocks 不可用时降级为直接执行，不阻断业务。
 */
@Service
public class IdempotencyService {
    public static final String KEY_PREFIX = "idempotency:";
    public static final String PROCESSING = "PROCESSING";
    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    private final StringRedisTemplate redis;
    private final Duration ttl;

    public IdempotencyService(StringRedisTemplate redis,
                              @Value("${app.idempotency.ttl-seconds:600}") long ttlSeconds) {
        this.redis = redis;
        this.ttl = Duration.ofSeconds(ttlSeconds);
    }

    public static final int MAX_KEY_LENGTH = 256;

    /** 已完成的重复请求：返回上次结果摘要；处理中或不存在返回 empty。 */
    public Optional<String> getCompletedResult(String key) {
        if (isBlank(key)) {
            return Optional.empty();
        }
        validateKeyLength(key);
        try {
            String value = redis.opsForValue().get(resolveStorageKey(key));
            if (value == null || PROCESSING.equals(value)) {
                return Optional.empty();
            }
            return Optional.of(value);
        } catch (RuntimeException ex) {
            log.warn("Kvrocks 读取幂等键失败，降级放行 key={} cause={}", key, ex.toString());
            return Optional.empty();
        }
    }

    /**
     * 尝试占用幂等键。
     *
     * @return true=首次占用成功；false=键已存在（重复请求或并发请求）
     */
    public boolean acquire(String key) {
        if (isBlank(key)) {
            return true;
        }
        validateKeyLength(key);
        try {
            Boolean ok = redis.opsForValue().setIfAbsent(resolveStorageKey(key), PROCESSING, ttl);
            return !Boolean.FALSE.equals(ok);
        } catch (RuntimeException ex) {
            log.warn("Kvrocks 写入幂等键失败，降级放行 key={} cause={}", key, ex.toString());
            return true;
        }
    }

    /** 请求成功完成：写入结果摘要并续期 TTL。 */
    public void complete(String key, String resultSummary) {
        if (isBlank(key)) {
            return;
        }
        validateKeyLength(key);
        try {
            redis.opsForValue().set(resolveStorageKey(key),
                    resultSummary == null ? "OK" : resultSummary, ttl);
        } catch (RuntimeException ex) {
            log.warn("Kvrocks 写入幂等结果失败 key={} cause={}", key, ex.toString());
        }
    }

    /** 请求执行失败：删除占位，允许客户端重试。 */
    public void release(String key) {
        if (isBlank(key)) {
            return;
        }
        validateKeyLength(key);
        try {
            redis.delete(resolveStorageKey(key));
        } catch (RuntimeException ex) {
            log.warn("Kvrocks 释放幂等键失败 key={} cause={}", key, ex.toString());
        }
    }

    /**
     * 通用幂等执行模板：相同 key 只真正执行一次 action，重复请求直接返回首次结果摘要。
     * 处理中的并发重复请求抛出 IllegalStateException（由上层映射为 409）。
     */
    public String process(String key, Supplier<String> action) {
        if (isBlank(key)) {
            return action.get();
        }
        validateKeyLength(key);
        Optional<String> cached = getCompletedResult(key);
        if (cached.isPresent()) {
            return cached.get();
        }
        if (!acquire(key)) {
            throw new IllegalStateException("相同 Idempotency-Key 的请求正在处理中: " + key);
        }
        try {
            String result = action.get();
            complete(key, result);
            return result;
        } catch (RuntimeException ex) {
            release(key);
            throw ex;
        }
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void validateKeyLength(String key) {
        if (key != null && key.trim().length() > MAX_KEY_LENGTH) {
            throw com.bproject.safety.common.error.ApiException.badRequest(
                    "Idempotency-Key 长度不得超过 " + MAX_KEY_LENGTH + " 字符");
        }
    }

    /**
     * 计算当前上下文与请求维度隔离的定长 SHA-256 存储键：
     * 安全判空 {@code RequestContextHolder}（防止后台作用域 NPE），并在无上下文、L1_SUPER 与 SCOPED
     * 全部分支统一拼入 {@code method + requestURI}，彻底杜绝跨接口串键与超长 Header 键注入。
     */
    public String resolveStorageKey(String key) {
        validateKeyLength(key);
        String trimmedKey = key == null ? "" : key.trim();
        var reqAttrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        jakarta.servlet.http.HttpServletRequest request =
                (reqAttrs instanceof org.springframework.web.context.request.ServletRequestAttributes sra)
                        ? sra.getRequest() : null;
        String method = (request != null && request.getMethod() != null && !request.getMethod().isBlank())
                ? request.getMethod() : "BACKGROUND";
        String uri = (request != null && request.getRequestURI() != null && !request.getRequestURI().isBlank())
                ? request.getRequestURI() : "BACKGROUND";

        var context = com.bproject.safety.config.ScsCentralScope.current();
        String identity;
        if (context == null) {
            identity = "ANON\nGLOBAL\n" + method + "\n" + uri + "\n" + trimmedKey;
        } else if (context.adminLevel().equals("L1_SUPER")
                && context.scopeMode() != com.bproject.iam.context.ScopeSql.Mode.DENY) {
            identity = "L1_SUPER\n" + context.userId() + "\nGLOBAL\n" + method + "\n" + uri + "\n" + trimmedKey;
        } else {
            var tuple = com.bproject.safety.config.ScsCentralScope.writeScope();
            identity = "SCOPED\n" + context.userId() + "\n" + tuple.projectId() + "\n" + tuple.regionId()
                    + "\n" + tuple.subsystemCode() + "\n" + method + "\n" + uri + "\n" + trimmedKey;
        }
        try {
            String hex = java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256")
                            .digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            return KEY_PREFIX + "v2:" + hex;
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
