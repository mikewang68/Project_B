package com.mt.wms.stockin;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PsmsTransportTest {
    private final PsmsInboundSettings config=new PsmsInboundSettings(true,UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),"LAB","LAB-A","SIM-B","SIM-REGION-01");
    private final String origin="https://gateway.example.invalid";
    private final String endpoint="/api/integrations/wms/inbound-events";

    @Test void preservesLocalDefaultAndPinsGateway(){
        assertEquals(PsmsInboundSettings.CALLBACK_URL,config.callback().toString());
        config.transport(origin+endpoint,origin,"192.0.2.1",7,2);
        assertTrue(config.approvedPeer("192.0.2.1"));
        assertFalse(config.approvedPeer("192.0.2.2"));
        assertEquals(7,config.timeout());
        assertEquals(origin+endpoint,config.callback().toString());
    }
    @Test void invalidCallbackOrTimeoutFailsStartup(){
        for(String url:new String[]{origin+endpoint+"?a=b",origin+endpoint+"#fragment",origin+"/different",
               "https://other.invalid"+endpoint,"http://gateway.example.invalid"+endpoint,
               "https://user@gateway.example.invalid"+endpoint})
            assertThrows(IllegalStateException.class,()->config.transport(url,origin,"",5,2));
        assertThrows(IllegalStateException.class,()->config.transport("","","",31,2));
    }
    @Test void jointDeliveryRequiresOptInAndApprovedHttps() {
        var environment = new org.springframework.mock.env.MockEnvironment();
        environment.setActiveProfiles("joint");
        org.springframework.test.util.ReflectionTestUtils.setField(config, "environment", environment);
        config.delivery();
        assertFalse(config.canSendCallbacks());
        environment.setProperty("WMS_PSMS_CALLBACK_ENABLED", "true");
        assertThrows(IllegalStateException.class, config::delivery);
        config.transport(origin+endpoint,origin,"127.0.0.1",5,2);
        config.delivery();
        assertTrue(config.canSendCallbacks());
    }

    @Test void machineOperationsRequireExplicitScopeAndLifetime(){
        assertFalse(config.exchange());
        assertThrows(IllegalStateException.class,()->config.operations(true,"","",900));
        assertThrows(IllegalStateException.class,()->config.operations(true,"A","service",0));
        config.operations(true,"A","service",900);
        assertTrue(config.exchange());
    }
}
