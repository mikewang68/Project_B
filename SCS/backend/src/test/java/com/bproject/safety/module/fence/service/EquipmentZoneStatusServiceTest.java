package com.bproject.safety.module.fence.service;

import static org.junit.jupiter.api.Assertions.*;

import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.InMemoryFenceRepository;
import com.bproject.safety.module.personnel.service.PersonnelZoneRiskService;
import com.bproject.safety.support.masterdata.DemoDeviceMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EquipmentZoneStatusServiceTest {

    private InMemoryCollisionRepository collisionRepo;
    private InMemoryFenceRepository fenceRepo;
    private EquipmentZoneStatusService statusService;
    private PersonnelZoneRiskService zoneRiskService;

    @BeforeEach
    void setUp() {
        collisionRepo = new InMemoryCollisionRepository(new DemoDeviceMasterData(new DemoMasterData()));
        collisionRepo.resetDemoData();
        fenceRepo = new InMemoryFenceRepository();
        fenceRepo.resetDemoData();
        statusService = new EquipmentZoneStatusService(collisionRepo);
        zoneRiskService = new PersonnelZoneRiskService(
                fenceRepo, Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC), 20);
        zoneRiskService.setEquipmentZoneStatus(statusService);
    }

    @Test
    void linkedDeviceRunningActivatesEquipmentZone() {
        DemoFence tipperZone = fenceRepo.findById("FENCE-TIPPER-02").orElseThrow();
        DemoCollisionDevice tip02 = collisionRepo.findById("TIP-02").orElseThrow();
        tip02.status = "作业中";
        collisionRepo.save(tip02);

        statusService.decorate(tipperZone);
        assertEquals(Boolean.TRUE, tipperZone.dynamicActive);
        assertNotNull(tipperZone.activeReason);
        assertTrue(tipperZone.activeReason.contains("翻箱机"));

        DemoFence craneZone = fenceRepo.findById("FENCE-REBAR-CRANE-ZONE").orElseThrow();
        DemoCollisionDevice crane01 = collisionRepo.findById("CRANE-01").orElseThrow();
        crane01.status = "作业中";
        collisionRepo.save(crane01);

        statusService.decorate(craneZone);
        assertEquals(Boolean.TRUE, craneZone.dynamicActive);
        assertNotNull(craneZone.activeReason);
        assertTrue(craneZone.activeReason.contains("龙门吊"));
    }

    @Test
    void linkedDeviceStandbyDeactivatesEquipmentZone() {
        DemoFence tipperZone = fenceRepo.findById("FENCE-TIPPER-02").orElseThrow();
        DemoCollisionDevice tip02 = collisionRepo.findById("TIP-02").orElseThrow();
        tip02.status = "待机";
        tip02.speed = 5.0; // 待机/停机显式状态优先于速度
        collisionRepo.save(tip02);

        statusService.decorate(tipperZone);
        assertEquals(Boolean.FALSE, tipperZone.dynamicActive);
        assertNull(tipperZone.activeReason);
    }

    @Test
    void spatialFallbackActivatesUnboundEquipmentZoneWhenRunningDeviceEnters() {
        DemoFence siloZone = fenceRepo.findById("FENCE-SILO-LOADING").orElseThrow();
        assertTrue(siloZone.linkedDeviceIds == null || siloZone.linkedDeviceIds.isEmpty());

        statusService.decorate(siloZone);
        assertEquals(Boolean.FALSE, siloZone.dynamicActive);

        // 把 VEH-07 放进 FENCE-SILO-LOADING 中心 (36.0, 78.0) 且保持运行中
        DemoCollisionDevice veh = collisionRepo.findById("VEH-07").orElseThrow();
        veh.x = 36.0;
        veh.y = 78.0;
        veh.status = "运行中";
        collisionRepo.save(veh);

        statusService.decorate(siloZone);
        assertEquals(Boolean.TRUE, siloZone.dynamicActive);
        assertTrue(siloZone.activeReason.contains("区域内"));
    }

    @Test
    void nonEquipmentOrNonEffectiveFenceIsNotActivated() {
        DemoFence dangerFence = new DemoFence();
        dangerFence.id = "F-DANGER";
        dangerFence.kind = "危险区域";
        dangerFence.statusCode = FenceStatuses.EFFECTIVE;
        dangerFence.linkedDeviceIds = List.of("TIP-02");
        dangerFence.polygon = List.of(new FencePoint(10, 10), new FencePoint(20, 10), new FencePoint(15, 20));
        statusService.decorate(dangerFence);
        assertNull(dangerFence.dynamicActive);

        DemoFence draftEquip = new DemoFence();
        draftEquip.id = "F-DRAFT";
        draftEquip.kind = "设备区域";
        draftEquip.statusCode = FenceStatuses.DRAFT;
        draftEquip.linkedDeviceIds = List.of("TIP-02");
        draftEquip.polygon = List.of(new FencePoint(10, 10), new FencePoint(20, 10), new FencePoint(15, 20));
        statusService.decorate(draftEquip);
        assertEquals(Boolean.FALSE, draftEquip.dynamicActive);
    }

    @Test
    void activeEquipmentZoneElevatesPersonnelRiskToDangerAndPendingReviewWhenStopped() {
        DemoCollisionDevice tip02 = collisionRepo.findById("TIP-02").orElseThrow();
        tip02.status = "待机";
        collisionRepo.save(tip02);

        // FENCE-TIPPER-02 中心 (42.0, 86.5)
        var idleView = zoneRiskService.evaluate("P-TEST", 42.0, 86.5, false);
        assertEquals(PersonnelZoneRiskService.NORMAL, idleView.status());

        tip02.status = "作业中";
        collisionRepo.save(tip02);
        var activeView = zoneRiskService.evaluate("P-TEST", 42.0, 86.5, false);
        assertEquals(PersonnelZoneRiskService.IN_DANGER, activeView.status());

        tip02.status = "待机";
        collisionRepo.save(tip02);
        var afterStopView = zoneRiskService.evaluate("P-TEST", 42.0, 86.5, false);
        assertEquals(PersonnelZoneRiskService.PENDING_REVIEW, afterStopView.status());
    }

    @Test
    void hollowCutoutsExcludeTipperRoomsAndRestroomFromOuterFence() {
        // TIP-02 位于 2# 翻箱室镂空孔洞内，不应误激活外层的散料门吊跨区
        DemoFence bulkCrane = fenceRepo.findById("FENCE-BULK-CRANE-ZONE").orElseThrow();
        assertNotNull(bulkCrane.holes);
        assertEquals(4, bulkCrane.holes.size());
        DemoCollisionDevice tip02 = collisionRepo.findById("TIP-02").orElseThrow();
        tip02.status = "作业中";
        collisionRepo.save(tip02);
        statusService.decorate(bulkCrane);
        assertEquals(Boolean.FALSE, bulkCrane.dynamicActive);

        // 人员位于露天堆放区内部的维修间镂空孔洞 (13.1, 45.7) 内，不应触发露天堆放区预警
        DemoFence openStorage = fenceRepo.findById("FENCE-OPEN-STORAGE").orElseThrow();
        var insideMaintHole = zoneRiskService.evaluate("P-HOLE", 13.1, 45.7, false, List.of(openStorage));
        assertEquals(PersonnelZoneRiskService.NORMAL, insideMaintHole.status());
        // 落在露天堆放区实心部分 (11.5, 52.0) 时触发预警
        var insideOpenSolid = zoneRiskService.evaluate("P-SOLID", 11.5, 52.0, false, List.of(openStorage));
        assertEquals(PersonnelZoneRiskService.IN_BUFFER, insideOpenSolid.status());
    }
}
