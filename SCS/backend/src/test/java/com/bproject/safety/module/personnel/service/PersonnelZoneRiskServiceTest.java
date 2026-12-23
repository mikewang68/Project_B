package com.bproject.safety.module.personnel.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.geo.Polygon2D;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.InMemoryFenceRepository;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.personnel.model.PersonRiskLevels;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PersonnelZoneRiskServiceTest {

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> ref = new AtomicReference<>(Instant.parse("2026-12-19T00:00:00Z"));

        void plus(Duration d) {
            ref.updateAndGet(i -> i.plus(d));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return ref.get();
        }
    }

    private MutableClock clock;
    private InMemoryFenceRepository fences;
    private PersonnelZoneRiskService service;
    private DemoFence dangerFence;
    private double dangerX;
    private double dangerY;
    private double bufferX;
    private double bufferY;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        fences = new InMemoryFenceRepository();
        fences.resetDemoData();
        service = new PersonnelZoneRiskService(fences, clock, 20);
        dangerFence = fences.findAll().stream()
                .filter(f -> FenceStatuses.EFFECTIVE.equals(f.statusCode) && "危险区域".equals(f.kind))
                .findFirst().orElseThrow();
        dangerX = dangerFence.polygon.stream().mapToDouble(FencePoint::x).average().orElseThrow();
        dangerY = dangerFence.polygon.stream().mapToDouble(FencePoint::y).average().orElseThrow();
        FencePoint buf = Polygon2D.bufferApproachPoint(dangerFence.polygon, dangerFence.bufferDistance);
        bufferX = buf.x();
        bufferY = buf.y();
    }

    @Test
    @DisplayName("危险区进出：标红 -> 离开后待复核黄 -> 复核解除恢复正常")
    void dangerEnterLeaveAndReview() {
        var init = service.evaluate("P-1", 95, 5, false);
        assertThat(init.status()).isEqualTo(PersonnelZoneRiskService.NORMAL);
        assertThat(init.state()).isEqualTo("normal");

        // 正常状态拒绝复核，不空写复核记录
        assertThatThrownBy(() -> service.review("P-1", 95, 5, false, "误操作", null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("无需复核");
        assertThat(service.evaluate("P-1", 95, 5, false).lastReviewBy()).isNull();

        var in = service.evaluate("P-1", dangerX, dangerY, false);
        assertThat(in.status()).isEqualTo(PersonnelZoneRiskService.IN_DANGER);
        assertThat(in.state()).isEqualTo("danger");
        assertThat(in.fenceName()).isEqualTo(dangerFence.name);

        assertThatThrownBy(() -> service.review("P-1", dangerX, dangerY, false, "值班员", null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("危险区");

        var left = service.evaluate("P-1", 95, 5, false);
        assertThat(left.status()).isEqualTo(PersonnelZoneRiskService.PENDING_REVIEW);
        assertThat(left.state()).isEqualTo("warning");
        assertThat(left.reviewRequired()).isTrue();

        // 等待 20 秒后仍需人工复核，不自动恢复
        clock.plus(Duration.ofSeconds(60));
        assertThat(service.evaluate("P-1", 95, 5, false).status())
                .isEqualTo(PersonnelZoneRiskService.PENDING_REVIEW);

        var res = service.review("P-1", 95, 5, false, "张明", "确认安全");
        assertThat(res.status()).isEqualTo(PersonnelZoneRiskService.NORMAL);

        var after = service.evaluate("P-1", 95, 5, false);
        assertThat(after.status()).isEqualTo(PersonnelZoneRiskService.NORMAL);
        assertThat(after.lastReviewBy()).isEqualTo("张明");
    }

    @Test
    @DisplayName("缓冲区进出：仅进缓冲区后离开 20 秒自动恢复")
    void bufferAutoRecoversAfter20Seconds() {
        var in = service.evaluate("P-2", bufferX, bufferY, false);
        assertThat(in.status()).isEqualTo(PersonnelZoneRiskService.IN_BUFFER);
        assertThat(in.state()).isEqualTo("warning");

        assertThatThrownBy(() -> service.review("P-2", bufferX, bufferY, false, "值班员", null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("缓冲区");

        var left = service.evaluate("P-2", 95, 5, false);
        assertThat(left.status()).isEqualTo(PersonnelZoneRiskService.BUFFER_RECOVERING);
        assertThat(left.recoverInSeconds()).isEqualTo(20);

        clock.plus(Duration.ofSeconds(19));
        var still = service.evaluate("P-2", 95, 5, false);
        assertThat(still.status()).isEqualTo(PersonnelZoneRiskService.BUFFER_RECOVERING);
        assertThat(still.recoverInSeconds()).isEqualTo(1);

        clock.plus(Duration.ofSeconds(1));
        var recovered = service.evaluate("P-2", 95, 5, false);
        assertThat(recovered.status()).isEqualTo(PersonnelZoneRiskService.NORMAL);
        assertThat(recovered.state()).isEqualTo("normal");
    }

    @Test
    @DisplayName("待复核状态再次进入危险区直接标红；经缓冲区离开仍需复核")
    void reenterDangerAndExitViaBuffer() {
        service.evaluate("P-3", dangerX, dangerY, false);
        assertThat(service.evaluate("P-3", bufferX, bufferY, false).status())
                .isEqualTo(PersonnelZoneRiskService.IN_BUFFER);
        assertThat(service.evaluate("P-3", 95, 5, false).status())
                .isEqualTo(PersonnelZoneRiskService.PENDING_REVIEW);

        clock.plus(Duration.ofSeconds(30));
        assertThat(service.evaluate("P-3", 95, 5, false).status())
                .isEqualTo(PersonnelZoneRiskService.PENDING_REVIEW);

        assertThat(service.evaluate("P-3", dangerX, dangerY, false).status())
                .isEqualTo(PersonnelZoneRiskService.IN_DANGER);
    }

    @Test
    @DisplayName("越界告警关闭时自动解除待复核（仅离开后生效）")
    void alertClosureClearsPendingReview() {
        service.evaluate("P-4", dangerX, dangerY, false);
        DemoAlert alert = new DemoAlert();
        alert.id = "ALM-1";
        alert.dedupKey = "PERSON_INTRUSION:P-4:" + dangerFence.id;
        alert.reviewUser = "王建国";

        // 仍在危险区内：关闭不解除
        service.onAlertClosed(alert);
        assertThat(service.evaluate("P-4", dangerX, dangerY, false).status())
                .isEqualTo(PersonnelZoneRiskService.IN_DANGER);

        // 离开经缓冲区后关闭：同时清掉待复核和缓冲倒计时
        service.evaluate("P-4", bufferX, bufferY, false);
        service.evaluate("P-4", 95, 5, false);
        service.onAlertClosed(alert);
        var view = service.evaluate("P-4", 95, 5, false);
        assertThat(view.status()).isEqualTo(PersonnelZoneRiskService.NORMAL);
        assertThat(view.lastReviewBy()).isEqualTo("王建国");
    }

    @Test
    @DisplayName("离线人员保持离线灰色；设备区域围栏不给人员着色")
    void offlineStaysGrayAndDeviceFenceIgnored() {
        DemoPersonnel offline = new DemoPersonnel();
        offline.id = "P-OFF";
        offline.x = dangerX;
        offline.y = dangerY;
        offline.state = "offline";
        offline.riskCode = PersonRiskLevels.NORMAL;
        service.apply(offline, fences.findAll());
        assertThat(offline.state).isEqualTo("offline");
        assertThat(offline.zoneStatus).isEqualTo(PersonnelZoneRiskService.IN_DANGER);

        DemoFence deviceFence = fences.findAll().stream()
                .filter(f -> FenceStatuses.EFFECTIVE.equals(f.statusCode) && "设备区域".equals(f.kind))
                .findFirst().orElseThrow();
        double dx = deviceFence.polygon.stream().mapToDouble(FencePoint::x).average().orElseThrow();
        double dy = deviceFence.polygon.stream().mapToDouble(FencePoint::y).average().orElseThrow();
        List<DemoFence> onlyDevice = List.of(deviceFence);
        assertThat(service.evaluate("P-DEV", dx, dy, false, onlyDevice).status())
                .isEqualTo(PersonnelZoneRiskService.NORMAL);
    }
}
