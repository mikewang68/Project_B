package com.bproject.ehm.monitoring.application;

import com.bproject.ehm.alarm.domain.model.Alarm;
import com.bproject.ehm.alarm.domain.model.AlarmStatus;
import com.bproject.ehm.asset.application.DeviceView;
import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.monitoring.domain.model.PointQualitySnapshot;
import com.bproject.ehm.platform.security.EhmFeatureRoutes;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FleetMonitorServiceTest {
    final Instant now = Instant.parse("2026-12-27T08:00:00Z");
    final DeviceView device = new DeviceView("A-01","示例","筒仓","粉料线","运行",100,"正常","good",100d,
            "已接入","无活动告警",null,"检修",null,null,null,null,now,1L,null);
    final MeasurementPoint run = MeasurementPoint.create("A-01-RUN","A-01","COMP-1","运行反馈",
            FleetMonitorService.RUN_FEEDBACK,"状态","PLC","RUN_FB",5,0d,1d,true,now);

    PointQualitySnapshot feedback(double value, int age) {
        return PointQualitySnapshot.assess(run.code(), device.code(), true, 5, 0d, 1d,
                value, now.minusSeconds(age), now.minusSeconds(age), null, now);
    }

    Alarm alarm(String level, String source) {
        return new Alarm("AL-01",device.code(),device.name(),"COMP-1",level,level,"检测记录",
                AlarmStatus.NEW,null,source,now,null,null,null,List.of(),1L);
    }

    FleetMonitorService.Card card(List<Alarm> alarms, PointQualitySnapshot sample) {
        return FleetMonitorService.card(device, alarms, List.of(run),
                sample == null ? Map.of() : Map.of(run.code(), sample), now);
    }

    @Test void staticAssetStatusCannotStandInForPhysicalFeedback() {
        assertEquals("UNKNOWN",card(List.of(),null).state());
        assertEquals("UNKNOWN",card(List.of(),feedback(1,31)).state());
        assertEquals("UNKNOWN",card(List.of(),feedback(0.5,1)).state());
        assertEquals("NORMAL",card(List.of(),feedback(1,1)).state());
        assertEquals("STOPPED",card(List.of(),feedback(0,1)).state());
    }

    @Test void liveAlarmSeverityAndSimulatedEventsStaySeparate() {
        assertEquals("WARNING",card(List.of(alarm("warn","规则")),null).state());
        assertEquals("FAULT",card(List.of(alarm("critical","规则")),feedback(0,1)).state());
        var sim = card(List.of(alarm("critical","PUBLIC_SIM_DATA_QUALITY")),null);
        assertEquals("UNKNOWN",sim.state());
        assertEquals(1,sim.simulatedAlarms());
        assertEquals(0,sim.alarms());
    }

    @Test void animationKeyIsAllowListedAndUpdateIsBackwardCompatible() {
        var original=Asset.create("A-01","示例","筒仓","粉料线",null,"巡检",now).withAnimation("silo");
        assertEquals("silo",original.update("新名称","筒仓","粉料线",null,"巡检",now).withAnimation(null).animationKey());
        assertNull(original.withAnimation("auto").animationKey());
        assertThrows(IllegalArgumentException.class,()->original.withAnimation("https://untrusted.example/shape.svg"));
    }

    @Test void onlyExistingReadPermissionsAreUsed() {
        var board=EhmFeatureRoutes.resolve("GET","/api/ehm/v1/realtime/fleet");
        var details=EhmFeatureRoutes.resolve("GET","/api/ehm/v1/realtime/fleet/A-01/alarms");
        assertEquals("ehealth:rt:realtime:view",board.nativePermission());
        assertEquals("ehealth:alert:center:view",details.nativePermission());
        assertNull(EhmFeatureRoutes.resolve("POST","/api/ehm/v1/realtime/fleet"));
    }
}
