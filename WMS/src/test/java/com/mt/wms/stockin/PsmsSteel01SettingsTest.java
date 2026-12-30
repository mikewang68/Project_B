package com.mt.wms.stockin;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;

class PsmsSteel01SettingsTest {
    @Test void callbacksRequireExplicitWriteAndTaskAndApprovedTarget(){
        var cfg=new PsmsInboundSettings(true,"I".repeat(40),"O".repeat(40),"C","OWNER","PROJECT","REGION");
        var env=new MockEnvironment().withProperty("WMS_PSMS_STEEL01_ENABLED","true");
        ReflectionTestUtils.setField(cfg,"environment",env);
        cfg.operations(true,"W","svc",900);
        cfg.delivery();
        assertTrue(cfg.preflightOnly());
        assertThrows(PsmsInboundException.class,cfg::requireWrite);
        env.setProperty("WMS_PSMS_STEEL01_WRITE_ENABLED","true");
        cfg.delivery();
        cfg.requireWrite();
        assertFalse(cfg.canSendCallbacks());
        env.setProperty("WMS_PSMS_CALLBACK_ENABLED","true");
        assertThrows(IllegalStateException.class,cfg::delivery);
        env.setProperty("WMS_PSMS_STEEL01_CALLBACK_TASK","GY-TEST");
        env.setProperty("WMS_PSMS_CALLBACK_URL",PsmsInboundSettings.CALLBACK_URL);
        cfg.delivery();
        assertTrue(cfg.canSendCallbacks());
        env.setActiveProfiles("prod");
        assertThrows(IllegalStateException.class,cfg::delivery);
    }
    @Test void pilotRequiresExchangeAndProhibitsCallbacks(){
        var cfg=new PsmsInboundSettings(true,"I".repeat(40),"O".repeat(40),"C","OWNER","PROJECT","REGION");
        var env=new MockEnvironment();
        ReflectionTestUtils.setField(cfg,"environment",env);
        cfg.delivery();
        assertFalse(cfg.canSendCallbacks());
        assertFalse(cfg.steel01());
        env.setProperty("WMS_PSMS_STEEL01_ENABLED","true");
        assertThrows(IllegalStateException.class,cfg::delivery);
        env.setProperty("WMS_PSMS_PREFLIGHT_ONLY","true");
        cfg.operations(true,"W","svc",900);
        cfg.delivery();
        assertTrue(cfg.bundles());
        assertTrue(cfg.preflightOnly());
        assertFalse(cfg.canSendCallbacks());
        env.setProperty("WMS_PSMS_CALLBACK_ENABLED","true");
        assertThrows(IllegalStateException.class,cfg::delivery);
    }
}
