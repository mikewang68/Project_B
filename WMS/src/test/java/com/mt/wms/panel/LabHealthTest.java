package com.mt.wms.panel;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;

class LabHealthTest {
    final LabHealth lab=new LabHealth();
    final Instant t=Instant.now();
    LabHealth.Event event(String id,String fault,int v,String type){
        return new LabHealth.Event(id,"QC-07",fault,v,type,t,"模拟工单-1");
    }
    LabHealth.Status state(){
        return lab.board().devices().stream().filter(s->s.asset().code().equals("QC-07")).findFirst().orElseThrow();
    }
    @Test void replayAndOrder(){
        assertEquals(133,lab.board().devices().size());
        var fault=event("1","A",1,"FAULT");
        var receipt=lab.accept(fault,false);
        lab.accept(event("2","A",2,"MAINTENANCE"),false);
        assertEquals(receipt,lab.accept(fault,false));
        assertEquals("检修中",state().restriction());
        assertThrows(IllegalArgumentException.class,()->lab.accept(event("1","B",1,"FAULT"),false));
        assertThrows(IllegalArgumentException.class,()->lab.accept(event("3","A",1,"FAULT"),false));
        assertThrows(IllegalArgumentException.class,()->lab.accept(event("4","A",4,"RECHECK"),true));
        assertEquals(2,lab.board().recent().size());
    }
    @Test void recheckRequiresFreshReadingAndNoFault(){
        lab.accept(event("1","A",1,"FAULT"),false);
        lab.accept(event("2","A",2,"MAINTENANCE"),false);
        lab.accept(event("3","A",3,"RECOVERED"),false);
        assertEquals("待复核",state().restriction());
        var verify=event("4","A",4,"RECHECK");
        assertThrows(IllegalArgumentException.class,()->lab.accept(verify,false));
        for(String s:new String[]{"OFFLINE","STALE","OCCUPIED"}){
            lab.accept(event(s,s,1,s),false);
            assertThrows(IllegalArgumentException.class,()->lab.accept(verify,true));
        }
        lab.accept(event("N","N",1,"NORMAL"),false);
        lab.accept(event("5","B",1,"FAULT"),false);
        assertThrows(IllegalArgumentException.class,()->lab.accept(verify,true));
        lab.accept(event("6","B",2,"MAINTENANCE"),false);
        lab.accept(event("7","B",3,"RECOVERED"),false);
        lab.accept(verify,true);
        assertEquals("待复核",state().restriction());
        lab.accept(event("8","B",4,"RECHECK"),true);
        assertEquals("",state().restriction());
    }
}
