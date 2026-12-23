package com.mt.wms.panel;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.mt.wms.panel.PanelRules.*;
import static org.junit.jupiter.api.Assertions.*;

class PanelRulesTest {
    private final Map<String,String> goods=Map.of("ASH","粉煤灰","R16","螺纹钢");
    private static BigDecimal n(int x){return BigDecimal.valueOf(x);}
    private static Location silo(int i,String state,int qty){
        var lots=qty==0?List.<Lot>of():List.of(new Lot("ASH","粉煤灰","Ⅱ级","B",n(qty),n(0),n(0),List.of()));
        return new Location(i,"S"+i,i,"SILO","BULK",null,false,true,false,null,n(3000000),i>40?2:1,
            state,n(27),n(state.equals("HIGH")?28:10),n(15000),"1",lots);
    }
    private static Input plan(String mode,String quantity){
        return new Input(mode,"ASH",null,quantity,null,"T1",null,null,false,1);
    }
    @Test void emptyFirstAndFaultFallback(){
        var all=List.of(silo(1,"NORMAL",500),silo(3,"NORMAL",0),silo(7,"NORMAL",0));
        assertEquals("S3",run(all,plan("IN","25"),goods).options().get(0).code());
        var retry=run(List.of(all.get(0),silo(3,"FAULT",0),all.get(2)),plan("IN","25"),goods);
        assertEquals("S7",retry.options().get(0).code());
        assertEquals("设备故障",retry.options().get(2).reason());
    }
    @Test void cannotCombineSilosForOneTruck(){
        var r=run(List.of(silo(39,"NORMAL",15),silo(40,"NORMAL",15)),plan("OUT","25"),goods);
        assertTrue(r.options().stream().noneMatch(Option::ok));
        assertNull(siloReason(silo(39,"NORMAL",15),plan("OUT","15"),n(15000)));
        assertEquals("顶部进料中，禁止发料",siloReason(silo(4,"IN",30),plan("OUT","15"),n(15000)));
    }
    @Test void stateCapacityAndInvalidNumbers(){
        for(String state:List.of("IN","OUT","FULL","HIGH","FAULT","CONFLICT","STALE","MISSING","OCCUPIED","STOP","UNRECOGNIZED"))
            assertNotNull(siloReason(silo(3,state,0),plan("IN","25"),n(25000)),state);
        assertNotNull(siloReason(silo(41,"NORMAL",0),plan("IN","25"),n(25000)));
        assertNotNull(siloReason(silo(2,"NORMAL",2999),plan("IN","25"),n(25000)));
        assertEquals(0,run(List.of(),plan("IN","0.001"),goods).kg().compareTo(n(1)));
        for(String s:List.of("0","-1","1e3","", "0.0009","1.2345"))
            assertThrows(IllegalArgumentException.class,()->run(List.of(),plan("IN",s),goods));
        assertThrows(IllegalArgumentException.class,()->decimal("2.5",0,"捆数"));
    }
    private static Location slot(int id,String kind,boolean isolated,int kg,int frozen,int assigned){
        var list=kg<0?List.<Lot>of():List.of(new Lot("R16","螺纹钢","Φ16","B",n(1-frozen-assigned),n(frozen),n(assigned),
            List.of(new Bundle("SIM-"+id,n(kg)))));
        return new Location(id,"P"+id,id,kind,"A"+id,"QC"+id,isolated,true,false,null,n(4000),0,null,null,null,null,"1",list);
    }
    @Test void steelRankingAndWeight(){
        var list=List.of(slot(1,"STEEL_STORAGE",false,-1,0,0),slot(2,"STEEL_STORAGE",false,2000,0,0),
            slot(3,"STEEL_STORAGE",false,0,0,0),slot(4,"STEEL_STORAGE",false,2001,0,0));
        var r=run(list,new Input("STEEL","R16","B","1","2000",null,null,null,false,1),goods);
        assertEquals("P2",r.options().get(0).code());
        assertEquals("P1",r.options().get(1).code());
        assertEquals("现有货物实重待核",r.options().get(2).reason());
        assertEquals("承载余量不足",r.options().get(3).reason());
    }
    @Test void moveChecksBothEnds(){
        var in=new Input("MOVE",null,null,null,null,null,"SIM-1","P2",false,1);
        var source=slot(1,"STEEL_STORAGE",false,2000,0,0);
        var target=slot(2,"STEEL_STORAGE",false,-1,0,0);
        assertTrue(move(List.of(source,target),in).cross());
        for(var p:List.of(slot(1,"STEEL_STORAGE",false,2000,1,0),slot(1,"STEEL_STORAGE",false,2000,0,1),
            slot(1,"STEEL_STORAGE",true,2000,0,0),slot(1,"STEEL_STORAGE",false,0,0,0)))
            assertFalse(move(List.of(p,target),in).options().get(0).ok());
        for(String k:List.of("NO_STORAGE","TRANSFER","TRAFFIC"))
            assertFalse(move(List.of(source,slot(2,k,false,-1,0,0)),in).options().get(0).ok());
        assertFalse(move(List.of(source,slot(2,"STEEL_STORAGE",true,-1,0,0)),in).options().get(0).ok());
    }
}
