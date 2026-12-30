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
