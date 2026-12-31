package com.mt.wms.sys;

import java.math.BigDecimal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import jakarta.annotation.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.slf4j.LoggerFactory;

@Component
public class SysEvents {
    private final SysClient client;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor();

    public SysEvents(SysClient client,JdbcClient db,ObjectMapper json){
        this.client=client;this.db=db;this.json=json;
    }
    @PostConstruct void start(){
        if(client.enabled())worker.scheduleWithFixedDelay(this::drain,1,1,TimeUnit.SECONDS);
    }
    @PreDestroy void stop(){worker.shutdownNow();}

    public void posting(boolean inbound,long row,long order,Long location,BigDecimal qty){
        if(!client.enabled())return;
        String code=db.sql(inbound?"SELECT order_code FROM stockin_order WHERE id=?":
                "SELECT order_code FROM stockout_order WHERE id=?").param(order).query(String.class).single();
        String task=inbound?db.sql("SELECT task_id FROM wms_psms_task WHERE wms_order_id=?")
                .param(order).query(String.class).optional().orElse(null):null;
        record(inbound?"STOCK_IN_POST":"STOCK_OUT_POST",row,task,
                inbound?"STOCKIN_ORDER":"STOCKOUT_ORDER",code,location,qty);
    }
    // Called inside the business transaction. A rollback removes its outbox row too.
    public void record(String action,long row,String task,String type,String code,Long location,BigDecimal quantity){
        if(!client.enabled())return;
        if(!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("SYS event requires a transaction");
        var e=json.createObjectNode();
        String id="WMS-"+action+"-"+row;
        String trace=task==null?"WMS-"+type+"-"+code:task;
        e.put("clientEventId",id).put("taskId",trace.matches("[A-Za-z0-9_.:-]{1,128}")?trace:id)
          .put("eventTime",OffsetDateTime.now(ZoneOffset.ofHours(8)).truncatedTo(ChronoUnit.MILLIS).toString())
          .put("projectId","PROJECT_B").put("regionId","SHEN_TIE").put("subsystemCode","WMS")
          .put("actionType","BIZ_STEP").put("actionCode",action).put("sourceKind","BIZ_BACKEND")
          .put("objectType",type).put("objectId",code).put("statusCode","SUCCESS");
        String name=switch(action){
            case "TASK_ACCEPT"->"仓储接单";
            case "STOCK_IN_POST"->"入库过账";
            case "STOCK_OUT_POST"->"出库过账";
            case "LOCATION_ADJUST"->"移库";
            case "INVENTORY_ADJUST"->"盘点过账";
            default->action;
        };
        e.put("outcomeSummary",name+"完成 · "+code);
        if(location!=null)e.put("locationCode",db.sql("SELECT code FROM wms_location WHERE id=?")
                .param(location).query(String.class).single());
        var params=e.putObject("params").put("orderNo",code).put("rowId",row);
        if(quantity!=null)params.put("quantity",quantity);
        db.sql("INSERT INTO wms_sys_event_outbox(event_id,payload) VALUES(?,?)").params(id,e.toString()).update();
    }
    String layout(SteelLayout.Plan p,long warehouse,com.bproject.iam.context.UserContext actor,String reason){
        if(!client.enabled()||!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("SYS layout audit unavailable");
        String id="WMS-SPAN-APPLY-"+warehouse+"-"+p.newRevision.substring(0,32);
        var e=json.createObjectNode();
        e.put("clientEventId",id).put("taskId",id).put("stepSeq",1)
          .put("eventTime",OffsetDateTime.now(ZoneOffset.ofHours(8)).truncatedTo(ChronoUnit.MILLIS).toString())
          .put("projectId","PROJECT_B").put("regionId","SHEN_TIE").put("subsystemCode","WMS")
          .put("actionType","BIZ_STEP").put("actionCode","STEEL_SPAN_CONFIG_APPLY")
          .put("objectType","LOCATION_LAYOUT").put("objectId","REBAR-BAY-LAYOUT")
          .put("actorUserId",actor.userId()).put("username",actor.username())
          .put("roleCode",actor.roles().stream().sorted().findFirst().orElse(actor.adminLevel()))
          .put("sourceKind","BIZ_BACKEND").put("statusCode","SUCCESS")
          .put("outcomeSummary","钢材布局 "+p.fromSpanCount+" 跨 "+p.fromStorageCount+" 位 → "+p.spanCount+" 跨 × "+p.slotsPerSpan+" 位");
        var params=e.putObject("params").put("warehouseId",warehouse).put("reason",reason)
          .put("fromSpanCount",p.fromSpanCount).put("fromStorageCount",p.fromStorageCount)
          .put("toSpanCount",p.spanCount).put("toSlotsPerSpan",p.slotsPerSpan)
          .put("createdCount",p.createdLocations.size()).put("disabledCount",p.disabledLocations.size())
          .put("reactivatedCount",p.reactivatedLocations.size()).put("revision",p.newRevision);
        if(p.fromSpanCount>0 && p.fromStorageCount%p.fromSpanCount==0)
            params.put("fromSlotsPerSpan",p.fromStorageCount/p.fromSpanCount);
        db.sql("INSERT INTO wms_sys_event_outbox(event_id,payload) VALUES(?,?)").params(id,e.toString()).update();
        return id;
    }
    // Compare-and-set lease works across replicas. A crashed worker releases its lease by timeout.
    void drain(){
        try{
            var ids=db.sql("""
                SELECT event_id FROM wms_sys_event_outbox
                WHERE state='PENDING' AND due_at<=CURRENT_TIMESTAMP ORDER BY created_at LIMIT 25
                """).query(String.class).list();
            for(String id:ids){
                if(Thread.currentThread().isInterrupted())break;
                db.sql("""
                    UPDATE wms_sys_event_outbox SET attempts=attempts+1,due_at=CURRENT_TIMESTAMP+interval '30 seconds'
                    WHERE event_id=? AND state='PENDING' AND due_at<=CURRENT_TIMESTAMP RETURNING payload,attempts
                    """).param(id).query((rs,i)->new Claim(rs.getString(1),rs.getInt(2)))
                    .optional().ifPresent(c->deliver(id,c));
            }
        }catch(Exception ex){
            LoggerFactory.getLogger(SysEvents.class).warn("SYS event queue unavailable ({})",ex.getClass().getSimpleName());
        }
    }
    private record Claim(String payload,int attempt){}
    private void deliver(String id,Claim c){
        try{
            if(client.send(c.payload())){
                db.sql("UPDATE wms_sys_event_outbox SET state='SENT',delivered_at=CURRENT_TIMESTAMP WHERE event_id=?")
                        .param(id).update();
                return;
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();return;}
        catch(Exception ignored){ /* Never log request headers, body or upstream error text. */ }
        int delay=Math.min(300,1<<Math.min(9,c.attempt()));
        db.sql("""
            UPDATE wms_sys_event_outbox SET due_at=CURRENT_TIMESTAMP + (? * interval '1 second')
            WHERE event_id=? AND state='PENDING' AND attempts=?
            """).params(delay,id,c.attempt()).update();
    }
}
