package com.mt.wms.sys;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.net.*;
import java.math.BigDecimal;
import java.util.*;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class SysIntegrationTest {
    final ObjectMapper json=new ObjectMapper();
    HttpServer server;
    SysClient client;
    volatile int status=200;
    volatile int spans=15;
    final Set<String> ids=Collections.synchronizedSet(new HashSet<>());
    volatile boolean loseReply;
    @BeforeEach void init()throws Exception{
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/v1/sys/",x->{
            int code="fixture".equals(x.getRequestHeaders().getFirst("X-SSO-Service-Token"))?status:403;
            String text="";
            if(x.getRequestMethod().equals("GET")){
                if(!x.getRequestURI().toString().equals("/api/v1/sys/configs/business-params?projectId=PROJECT_B&subsystemCode=WMS"))code=404;
                text="""
                    {"code":0,"data":{"values":{"wms.steel.spanCount":"%d","wms.steel.slotsPerSpan":12,"wms.inventory.alertExpireDays":20,"security.private":"not-for-ui"}}}
                    """.formatted(spans);
            }else{
                var events=json.readTree(x.getRequestBody()).path("events");
                if(!x.getRequestURI().getPath().equals("/api/v1/sys/logs/task-events")||events.size()!=1)code=400;
                boolean added=ids.add(events.path(0).path("clientEventId").asText());
                text=added?"{\"code\":0,\"data\":{\"inserted\":1,\"duplicated\":0}}":
                    "{\"code\":0,\"data\":{\"inserted\":0,\"duplicated\":1}}";
                if(loseReply){loseReply=false;code=503;}
            }
            byte[] bytes=text.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(code,bytes.length);
            x.getResponseBody().write(bytes);x.close();
        });
        server.start();
        client=new SysClient(json,"http://127.0.0.1:"+server.getAddress().getPort(),"fixture");
    }
    @AfterEach void close(){client.stop();server.stop(0);}
    @Test void config()throws Exception{
        status=401;client.refresh();
        assertEquals(new SysClient.Params(13,10,30,"DEFAULT",null),client.params());
        status=200;client.refresh();
        assertEquals(15,client.params().spanCount());
        assertEquals(12,client.params().slotsPerSpan());
        assertEquals(20,client.params().alertExpireDays());
        assertFalse(json.writeValueAsString(client.params()).contains("private"));
        spans=-1;client.refresh();assertEquals("CACHE",client.params().source());
        status=503;client.refresh();assertEquals(15,client.params().spanCount());
        spans=10;status=200;client.refresh();assertEquals(10,client.params().spanCount());
    }
    @Test void duplicate()throws Exception{
        String one="{\"clientEventId\":\"WMS-X-1\"}";
        assertTrue(client.send(one));assertTrue(client.send(one));assertEquals(1,ids.size());
    }

    @Test @EnabledIfEnvironmentVariable(named="WMS_TEST_LAB_PASS",matches=".+")
    void labQueue() throws Exception{
        // One dedicated loopback connection, all writes go to session-only shadow tables.
        var ds=new SingleConnectionDataSource("jdbc:postgresql://127.0.0.1:15481/mt_wms?sslmode=disable",
                "wms_app",System.getenv("WMS_TEST_LAB_PASS"),true);
        try{
            var db=JdbcClient.create(ds);
            var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
            db.sql("CREATE TEMP TABLE wms_sys_event_outbox (LIKE public.wms_sys_event_outbox INCLUDING DEFAULTS)").update();
            db.sql("CREATE TEMP TABLE stockin_order AS SELECT 11 AS id,'RK11' AS order_code").update();
            db.sql("CREATE TEMP TABLE stockout_order AS SELECT 22 AS id,'CK22' AS order_code").update();
            db.sql("CREATE TEMP TABLE wms_psms_task AS SELECT 11 AS wms_order_id,'TL-001' AS task_id").update();
            long loc=db.sql("SELECT min(id) FROM wms_location").query(Long.class).single();
            var queue=new SysEvents(client,db,json);
            tx.executeWithoutResult(t->{queue.posting(true,99,11,loc,BigDecimal.ONE);t.setRollbackOnly();});
            assertEquals(0,db.sql("SELECT count(*) FROM wms_sys_event_outbox").query(Integer.class).single());
            tx.executeWithoutResult(t->{
                queue.record("TASK_ACCEPT",1,"TL-001","STOCKIN_ORDER","RK11",null,null);
                queue.posting(true,2,11,loc,BigDecimal.ONE);
                queue.posting(true,3,11,loc,BigDecimal.TEN);
                queue.posting(false,4,22,loc,BigDecimal.ONE);
                queue.record("INVENTORY_ADJUST",5,null,"COUNT","IC-5",loc,BigDecimal.ONE);
                queue.record("LOCATION_ADJUST",6,null,"MOVE","MV-6",loc,BigDecimal.ONE);
            });
            assertEquals(3,db.sql("SELECT count(*) FROM wms_sys_event_outbox WHERE payload LIKE '%TL-001%'").query(Integer.class).single());
            assertTrue(ids.isEmpty());
            loseReply=true;queue.drain();
            assertEquals(6,ids.size());
            assertEquals(1,db.sql("SELECT count(*) FROM wms_sys_event_outbox WHERE state='PENDING' AND due_at>now()").query(Integer.class).single());
            db.sql("UPDATE wms_sys_event_outbox SET due_at=now() WHERE state='PENDING'").update();
            queue.drain();queue.drain();
            assertEquals(6,ids.size());
            assertEquals(6,db.sql("SELECT count(*) FROM wms_sys_event_outbox WHERE state='SENT'").query(Integer.class).single());
        }finally{ds.destroy();}
    }
}
