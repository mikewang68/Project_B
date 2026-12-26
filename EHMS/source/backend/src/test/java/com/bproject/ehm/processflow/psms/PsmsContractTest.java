package com.bproject.ehm.processflow.psms;

import com.bproject.iam.context.*;
import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.alarm.domain.model.*;
import com.bproject.ehm.caseflow.domain.model.*;
import com.bproject.ehm.maintenance.domain.model.*;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.*;
import com.bproject.ehm.processflow.application.ProcessCheck;
import com.bproject.ehm.processflow.ports.ProcessCheckRepository;
import com.bproject.ehm.processflow.ports.ProcessPeerPorts.*;
import com.bproject.ehm.shared.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.*;
import java.math.BigDecimal;
import static com.bproject.ehm.processflow.psms.PsmsContract.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PsmsContractTest {
    final String device="CRANE-01",area="UNASSIGNED",task="TASK-02",fault="AL-02",order="WO-02",root="/api/ehm/v1/psms/";
    final Instant now=Instant.now().minusSeconds(5);
    final ObjectMapper json=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    final MockEnvironment env=new MockEnvironment().withProperty("ehm.psms.project","SIM_EHM").withProperty("ehm.psms.region",area);
    final LocalUser admin=new LocalUser("operator","test","test","SUPER_ADMIN","");
    TransactionTemplate tx;
    OpenGaussJsonStore db;
    PsmsAvailability av;
    PsmsExchange ex;
    PsmsDelivery delivery;
    MockMvc mvc;
    AutoCloseable context;
    @BeforeEach void init(){
        context=ProjectContext.bind("SIM_EHM");
        env.setActiveProfiles("simulation-local");
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE aggregate_store (project_id VARCHAR(64),region_id VARCHAR(64),subsystem_code VARCHAR(64),
                aggregate_type VARCHAR(64),aggregate_id VARCHAR(192),payload TEXT,updated_at TIMESTAMP WITH TIME ZONE,
                PRIMARY KEY(project_id,region_id,subsystem_code,aggregate_type,aggregate_id))
                """);
        db=new OpenGaussJsonStore(jdbc,json,"PUBLIC","aggregate_store",false);
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        db.save("asset",device,Asset.create(device,"测试门吊","门吊","钢材",null,null,now));
        av=new PsmsAvailability(db,env);ex=new PsmsExchange(db,av,env);delivery=new PsmsDelivery(db,env,json);
        mvc=MockMvcBuilders.standaloneSetup(new PsmsController(env,ex,av,delivery,json))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }
    @AfterEach void close()throws Exception{context.close();}
    void fact(String field,boolean value,int age,int validity){
        env.setProperty("ehm.psms.sources."+field,"TEST-SOURCE");
        var f=new Fact<>(value,Quality.GOOD,"TEST-SOURCE",now.minusSeconds(age),now.plusSeconds(validity),"OBS-"+field,false);
        tx.executeWithoutResult(t->av.observe(new PsmsAvailability.Observation(device,null,field,f)));
    }
    Availability read(){return av.read(area,device,null,now);}
    WorkOrder order(){
        return WorkOrder.create(order,device,"门吊","检查","P2","test",fault,"检查","当班","test",now.minusSeconds(100));
    }
    @Test void missingIdleOccupiedExpiredAndMaintenance()throws Exception{
        db.save("health-assessment",device,Map.of("score",100));
        assertNull(read().fault());assertNull(read().occupied());
        var wire=json.copy().setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                .valueToTree(read());
        assertTrue(wire.path("occupied").isNull()&&wire.at("/signals/online/value").isNull());
        fact("online",true,5,40);fact("fault",false,3,60);fact("maintenance",false,2,50);fact("occupied",false,2,30);
        assertEquals("VALID",read().quality());assertFalse(read().occupied());
        assertEquals(now.minusSeconds(5),read().collectedAt());assertEquals(now.plusSeconds(30),read().validUntil());
        var stale=av.read(area,device,null,now.plusSeconds(30));
        assertNull(stale.occupied());assertTrue(stale.online());assertEquals("STALE",stale.quality());
        fact("occupied",true,1,60);assertTrue(read().occupied());
        fact("occupied",false,0,60);
        db.save("work-order",order,order().transitionTo(WorkOrderStatus.APPROVED,"test","批准",now));
        assertTrue(read().maintenance());assertEquals("RESTRICTED",read().quality());
        assertEquals(List.of(order),read().restrictiveOrders());
        mvc.perform(get(root+"availability").param("areaCode",area).param("assetCode",device).principal(admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.maintenance").value(true)).andExpect(jsonPath("$.advisoryOnly").value(true));
        fact("occupied",true,0,60);assertNull(read().occupied());
    }
    @Test void deniesUnknownScopeAndMissingAssets()throws Exception{
        String path=root+"availability?areaCode=UNASSIGNED&assetCode="+device;
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path.replace(area,"OTHER")).principal(admin)).andExpect(status().isForbidden());
        mvc.perform(get(path).principal(admin).header("X-Project-Id","OTHER")).andExpect(status().isForbidden());
        mvc.perform(get(path.replace(device,"NONE")).principal(admin)).andExpect(status().isNotFound());
        mvc.perform(get(path+"&componentCode=OTHER").principal(admin)).andExpect(status().isNotFound());
        mvc.perform(post(root+"performance").principal(admin).contentType("application/json").content("{\"permit\":true}"))
                .andExpect(status().isBadRequest());
        assertNull(EhmFeatureRoutes.resolve("POST",root+"availability"));
    }

    @Test void internalSourceRequiresExplicitMapping()throws Exception{
        var body=json.writeValueAsString(new Reading(area,device,null,"online",true,"TEST-SOURCE",now,
                now.plusSeconds(60),"OBS-001",Quality.GOOD,false));
        mvc.perform(post(root+"observations").principal(admin).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        env.setProperty("ehm.psms.publishers.online","operator");
        env.setProperty("ehm.psms.sources.online","TEST-SOURCE");
        tx.executeWithoutResult(t->{
            try{mvc.perform(post(root+"observations").principal(admin).contentType("application/json").content(body))
                    .andExpect(status().isNoContent());}catch(Exception e){throw new AssertionError(e);}
        });
        assertTrue(read().online());assertNull(read().fault());
    }
    @Test void centralScopeRequiresNamedServiceAndExactNativePermission()throws Exception{
        var tuples=List.of(new ScopeTriple("SIM_EHM",area,"EHMS"));
        var f=ScopeSql.build(ScopeSql.Mode.SCOPED,tuples);
        var c=new UserContext(2,"subject","test","subject","test","L4_OPERATOR",true,"EHMS","SIM_EHM",area,"EHMS",
                ScopeSql.Mode.SCOPED,tuples,tuples,Set.of(),Set.of("EHMS:realtime"),Map.of("EHMS:realtime",Set.of("VIEW")),
                Set.of(),"1",f.my_info(),f.my_project_zone_info(),f.my_info_template(),f.my_project_zone_info_template(),f.scope_params());
        var a=new EhmSsoSessions.Actor("subject","test","USER","test",true,Set.of("SIM_EHM"),
                Set.of("ehealth:psms:availability:view"),false,c);
        String path=root+"availability?areaCode="+area+"&assetCode="+device;
        try(var bound=EhmCentralScope.bind(c)){
            mvc.perform(get(path).principal(a)).andExpect(status().isForbidden());
            env.setProperty("ehm.psms.subject","subject");
            mvc.perform(get(path).principal(a)).andExpect(status().isOk());
            assertTrue(EhmBusinessPermissions.permits(a,"GET",root+"availability"));
            assertFalse(EhmBusinessPermissions.permits(a,"POST",root+"performance"));
            assertFalse(EhmBusinessPermissions.permits(a,"GET",root+"recheck"));
            mvc.perform(get(path.replace(area,"OTHER")).principal(a)).andExpect(status().isForbidden());
        }
    }
    Performance actual(){
        return new Performance(area,"PERF-02",task,ProcessCheck.Node.EQUIPMENT_STATE_RECORD,device,null,
                now.minusSeconds(800),now.minusSeconds(500),new BigDecimal("12.50"),"t","EVD-02");
    }
    @Test void inboundReviewAndCollision()throws Exception{
        String body=json.writeValueAsString(actual());
        var right=tx.execute(t->{
            try{return mvc.perform(post(root+"performance").principal(admin).contentType("application/json").content(body))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();}
            catch(Exception e){throw new AssertionError(e);}
        });
        var repeat=tx.execute(t->ex.performance(actual(),"test"));
        assertEquals(json.readTree(right).get("receiptId").asText(),repeat.receiptId());
        tx.executeWithoutResult(t->{
            var p=actual();
            var conflict=new Performance(area,p.eventId(),task,p.node(),device,null,p.startedAt(),p.endedAt(),BigDecimal.ONE,"t","EVD-02");
            assertThrows(PsmsExchange.Collision.class,()->ex.performance(conflict,"test"));
        });
        assertEquals(1,db.count("psms-conflict"));assertEquals(1,db.count("psms-actual"));
        String check="STEEL:"+"a".repeat(64)+":CHECK-02";
        var result=new ProcessCheck.Result(check,"SIM_EHM",area,"CHECK-02",ProcessCheck.Line.STEEL,actual().node(),
                task,device,null,ProcessCheck.Status.PENDING_REVIEW,List.of(ProcessCheck.Reason.NO_ENABLED_POINTS),
                List.of(),null,null,null,now,"test",true);
        db.save("process-check-result",check,new ProcessCheckRepository.Stored("test",result,1));
        var review=new Review(area,"REV-02","PERF-02",check);
        var msg=tx.execute(t->ex.review(review,"test"));
        assertEquals("PENDING_REVIEW",msg.conclusion());assertNull(msg.validUntil());
        assertEquals(repeat.receiptId(),msg.receiptId());assertEquals(msg,tx.execute(t->ex.review(review,"test")));
    }
    MaintenanceCase fixture(){
        Instant at=now.minusSeconds(600);
        db.save("alarm",fault,new Alarm(fault,device,"门吊","电机","L2","warn","待查",AlarmStatus.INVESTIGATING,
                "待核","测试",at,null,null,"test",List.of(),null));
        var c=MaintenanceCase.open(fault,device,"门吊","电机","L2","异常",
                List.of(new EvidenceItem("POINT","温度","超过约定值","PT-02",at)),at)
                .diagnose("确认故障","轴承","人工","PT-02","test",at).linkWorkOrder(order,at)
                .appendEvidence(new EvidenceItem("RETEST_PLAN","复测","PT-02",order,at),at);
        db.save("maintenance-case",fault,c);
        db.save("work-order",order,order());
        return c;
    }
    @Test void sameFaultTwiceRetriedSingleReceiverAndScopedRecovery(){
        var c=fixture();
        var cmd=new Fault(area,fault,"PERF-02");
        tx.executeWithoutResult(t->ex.performance(actual(),"test"));
        var event=tx.execute(t->ex.registerFault(cmd,"test"));
        for(int i=0;i<2;i++)assertEquals(event,tx.execute(t->ex.registerFault(cmd,"test")));
        assertEquals(1,db.count("psms-outbox"));
        assertTrue(read().fault());assertEquals("RESTRICTED",read().quality());
        assertEquals("DISABLED",tx.execute(t->delivery.send(event.eventId())).result());
        var receiver=new HashSet<String>();
        var fake=new PsmsDelivery(db,env,json){
            int n=0;
            @Override String post(Message message)throws java.io.IOException{
                receiver.add(message.source()+":"+message.eventId());
                if(++n==1)throw new java.net.http.HttpTimeoutException("test");
                return n==2?"NO_ACK":"RECEIVED";
            }
        };
        env.setProperty("ehm.psms.push","true");
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->tx.execute(t->fake.send(event.eventId())));
        env.setActiveProfiles("contract-test");
        for(String expected:List.of("TIMEOUT","NO_ACK","RECEIVED","RECEIVED"))
            assertEquals(expected,tx.execute(t->fake.send(event.eventId())).result());
        assertEquals(1,receiver.size());assertEquals(3,db.count("psms-attempt"));
        assertEquals(ex.recheck(task,null),ex.recheck(null,fault));
        assertEquals("UNKNOWN",ex.recheck(task,null).get(0).quality());
        assertEquals(WorkOrderStatus.SUBMITTED,db.find("work-order",order,WorkOrder.class).orElseThrow().status());
        var w=order();
        for(var status:List.of(WorkOrderStatus.APPROVED,WorkOrderStatus.IN_PROGRESS,WorkOrderStatus.WAITING_VERIFY,WorkOrderStatus.CLOSED))
            w=w.transitionTo(status,"test","核查",now);
        db.save("work-order",order,w);
        var repaired=c.recordExecution("检查","更换","已隔离","轴承","test",now.minusSeconds(90))
                .recordRetest("PT-02",85d,40d,"℃","低于限值",true,"test",now.minusSeconds(80));
        closeCase(repaired);
        assertEquals("UNKNOWN",ex.recheck(task,null).get(0).quality());
        env.setProperty("ehm.psms.retest-seconds","60");
        assertEquals("STALE",ex.recheck(task,null).get(0).quality());
        closeCase(repaired.recordRetest("PT-02",40d,38d,"℃","低于限值",true,"test",now.minusSeconds(2)));
        var current=ex.recheck(task,null).get(0);
        assertEquals("VALID",current.quality());assertEquals(2,current.retests().size());
        assertEquals(order,current.workOrderNo());assertEquals(event,current.faultNotice());assertTrue(current.advisoryOnly());
    }
    private void closeCase(MaintenanceCase c){
        db.save("maintenance-case",fault,c.appendEvidence(new EvidenceItem("RECOVERY_DECISION","AVAILABLE",
                "已复核",order,now),now).close("test","复测完成",now));
    }
    @Test void unmatchedDoesNotGuessTask(){
        fixture();
        var event=tx.execute(t->ex.registerFault(new Fault(area,fault,null),"test"));
        assertEquals("UNMATCHED",event.matching());assertNull(event.taskId());
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->ex.recheck(task,null));
    }
}
