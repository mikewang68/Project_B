package com.bproject.safety.module.personnel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.WebSocketSessionRegistry;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.personnel.repository.PersonnelRepository;
import com.bproject.safety.module.personnel.service.PersonnelPositionService;
import com.bproject.safety.support.siteplan.SitePlan;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** P0-A 人员位置防跳变回归：米制防钳位、迟到帧拒绝、多来源互斥、TTL 过期回退台账。 */
class PersonnelPositionStabilityTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private PersonnelRepository repository;
    private MutableClock clock;
    private PersonnelPositionService service;

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) { this.now = start; }

        void advanceSeconds(long seconds) { this.now = this.now.plusSeconds(seconds); }

        @Override public ZoneId getZone() { return ZONE; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return now; }
    }

    @BeforeEach
    void setup() {
        repository = Mockito.mock(PersonnelRepository.class);
        clock = new MutableClock(Instant.parse("2026-12-25T02:00:00Z"));
        DomainLivePublisher publisher = new DomainLivePublisher(
                new WebSocketSessionRegistry(), new ObjectMapper(), clock, new LiveEventGate());
        service = new PersonnelPositionService(repository, publisher, clock, null, 30L);

        DemoPersonnel base = new DemoPersonnel();
        base.id = "P-1001";
        base.name = "王建国";
        base.x = 41.732;
        base.y = 86.5;
        base.missingPosition = false;
        when(repository.findById("P-1001")).thenReturn(Optional.of(base));
    }

    @Test
    @DisplayName("米制坐标不会钳到 (100,100)：显式 m 与自动识别米制均按 CAD 窗口换算")
    void metresConvertedToPercentInsteadOfClamped() {
        double[] expected = SitePlan.get().toPercent(3855.0, 1600.0);
        boolean ok = service.apply("P-1001", 3855.0, 1600.0, null, 0.3, "m", null, "gateway-uwb");
        assertThat(ok).isTrue();
        PersonnelPositionService.LivePosition pos = service.get("P-1001");
        assertThat(pos.x()).isCloseTo(expected[0], org.assertj.core.data.Offset.offset(0.2));
        assertThat(pos.y()).isCloseTo(expected[1], org.assertj.core.data.Offset.offset(0.2));
        assertThat(pos.x()).isLessThan(99.0);

        // 未显式传 coordUnit，但数值明显在 CAD 米制窗口内也能识别
        PersonnelPositionService service2 = new PersonnelPositionService(repository,
                new DomainLivePublisher(new WebSocketSessionRegistry(), new ObjectMapper(), clock, new LiveEventGate()),
                clock, null, 30L);
        assertThat(service2.apply("P-1001", 3855.0, 1600.0, null, null, null, null, "gw")).isTrue();
        assertThat(service2.get("P-1001").x()).isCloseTo(expected[0], org.assertj.core.data.Offset.offset(0.2));
    }

    @Test
    @DisplayName("迟到旧帧拒绝：乱序到达的旧采集时间不会把人员拉回旧位置")
    void staleOutOfOrderFrameRejected() {
        String t1 = OffsetDateTime.of(2026, 12, 25, 10, 0, 0, 0, ZoneOffset.ofHours(8)).toString();
        String t2 = OffsetDateTime.of(2026, 12, 25, 10, 0, 5, 0, ZoneOffset.ofHours(8)).toString();

        assertThat(service.apply("P-1001", 40.0, 60.0, null, null, null, t2, "gw")).isTrue();
        // 迟到 5 秒前的旧帧
        assertThat(service.apply("P-1001", 10.0, 10.0, null, null, null, t1, "gw")).isFalse();
        assertThat(service.get("P-1001").x()).isEqualTo(40.0);
        assertThat(service.get("P-1001").y()).isEqualTo(60.0);
    }

    @Test
    @DisplayName("多源互斥：同一人员在 TTL 内由某命名来源持续上报时，其他命名来源写入被忽略")
    void competingSourcesDoNotOverwriteWithinTtl() {
        assertThat(service.apply("P-1001", 30.0, 40.0, null, null, null, null, "source-A")).isTrue();
        clock.advanceSeconds(5);
        // 另一命名来源在 TTL 内插入：拒绝
        assertThat(service.apply("P-1001", 80.0, 85.0, null, null, null, null, "source-B")).isFalse();
        assertThat(service.get("P-1001").x()).isEqualTo(30.0);

        // 原持续来源正常推进：接受
        assertThat(service.apply("P-1001", 31.0, 41.0, null, null, null, null, "source-A")).isTrue();
        assertThat(service.get("P-1001").x()).isEqualTo(31.0);

        // 原来源停止超过 TTL（但尚未被 overlay 清理）后，新来源可以接管
        clock.advanceSeconds(31);
        assertThat(service.apply("P-1001", 80.0, 85.0, null, null, null, null, "source-B")).isTrue();
        assertThat(service.get("P-1001").x()).isEqualTo(80.0);
    }

    @Test
    @DisplayName("TTL 过期：实时上报停止超过有效期后回到台账基准坐标并标记 expired")
    void positionExpiresToLedgerCoordinates() {
        assertThat(service.apply("P-1001", 60.0, 62.0, null, 0.2, null, null, "source-A")).isTrue();
        DemoPersonnel live = service.overlay(repository.findById("P-1001").orElseThrow());
        assertThat(live.positionSource).isEqualTo("live");
        assertThat(live.getX()).isEqualTo(60.0);

        clock.advanceSeconds(31);
        DemoPersonnel expired = service.overlay(repository.findById("P-1001").orElseThrow());
        assertThat(expired.positionSource).isEqualTo("expired");
        assertThat(expired.getX()).isEqualTo(41.732);
        assertThat(expired.getY()).isEqualTo(86.5);
        // P2-02：只读 overlay 不再移除过期缓存，连续两次 GET 均稳定返回 expired 而非跳变回 snapshot
        DemoPersonnel expiredAgain = service.overlay(repository.findById("P-1001").orElseThrow());
        assertThat(expiredAgain.positionSource).isEqualTo("expired");
        assertThat(service.get("P-1001")).isNotNull();
        assertThat(service.get("P-1001").x()).isEqualTo(60.0);
    }
}
