package com.bproject.safety.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@ExtendWith(MockitoExtension.class)
class IdempotencyServiceTest {
    @Mock StringRedisTemplate redis;
    @Mock ValueOperations<String, String> valueOps;
    IdempotencyService service;

    @BeforeEach
    void setUp() {
        service = new IdempotencyService(redis, 600);
        // 部分用例（blankKey/release）不访问 opsForValue，使用 lenient 避免严格模式报错
        lenient().when(redis.opsForValue()).thenReturn(valueOps);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void firstRequestAcquiresAndCompletes() {
        String storeKey = service.resolveStorageKey("k1");
        when(valueOps.setIfAbsent(eq(storeKey), eq("PROCESSING"), any(Duration.class))).thenReturn(true);
        assertThat(service.acquire("k1")).isTrue();
        service.complete("k1", "RESULT-A");
        verify(valueOps).set(eq(storeKey), eq("RESULT-A"), any(Duration.class));
    }

    @Test
    void duplicateRequestIsDetected() {
        when(valueOps.setIfAbsent(any(), any(), any(Duration.class))).thenReturn(false);
        assertThat(service.acquire("k1")).isFalse();
    }

    @Test
    void completedResultIsReturnedForReplay() {
        String storeKey = service.resolveStorageKey("k1");
        when(valueOps.get(storeKey)).thenReturn("RESULT-A");
        assertThat(service.getCompletedResult("k1")).contains("RESULT-A");
    }

    @Test
    void processingValueIsNotCompletedResult() {
        String storeKey = service.resolveStorageKey("k1");
        when(valueOps.get(storeKey)).thenReturn("PROCESSING");
        assertThat(service.getCompletedResult("k1")).isEmpty();
    }

    @Test
    void processRunsActionOnlyOnceForSameKey() {
        AtomicInteger runs = new AtomicInteger();
        String storeKey = service.resolveStorageKey("k");
        when(valueOps.get(storeKey)).thenReturn(null, "DONE");
        when(valueOps.setIfAbsent(eq(storeKey), eq("PROCESSING"), any(Duration.class))).thenReturn(true);

        String first = service.process("k", () -> {
            runs.incrementAndGet();
            return "DONE";
        });
        String second = service.process("k", () -> {
            runs.incrementAndGet();
            return "DONE-NEW";
        });

        assertThat(first).isEqualTo("DONE");
        assertThat(second).isEqualTo("DONE");
        assertThat(runs.get()).isEqualTo(1);
    }

    @Test
    void blankKeyBypassesStoreAndAlwaysRuns() {
        AtomicInteger runs = new AtomicInteger();
        service.process("", () -> String.valueOf(runs.incrementAndGet()));
        service.process(null, () -> String.valueOf(runs.incrementAndGet()));
        assertThat(runs.get()).isEqualTo(2);
        verify(redis, never()).opsForValue();
    }

    @Test
    void redisFailureDegradesToPassThrough() {
        when(valueOps.setIfAbsent(any(), any(), any(Duration.class)))
                .thenThrow(new RuntimeException("Kvrocks connection refused"));
        assertThat(service.acquire("k1")).isTrue();
        verify(valueOps, times(1)).setIfAbsent(any(), any(), any(Duration.class));
    }

    @Test
    void releaseDeletesKey() {
        String storeKey = service.resolveStorageKey("k1");
        service.release("k1");
        verify(redis).delete(storeKey);
    }

    @Test
    void isolatesMethodAndUriAcrossL1SuperAndBackgroundAndRejectsOversizedKeys() {
        // 1. 后台无 ServletRequestAttributes 及 callInBackgroundScope 下均不抛 NPE，且生成定长 SHA-256 哈希键
        RequestContextHolder.resetRequestAttributes();
        String bgKey = service.resolveStorageKey("k-same");
        assertThat(bgKey).startsWith(IdempotencyService.KEY_PREFIX).hasSize(IdempotencyService.KEY_PREFIX.length() + 3 + 64);

        ScopeTriple shenTie = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
        String scopedBgKey = com.bproject.safety.config.ScsCentralScope.callInBackgroundScope(
                shenTie, () -> service.resolveStorageKey("k-same"));
        assertThat(scopedBgKey).startsWith(IdempotencyService.KEY_PREFIX + "v2:").isNotEqualTo(bgKey);

        // 2. L1_SUPER 全局管理员在不同 URI / Method 下使用相同 Idempotency-Key 绝不串键（P2-02）
        var globalFilter = ScopeSql.build(ScopeSql.Mode.GLOBAL, List.of());
        UserContext l1 = new UserContext(
                2, "u-l1", "l1admin", "l1admin", "l1admin", "L1_SUPER", false, "SCS",
                "PROJECT_B", "SHEN_TIE", "SCS",
                ScopeSql.Mode.GLOBAL, List.of(shenTie), List.of(),
                Set.of("ADMIN"), Set.of("SCS"), Map.of("SCS:alarms", Set.of("CONFIRM")),
                Set.of(), "sid-1",
                globalFilter.my_info(), globalFilter.my_project_zone_info(),
                globalFilter.my_info_template(), globalFilter.my_project_zone_info_template(),
                globalFilter.scope_params());
        MockHttpServletRequest req1 = new MockHttpServletRequest("POST", "/api/v1/alerts/ALM-1/confirm");
        com.bproject.safety.config.ScsCentralScope.bind(req1, l1);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req1));
        String l1Confirm1 = service.resolveStorageKey("k-same");

        MockHttpServletRequest req2 = new MockHttpServletRequest("POST", "/api/v1/alerts/ALM-2/confirm");
        com.bproject.safety.config.ScsCentralScope.bind(req2, l1);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req2));
        String l1Confirm2 = service.resolveStorageKey("k-same");

        assertThat(l1Confirm1).isNotEqualTo(l1Confirm2);
        assertThat(l1Confirm1).isNotEqualTo(bgKey);

        // 3. 超过 256 字符的超长幂等键直接拒绝（400）
        String oversized = "x".repeat(IdempotencyService.MAX_KEY_LENGTH + 1);
        assertThatThrownBy(() -> service.resolveStorageKey(oversized))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).status().value()).isEqualTo(400));
    }
}
