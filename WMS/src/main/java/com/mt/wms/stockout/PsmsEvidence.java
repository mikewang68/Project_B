package com.mt.wms.stockout;

import static com.mt.wms.stockout.PsmsExchangeController.*;
import static com.mt.wms.stockout.PsmsExchangeService.*;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** EX05/08/11: query the original receipts / shipment ledger. No synthetic completion events. */
@Service
class PsmsEvidence {
    private final PsmsExchangeService service;
    private final JdbcClient db;
    private final com.mt.wms.stockin.PsmsInboundSettings cfg;
    PsmsEvidence(PsmsExchangeService service,JdbcClient db,com.mt.wms.stockin.PsmsInboundSettings cfg){this.cfg=cfg;this.service=service;this.db=db;}
    record Entry(long transactionId,String operationCode,String lineId,String locationCode,
                 BigDecimal quantity,OffsetDateTime occurredAt,String sourceCode,String ticketNo){}
    record Task(long id,String taskId,String workOrderId,String planId,String status,Long wmsOrderId,String wmsOrderCode){}
    record Progress(String lineId,String goodCode,String batchCode,String unit,BigDecimal plannedQty,
                    BigDecimal actualQty,BigDecimal remainingQty){}
    record Issue(String workOrderId,String planId,String lineId,String locationCode,BigDecimal frozenQty,
                 Long countId,BigDecimal differenceQty,String countState){}
    record State(String state,BigDecimal shippedQty,BigDecimal pickedQty){}
    record Reading(String locationCode,String warning,BigDecimal levelM,BigDecimal measuredKg,OffsetDateTime updatedAt){}
    @Transactional
    Object lookup(String kind,String ref){
        if(!ref.matches(ID))throw error(400,"PSMS_INVALID_REQUEST","原单号格式不符");
        if(kind.equals("RESERVATION")){
            var r=service.recheck(ref,false);
            var s=service.scope(false);
            var d=service.dispatchRow(s,kind,ref);
            if(d.isPresent())return outbound(s,d.get());
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("reservation",r);
            if(r.line().purpose().equals("IN")){
                var ids=db.sql("""
                    SELECT DISTINCT t.task_id FROM wms_psms_task t JOIN wms_psms_task_line l ON l.task_id=t.id
                    WHERE t.company_id=? AND t.warehouse_id=? AND t.owner_id=? AND t.project_id=? AND t.region_id=?
                    AND t.work_order_id=? AND t.plan_id=? AND l.line_id=? AND l.good_code=? AND l.batch_code=?
                    """).params(s.c(),s.w(),s.o(),cfg.projectId(),cfg.regionId(),r.line().workOrderId(),
                        r.line().planId(),r.line().lineId(),r.line().goodCode(),r.line().batchCode()).query(String.class).list();
                result.put("inbound",ids.stream().map(id->inbound(s,"TASK",id)).toList());
            }
            if(r.line().unit().equals("t"))powder(s,r.locationCode(),r.line(),result);
            return result;
        }
        var s=service.scope(false);
        if(kind.equals("TASK"))return inbound(s,kind,ref);
        var d=service.dispatchRow(s,kind,ref);
        if(d.isPresent())return outbound(s,d.get());
        if(kind.equals("ORDER"))return inbound(s,kind,ref);
        throw missing();
    }
    private Map<String,Object> inbound(Scope s,String kind,String ref){
        var t=db.sql("""
            SELECT id,task_id,work_order_id,plan_id,status,wms_order_id,wms_order_code FROM wms_psms_task
            WHERE company_id=? AND (warehouse_id=? OR warehouse_id IS NULL) AND owner_id=? AND project_id=? AND region_id=?
            AND
            """+(kind.equals("TASK")?"task_id=?":"wms_order_code=?")).params(s.c(),s.w(),s.o(),cfg.projectId(),cfg.regionId(),ref)
                .query(Task.class).optional().orElseThrow(PsmsExchangeService::missing);
        var lines=db.sql("""
            SELECT l.line_id,l.good_code,l.batch_code,l.unit,l.planned_qty,coalesce(s.received_qty,0) AS actual_qty,
              l.planned_qty-coalesce(s.received_qty,0) AS remaining_qty FROM wms_psms_task_line l
              LEFT JOIN stockin_order_line s ON s.id=l.order_line_id WHERE l.task_id=? ORDER BY l.id
            """).param(t.id).query(Progress.class).list();
        var entries=db.sql("""
            SELECT v.id AS transaction_id,r.operation_code,l.line_id,p.code AS location_code,r.quantity,
              v.created_at AS occurred_at,wt.source_code,wt.ticket_no
            FROM wms_psms_task_line l JOIN stockin_receipt r ON r.order_line_id=l.order_line_id
            JOIN wms_location p ON p.id=r.location_id JOIN inv_transaction v ON v.balance_id=r.balance_id
              AND v.operation_code=r.operation_code AND v.transaction_type='STOCK_IN'
            LEFT JOIN inv_operation op ON op.company_id=r.company_id AND op.operation_code=r.operation_code
            LEFT JOIN stock_weighing wt ON wt.operation_id=op.id AND wt.direction='INBOUND' AND wt.line_id=r.order_line_id
            WHERE l.task_id=? AND r.company_id=? AND r.warehouse_id=? AND r.owner_id=? ORDER BY v.id
            """).params(t.id,s.c(),s.w(),s.o()).query(Entry.class).list();
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("task",t);result.put("lines",lines);result.put("entries",entries);
        result.put("review",entries.isEmpty()?"保留原任务，未实收也不得直接覆盖或撤单":"已有实收，保留原单，冲正须双方复核");
        if(lines.size()==1&&lines.get(0).unit.equals("t")&&!entries.isEmpty()){
            var line=lines.get(0);
            var spec=db.sql("SELECT specification FROM wms_good WHERE company_id=? AND owner_id=? AND code=?")
                .params(s.c(),s.o(),line.goodCode).query(String.class).single();
            var l=new Line(cfg.companyCode(),cfg.ownerCode(),cfg.warehouse(),t.workOrderId,
                t.planId,line.lineId,"IN",line.goodCode,Objects.toString(line.batchCode,"-"),spec,
                line.remainingQty.signum()>0?line.remainingQty:line.plannedQty,"t","WMS",null);
            powder(s,entries.get(entries.size()-1).locationCode,l,result);
        }
        return result;
    }
    private void powder(Scope s,String location,Line line,Map<String,Object> result){
        var reading=db.sql("""
            SELECT l.code AS location_code,CASE WHEN t.scenario='NORMAL' AND t.level_m>=b.high_level_m
              THEN 'HIGH' ELSE t.scenario END AS warning,
              CASE WHEN t.scenario NOT IN ('MISSING','STALE') THEN t.level_m END AS level_m,
              CASE WHEN t.scenario NOT IN ('MISSING','STALE') THEN t.measured_kg END AS measured_kg,t.updated_at
            FROM wms_location l JOIN wms_silo b ON b.location_id=l.id JOIN wms_silo_state t ON t.silo_id=l.id
            WHERE l.company_id=? AND l.warehouse_id=? AND l.code=?
            """).params(s.c(),s.w(),location).query(Reading.class).optional();
        reading.ifPresent(r->result.put("silo",r));
        result.put("measurementSource",reading.isPresent()?"SIMULATED_SENSOR":"NO_SENSOR");
        var next=service.find(s,line,service.product(s,line),0).stream()
            .filter(p->p.eligible()&&!p.locationCode().equals(location)).findFirst();
        result.put("nextCandidate",next.map(p->p.locationCode()).orElse("NONE"));
    }
    private Map<String,Object> outbound(Scope s,Dispatch d){
        var x=service.decode(d.requestBody(),Instruction.class);
        var answer=new Accepted(x.instructionId(),x.line().lineId(),d.status(),d.reason(),d.reservationId(),d.orderCode());
        if(d.orderId()==null)return Map.of("acceptance",answer,"actualQty",0,"remainingQty",x.line().quantity(),"entries",List.of());
        var order=db.sql("""
            SELECT x.state,l.shipped_qty,l.picked_qty FROM stockout_order x JOIN stockout_order_line l ON l.order_id=x.id
            WHERE x.id=? AND x.company_id=? AND x.warehouse_id=? AND x.owner_id=?
            """).params(d.orderId(),s.c(),s.w(),s.o()).query(State.class).single();
        var entries=db.sql("""
            SELECT v.id AS transaction_id,e.operation_code,CAST(? AS varchar(64)) AS line_id,p.code AS location_code,
             e.quantity,v.created_at AS occurred_at,wt.source_code,wt.ticket_no
            FROM stockout_event e JOIN stockout_allocation a ON a.id=e.allocation_id JOIN wms_location p ON p.id=e.location_id
            JOIN inv_transaction v ON v.operation_code=e.operation_code AND v.balance_id=a.balance_id AND v.quantity_change<0
            LEFT JOIN inv_operation op ON op.company_id=e.company_id AND op.operation_code=e.operation_code
            LEFT JOIN stock_weighing wt ON wt.operation_id=op.id AND wt.direction='OUTBOUND'
            WHERE e.order_id=? AND e.company_id=? AND e.warehouse_id=? AND e.owner_id=? AND e.event_type='SHIP' ORDER BY v.id
            """).params(x.line().lineId(),d.orderId(),s.c(),s.w(),s.o()).query(Entry.class).list();
        return Map.of("acceptance",answer,"line",x.line(),"state",order.state,"pickedQty",order.pickedQty,
            "actualQty",order.shippedQty,"remainingQty",x.line().quantity().subtract(order.shippedQty),
            "entries",entries,"review",order.shippedQty.signum()>0?"已实发，冲正须双方复核":"已受理，撤销须仓管复核");
    }
    @Transactional(readOnly=true)
    List<Issue> exceptions(){
        var s=service.scope(false);
        return db.sql("""
            SELECT DISTINCT link.work_order_id,link.plan_id,link.line_id,p.code AS location_code,b.frozen_qty,
               n.id AS count_id,n.difference_qty,n.state AS count_state
            FROM (
              SELECT r.work_order_id,r.plan_id,r.line_id,r.balance_id FROM wms_psms_reservation r
              WHERE r.project_id=? AND r.region_id=? AND r.state IN ('HELD','BOUND')
              UNION ALL
              SELECT t.work_order_id,t.plan_id,l.line_id,a.balance_id FROM wms_psms_task t
              JOIN wms_psms_task_line l ON l.task_id=t.id JOIN stockin_receipt a ON a.order_line_id=l.order_line_id
              WHERE t.project_id=? AND t.region_id=?
            ) link JOIN inv_balance b ON b.id=link.balance_id JOIN wms_location p ON p.id=b.location_id
            LEFT JOIN inv_count n ON n.balance_id=b.id AND n.difference_qty<>0 AND n.state<>'REJECTED'
            WHERE b.company_id=? AND b.warehouse_id=? AND b.owner_id=? AND (b.frozen_qty>0 OR n.id IS NOT NULL)
            ORDER BY link.work_order_id,link.line_id
            """).params(cfg.projectId(),cfg.regionId(),cfg.projectId(),cfg.regionId(),s.c(),s.w(),s.o())
            .query(Issue.class).list();
    }
}
