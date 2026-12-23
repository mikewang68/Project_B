package com.mt.wms.panel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mt.wms.deviceinbox.DeviceInbox;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.mt.wms.panel.LabDeviceController.*;

class LabDeviceControllerTest {
    private final ObjectMapper mapper=new ObjectMapper();
    private final LabDeviceController lab=new LabDeviceController(null,null,null,mapper);
    private final PanelRules.Location silo=new PanelRules.Location(1,"SILO-01",1,"SILO","A",null,false,true,
            false,null,new BigDecimal("3000000"),1,"NORMAL",new BigDecimal("27"),null,null,"0",List.of());
    private final List<PanelRules.Location> places=List.of(silo);
    private Sample sample(Input in) throws Exception {
        String dev="SIM-LAB-"+in.kind(), id="LAB3:TEST:"+dev+":1";
        byte[] raw=lab.encode(in,places,dev,id,1000);
        var env=mapper.readTree(raw);
        assertEquals(id,env.path("event_id").asText());
        assertEquals(DeviceInbox.hash(mapper.writeValueAsBytes(env.path("event"))),env.path("wire_sha256").asText());
        return lab.describe(new Stored(id,dev,1000,new String(raw,java.nio.charset.StandardCharsets.UTF_8),
                in.label(),null,false),places);
    }
    private Input level(String code,String n,boolean bad) {
        return new Input(Kind.SILO,null,null,null,null,code,new BigDecimal(n),bad);
    }
    @Test void thresholdAndQuality() throws Exception {
        assertEquals("OK",sample(level("SILO-01","0",false)).status());
        assertEquals("OK",sample(level("SILO-01","26.99",false)).status());
        assertEquals("HIGH",sample(level("SILO-01","27",false)).status());
        assertEquals("BAD",sample(level("SILO-01","28",true)).status());
    }
    @Test void invalidSiloAndRangeBlocked() {
        for (var n:List.of("-1","30.1","0.001"))
            assertThrows(IllegalArgumentException.class,()->points(level("SILO-01",n,false),places));
        assertThrows(IllegalArgumentException.class,()->points(level("SILO-41","10",false),places));
    }
    @Test void scaleReusesDeviceRules() throws Exception {
        assertEquals("24.12 t",sample(new Input(Kind.SCALE,null,36120,12000,true,null,null,false)).value());
        assertEquals("BAD",sample(new Input(Kind.SCALE,null,36120,12000,false,null,null,false)).status());
        assertEquals("BAD",sample(new Input(Kind.SCALE,null,36120,12000,true,null,null,true)).status());
        assertThrows(IllegalArgumentException.class,()->points(new Input(Kind.SCALE,null,12000,12000,true,null,null,false),places));
    }
    @Test void scanAndTagUseDifferentPoints() throws Exception {
        var hand=new Input(Kind.HAND,"SIM-01",null,null,null,null,null,false);
        var tag=new Input(Kind.BUNDLE,"SIM-01",null,null,null,null,null,false);
        assertEquals(1,points(hand,places).size());
        assertEquals(TAG,points(tag,places).get(1).get("point_code"));
        assertEquals("UNKNOWN",sample(tag).status());
        assertThrows(IllegalArgumentException.class,()->points(new Input(Kind.HAND,"",null,null,null,null,null,false),places));
    }
}
