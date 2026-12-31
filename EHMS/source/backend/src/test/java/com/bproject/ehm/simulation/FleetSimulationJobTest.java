package com.bproject.ehm.simulation;

import com.bproject.ehm.alarm.domain.model.Alarm;
import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.health.domain.model.HealthAssessment;
import com.bproject.ehm.maintenance.domain.model.WorkOrder;
import com.bproject.ehm.monitoring.domain.model.DeviceSnapshot;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.ProjectContext;
import com.bproject.ehm.workbench.domain.model.UserTask;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class FleetSimulationJobTest {
    @Test void shiftsHistoryAndWorkflowsAreCoherentAcrossAuthorizedRegions() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("create schema ehms");
        jdbc.execute("create table ehms.aggregate_store(project_id varchar(64) not null,region_id varchar(64) not null,"
                +"subsystem_code varchar(64) not null,aggregate_type varchar(64) not null,aggregate_id varchar(192) not null,"
                +"payload clob not null,updated_at timestamp with time zone not null,"
                +"primary key(project_id,region_id,subsystem_code,aggregate_type,aggregate_id))");
        var store=new OpenGaussJsonStore(jdbc,new ObjectMapper().registerModule(new JavaTimeModule()),"ehms","aggregate_store",false);
        var transaction=new TransactionTemplate(new DataSourceTransactionManager(ds));
        var job=new FleetSimulationJob(store,transaction);
        var data=new FleetSyntheticData(store);
        Instant now=Instant.parse("2026-12-30T04:00:00Z");
        var byState=new HashMap<String,String>();
        for(int i=1;i<=240;i++){
            String code="CAT-S14-"+i;
            byState.putIfAbsent(FleetScenario.at("SHEN_TIE",code,List.of(),now).state(),code);
        }
        assertEquals(Set.of("NORMAL","WARNING","FAULT","STOPPED"),byState.keySet());
        try(var project=ProjectContext.bind("PROJECT_B");var scope=SimulationRunScope.bindFleet("SHEN_TIE")){
            for(String code:byState.values())seed(store,now,code,false);
            seed(store,now,"CAT-REAL-01",true);
        }
        for(String region:List.of("WUHAN_TIE","XIZANG_TIE")){
            try(var project=ProjectContext.bind("PROJECT_B");var scope=SimulationRunScope.bindFleet(region)){
                seed(store,now,"SAMPLE-LIVE-"+region,false);
            }
        }
        job.tick(now);
        try(var project=ProjectContext.bind("PROJECT_B");var scope=SimulationRunScope.bindFleet("SHEN_TIE")){
            assertEquals(4,store.findAll("device-snapshot",DeviceSnapshot.class).size());
            assertTrue(store.find("device-snapshot","CAT-REAL-01",DeviceSnapshot.class).isEmpty());
            assertEquals(3,store.findAll("health-assessment",HealthAssessment.class).size());
            assertEquals(2,store.findAll("alarm",Alarm.class).size());
            assertFalse(store.findAll("work-order",WorkOrder.class).isEmpty());
            assertFalse(store.findAll("user-task",UserTask.class).isEmpty());
            byState.forEach((expected,code)->{
                var f=data.current(code,now).orElseThrow();
                var snap=store.find("device-snapshot",code,DeviceSnapshot.class).orElseThrow();
                assertEquals(expected,f.state());
                assertEquals(f.score(),snap.health());
                assertEquals(FleetSyntheticData.LABEL,snap.ready());
                var p=store.find("measurement-point",code+"-TEMP",MeasurementPoint.class).orElseThrow();
                assertFalse(p.enabled());
                var series=data.history(p,now.minusSeconds(8*86400),now.plusSeconds(1),500);
                assertEquals(29,series.size());
                assertEquals(f.values().get(p.code()),series.get(series.size()-1).value());
                assertTrue(series.stream().allMatch(s->Boolean.TRUE.equals(s.simulated())));
            });
            assertTrue(store.findAll("point-quality",Map.class).isEmpty());
        }
        Integer before=jdbc.queryForObject("select count(*) from ehms.aggregate_store",Integer.class);
        job.tick(now.plusSeconds(30));
        assertEquals(before,jdbc.queryForObject("select count(*) from ehms.aggregate_store",Integer.class));
        try(var project=ProjectContext.bind("PROJECT_B");var scope=SimulationRunScope.bindFleet("WUHAN_TIE")){
            assertEquals(1,store.findAll(FleetSyntheticData.CURRENT,FleetSyntheticData.Frame.class).size());
            assertTrue(data.current("SAMPLE-LIVE-XIZANG_TIE",now).isEmpty());
        }
        assertEquals(0,jdbc.queryForObject("select count(*) from ehms.aggregate_store where region_id='EHMS_DEMO'",Integer.class));
        job.tick(now.plusSeconds(86400));
        try(var project=ProjectContext.bind("PROJECT_B");var scope=SimulationRunScope.bindFleet("SHEN_TIE")){
            assertTrue(data.current(byState.get("FAULT"),now.plusSeconds(86400)).isPresent());
            assertEquals(2,store.findAll("shift-handover",Map.class).size());
        }
    }

    @Test void legacySimulationNamespacesRemainSeparateFromAFieldPoint(){
        Instant now=Instant.parse("2026-12-30T04:00:00Z");
        var sim=MeasurementPoint.create("SIM-A-P","SIM-A","SIM-A-C","模拟反馈","feedback","状态","OPC-UA","SIM.OPC.Tag",60,0d,1d,true,now);
        var mq=MeasurementPoint.create("MQ-SIM-B-P","MQ-SIM-B","MQ-SIM-B-C","模拟反馈","feedback","状态","MQTT","example.tag",60,0d,1d,true,now);
        var field=MeasurementPoint.create("CAT-A-P","CAT-A","CAT-A-C","现场反馈","feedback","状态","OPC-UA","PLC.Tag",60,0d,1d,true,now);
        assertTrue(FleetSyntheticData.simulatedPoint(sim));
        assertTrue(FleetSyntheticData.simulatedPoint(mq));
        assertFalse(FleetSyntheticData.simulatedPoint(field));
    }

    private void seed(OpenGaussJsonStore store,Instant now,String code,boolean physical){
        store.save("asset",code,Asset.create(code,code,"模拟设备","测试区",null,"模拟组",now));
        String point=code+"-TEMP";
        store.save("measurement-point",point,MeasurementPoint.create(point,code,code+"-PART","电机温度","temperature","℃",
                physical?"OPC-UA":"未映射",physical?"PLC-1":"待确认（未接入）",60,0d,125d,physical,now));
    }
}
