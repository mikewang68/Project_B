package com.bproject.safety.module.alert.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bproject.safety.common.idempotency.IdempotencyService;
import com.bproject.safety.module.alert.service.AlertChangeNotifier;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.SqlProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 建单去重咨询锁：一次探测失败不能让锁一直失效，边缘补传建单也要加锁。 */
class AlertDedupLockTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T02:00:00Z"), ZoneId.of("Asia/Shanghai"));

    @AfterEach
    void clearTransactionFlag() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    @DisplayName("数据库类型首次探测失败：下一次重新探测并正常加锁，且不另占连接")
    void failedProbeIsRetried() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.execute(any(ConnectionCallback.class)))
                .thenThrow(new CannotGetJdbcConnectionException("连接池暂时耗尽"))
                .thenReturn("PostgreSQL");
        JdbcAlertRepository repository = new JdbcAlertRepository(
                new NamedParameterJdbcTemplate(jdbc), new ObjectMapper(), new DemoMasterData(), CLOCK);
        TransactionSynchronizationManager.setActualTransactionActive(true);

        repository.acquireDedupLock("COLLISION:VEH-07:TIP-02");
        verify(jdbc, never()).query(any(PreparedStatementCreator.class), any(RowCallbackHandler.class));

        repository.acquireDedupLock("COLLISION:VEH-07:TIP-02");
        repository.acquireDedupLock("COLLISION:VEH-07:TIP-02");
        verify(jdbc, times(2)).query(
                argThat((PreparedStatementCreator c) -> c instanceof SqlProvider sql
                        && sql.getSql().contains("pg_advisory_xact_lock")),
                any(RowCallbackHandler.class));
        // 成功结果会缓存；探测始终借用当前事务的连接
        verify(jdbc, times(2)).execute(any(ConnectionCallback.class));
        verify(jdbc, never()).getDataSource();
    }

    @Test
    @DisplayName("边缘补传建单：先取去重锁，再查是否已有未关闭告警")
    void edgeReplayTakesDedupLockBeforeLookup() {
        InMemoryAlertRepository repository = spy(new InMemoryAlertRepository(CLOCK));
        AlertService service = new AlertService(repository, new IdempotencyService(null, 60L),
                new DemoUserProperties("USR-001", "李娜", "安全员", "安全管理组", "白班", true),
                new DemoMasterData(), CLOCK, mock(AlertChangeNotifier.class), () -> "ALM-X");

        var created = service.createEdgeReplayAlert(new AlertService.EdgeReplayDraft("EDGE-03", "OFF-1",
                OffsetDateTime.now(CLOCK).minusMinutes(5), "边缘", "离线越界", "危险区域闯入", "严重", "装卸区 A",
                "赵磊", null, "v3.2", null, null, null, 0, null, "本地判定", "本地声光"));

        String key = "EDGE-REPLAY:EDGE-03:OFF-1";
        assertThat(created.dedupKey).isEqualTo(key);
        var order = inOrder(repository);
        order.verify(repository).acquireDedupLock(key);
        order.verify(repository).findOpenByDedupKey(key);
        order.verify(repository).save(any());
    }
}
