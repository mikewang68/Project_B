package com.mt.wms.stockin;

import com.mt.wms.auth.*;
import com.mt.wms.common.api.ApiResponse;
import com.mt.wms.common.web.RequestIdFilter;
import jakarta.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/stockin/{orderId}")
@PreAuthorize("hasAuthority('stockin:read')")
class PsmsBundleController {
    private final JdbcClient db;
    private final PsmsInboundSettings cfg;
    private final StockinService stockin;
    PsmsBundleController(JdbcClient db,PsmsInboundSettings cfg,StockinService stockin){
        this.db=db;
        this.cfg=cfg;
        this.stockin=stockin;
    }

    private boolean linked(long id,WmsPrincipal user,HttpSession session){
        if(!cfg.steel01())return false;
        stockin.detail(id,user,session);
        return db.sql("SELECT count(*) FROM wms_psms_task t JOIN psms01_claim c ON c.task_key=t.id "+
            "WHERE t.wms_order_id=? AND t.company_id=? AND t.project_id=? AND t.region_id=?")
            .params(id,user.companyId(),cfg.projectId(),cfg.regionId()).query(Integer.class).single()==1;
    }

    @GetMapping("/bundle-mode")
    ApiResponse<Boolean> mode(@PathVariable long orderId,@AuthenticationPrincipal WmsPrincipal user,
                             HttpSession session,HttpServletRequest req){
        return ApiResponse.ok(linked(orderId,user,session),req.getAttribute(RequestIdFilter.ATTRIBUTE).toString());
    }

    record Reconciliation(String taskId,String reservationId,boolean writable,boolean callbackEnabled,
                          int received,int labels,java.math.BigDecimal weightKg,int events,int delivered,
                          int attempts,int blocked,boolean matched,boolean complete){}

    @GetMapping("/reconciliation")
    ApiResponse<Reconciliation> reconciliation(@PathVariable long orderId,@AuthenticationPrincipal WmsPrincipal user,
                                               HttpSession session,HttpServletRequest req){
        if(!linked(orderId,user,session))throw PsmsInboundException.conflict("非当前专项入库单");
        var result=db.sql("""
            WITH target AS (
              SELECT t.id,t.task_id,t.status,t.last_sequence,t.wms_order_id,r.reservation_id,r.location_id,
                     r.inbound_line_id,r.weight_kg,r.state,r.quantity,l.received_qty,l.planned_qty
              FROM wms_psms_task t JOIN psms01_claim c ON c.task_key=t.id
              JOIN wms_psms_reservation r ON r.id=c.reservation_key
              JOIN stockin_order_line l ON l.id=r.inbound_line_id AND l.order_id=t.wms_order_id
              WHERE t.wms_order_id=? AND t.company_id=? AND t.project_id=? AND t.region_id=?
            ), evidence AS (
              SELECT count(DISTINCT b.serial_id) AS labels,coalesce(sum(b.weight_kg),0) AS kg,
                     count(DISTINCT s.operation_code) AS ops,
                     count(CASE WHEN e.sequence=2 THEN 1 END) AS first_qty,
                     count(CASE WHEN e.sequence=3 THEN 1 END) AS second_qty,
                     count(CASE WHEN i.weight_kg=b.weight_kg AND i.balance_id=s.balance_id
                        AND EXISTS (SELECT 1 FROM inv_transaction v WHERE v.operation_code=s.operation_code
                            AND v.company_id=s.company_id AND v.warehouse_id=s.warehouse_id AND v.owner_id=s.owner_id
                            AND v.balance_id=s.balance_id AND v.location_id=s.location_id AND v.good_id=s.good_id
                            AND v.quantity_change=s.quantity AND v.quantity_after-v.quantity_before=s.quantity)
                        AND EXISTS (SELECT 1 FROM inv_operation_line ol WHERE ol.operation_id=o.id
                            AND ol.balance_id=s.balance_id AND ol.destination_location_id=s.location_id
                            AND ol.actual_qty=s.quantity AND ol.good_id=s.good_id AND ol.batch_code=s.batch_code)
                        AND i.serial_code=lb.label_code AND s.location_id=t.location_id
                        AND m.to_location_id=t.location_id AND o.operation_code=s.operation_code
                        AND (CAST(e.payload AS jsonb)->>'receiptOperationCode')=s.operation_code
                        AND s.quantity=CASE e.sequence WHEN 2 THEN 5 WHEN 3 THEN 7 END THEN 1 END) AS verified
              FROM target t JOIN stockin_receipt s ON s.order_id=t.wms_order_id AND s.order_line_id=t.inbound_line_id
              JOIN psms01_bundle b ON b.receipt_id=s.id JOIN inv_serial i ON i.id=b.serial_id
              JOIN wms_psms_outbox e ON e.id=b.event_key AND e.task_id=t.id
              LEFT JOIN inv_serial_label lb ON lb.serial_id=i.id AND lb.revoked_at IS NULL
              LEFT JOIN inv_serial_movement m ON m.serial_id=i.id AND m.stockin_receipt_id=s.id AND m.movement_kind='RECEIVE'
              LEFT JOIN inv_operation o ON o.id=m.operation_id
            ), queue AS (
              SELECT count(*) AS events,coalesce(sum(e.attempts),0) AS attempts,
                     count(CASE WHEN e.state='DELIVERED' THEN 1 END) AS delivered,
                     count(CASE WHEN e.state='BLOCKED' THEN 1 END) AS blocked,
                     count(CASE WHEN (CAST(e.payload AS jsonb)->>'eventId')=e.event_id
                       AND (CAST(e.payload AS jsonb)->>'taskId')=t.task_id
                       AND (CAST(e.payload AS jsonb)->>'sequence')=CAST(e.sequence AS text)
                       AND (CAST(e.payload AS jsonb)->>'eventType')=CASE e.sequence WHEN 1 THEN 'WAREHOUSE_CONFIRMED'
                         WHEN 2 THEN 'PARTIALLY_RECEIVED' WHEN 3 THEN 'FULLY_RECEIVED' END THEN 1 END) AS valid_events
              FROM target t JOIN wms_psms_outbox e ON e.task_id=t.id
            )
            SELECT t.task_id,t.reservation_id,t.received_qty,b.labels,b.kg,q.events,q.delivered,q.attempts,q.blocked,
                (t.state='BOUND' AND t.quantity=12 AND t.planned_qty=12 AND t.weight_kg=24120
                 AND t.received_qty=b.labels AND b.labels=b.verified AND q.events=t.last_sequence
                 AND q.events=q.valid_events AND b.ops=q.events-1
                 AND ((q.events=1 AND b.labels=0 AND t.status='WAREHOUSE_CONFIRMED')
                   OR (q.events=2 AND b.first_qty=5 AND b.labels=5 AND b.kg<t.weight_kg AND t.status='PARTIALLY_RECEIVED')
                   OR (q.events=3 AND b.first_qty=5 AND b.second_qty=7 AND b.kg=t.weight_kg AND t.status='FULLY_RECEIVED')))
            FROM target t CROSS JOIN evidence b CROSS JOIN queue q
            """).params(orderId,user.companyId(),cfg.projectId(),cfg.regionId()).query((r,i)->{
                boolean matched=r.getBoolean(10);
                return new Reconciliation(r.getString(1),r.getString(2),!cfg.preflightOnly(),
                    cfg.canSendCallbacks() && r.getString(1).equals(cfg.callbackTask()),r.getInt(3),r.getInt(4),
                    r.getBigDecimal(5),r.getInt(6),r.getInt(7),r.getInt(8),r.getInt(9),matched,matched && r.getInt(7)==3);
            }).single();
        return ApiResponse.ok(result,req.getAttribute(RequestIdFilter.ATTRIBUTE).toString());
    }

    static String cell(String s){
        if(s==null)return "";
        if(s.stripLeading().matches("(?s)^[=+@-].*"))s="'"+s;
        return "\""+s.replace("\"","\"\"")+"\"";
    }

    @GetMapping("/bundles.csv")
    ResponseEntity<byte[]> export(@PathVariable long orderId,@AuthenticationPrincipal WmsPrincipal user,HttpSession session){
        if(!linked(orderId,user,session))return ResponseEntity.notFound().build();
        String sql="""
            SELECT t.plan_id,t.work_order_id,t.task_id,t.version,h.line_id,h.good_code,h.batch_code,
                   r.reservation_id,t.wms_order_code,l.code,r.inbound_line_id,NULL AS assignment_version,
                   e.sequence,e.event_id,s.operation_code,s.created_at,s.quantity,i.serial_code,b.weight_kg,
                   b.evidence,r.weight_kg,r.state,sl.received_qty,sl.planned_qty-sl.received_qty,
                   CASE WHEN sl.received_qty=sl.planned_qty THEN '收齐不再占位' ELSE '仍占位' END,
                   t.status,e.state,e.attempts
            FROM psms01_bundle b JOIN inv_serial i ON i.id=b.serial_id
            JOIN stockin_receipt s ON s.id=b.receipt_id
            JOIN stockin_order_line sl ON sl.id=s.order_line_id
            JOIN wms_location l ON l.id=s.location_id
            JOIN wms_psms_outbox e ON e.id=b.event_key
            JOIN wms_psms_task t ON t.id=e.task_id AND t.wms_order_id=s.order_id
            JOIN wms_psms_task_line h ON h.task_id=t.id AND h.order_line_id=sl.id
            JOIN psms01_claim c ON c.task_key=t.id
            JOIN wms_psms_reservation r ON r.id=c.reservation_key AND r.inbound_line_id=sl.id
            WHERE t.wms_order_id=? AND t.company_id=? AND t.project_id=? AND t.region_id=?
            ORDER BY t.id,e.sequence,i.id
            """;

        var rows=new ArrayList<String>();
        rows.add("\ufeff计划号,工单号,派发号,任务版本,行号,物料,批次,预留号,仓储单号,实际货位,绑定入库行ID,实际分配版本,事件序号,收货事件号,收货操作号,收货时间,本次收货捆数,唯一标签,逐捆实重kg,称重凭据,整单预留重量kg,预留状态,截至导出累计捆数,未收捆数,占位依据,任务状态,投递状态,投递尝试次数");
        rows.addAll(db.sql(sql).params(orderId,user.companyId(),cfg.projectId(),cfg.regionId()).query((rs,n)->{
            var fields=new StringJoiner(",");
            for(int i=1;i<=rs.getMetaData().getColumnCount();i++)fields.add(cell(rs.getString(i)));
            return fields.toString();
        }).list());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .header("Content-Disposition","attachment; filename=wms-01-"+orderId+".csv")
            .header("Content-Type","text/csv;charset=UTF-8")
            .body(String.join("\r\n",rows).getBytes(StandardCharsets.UTF_8));
    }
}
