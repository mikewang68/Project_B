package com.mt.wms.stockin;

import java.math.BigDecimal;
import org.springframework.jdbc.core.simple.JdbcClient;
import static com.mt.wms.stockin.PsmsInboundException.conflict;

/** Shared by portable and server 01 pilots. Runs in the caller's transaction. */
final class PortableBundles {
    static boolean enabled(){return Boolean.getBoolean("wms.portable.bundles");}

    static void claim(JdbcClient db,long task,PsmsInboundModels.TaskRequest q,
                      PsmsInboundRepository.Scope scope,PsmsInboundSettings settings,long good){
        var line=q.lines().get(0);
        if(!settings.exchange() || q.lines().size()!=1 || !"01".equals(line.lineId()) || !"R16".equals(line.goodCode())
            || line.plannedQty().compareTo(BigDecimal.valueOf(12))!=0)
            throw conflict("01 跨专项仅支持预留后派发单行 01、R16、12 捆");
        var rows=db.sql("""
            SELECT r.id, (r.state='HELD' AND r.expires_at>clock_timestamp() AND r.inbound_line_id IS NULL
                AND r.batch_code=? AND r.good_id=? AND r.quantity=? AND r.weight_kg=24120
                AND w.code=? AND a.code=? AND a.status='ENABLED' AND l.status='ENABLED' AND l.location_kind='STEEL_STORAGE' AND l.code='01-03') AS valid
            FROM wms_psms_reservation r JOIN wms_warehouse w ON w.id=r.warehouse_id AND w.company_id=r.company_id
            JOIN wms_location l ON l.id=r.location_id AND l.warehouse_id=w.id AND l.company_id=w.company_id
            JOIN wms_work_area a ON a.id=l.work_area_id AND a.warehouse_id=w.id
            WHERE r.company_id=? AND r.owner_id=? AND r.project_id=? AND r.region_id=?
                AND r.work_order_id=? AND r.plan_id=? AND r.line_id=? AND r.purpose='IN'
                AND r.state IN ('HELD','BOUND') FOR UPDATE OF r
            """).params(line.batchCode(),good,line.plannedQty(),settings.warehouse(),settings.steel01()?"REBAR-BAY-01":"SP-01",scope.companyId(),scope.ownerId(),
                settings.projectId(),settings.regionId(),q.workOrderId(),q.planId(),line.lineId())
            .query((r,i)->r.getBoolean("valid")?r.getLong("id"):0L).list();
        if(rows.size()!=1 || rows.get(0)==0)throw conflict("未找到唯一有效预留，请核对原单、行、批次、仓位、重量及有效期");
        if(db.sql("SELECT count(*) FROM psms01_claim WHERE reservation_key=?")
                .param(rows.get(0)).query(Integer.class).single()!=0)throw conflict("该预留已有派单，请核对原任务号");
        db.sql("INSERT INTO psms01_claim(task_key,reservation_key) VALUES(?,?)").params(task,rows.get(0)).update();
    }

    static void record(JdbcClient db,long order,String op,StockinModels.ReceiveRequest request){
        if(request.lines().size()!=1)throw conflict("每次只收一行");
        var in=request.lines().get(0);
        var weights=in.bundleWeights();
        if(weights==null || in.serialCodes()==null || weights.size()!=in.serialCodes().size()
                || BigDecimal.valueOf(weights.size()).compareTo(in.quantity())!=0)
            throw conflict("每捆必须提交唯一标签、实重和称重凭据");
        record Link(long receipt,long event,long company,long balance,long reservation,BigDecimal target,int sequence){}
        var links=db.sql("""
            SELECT s.id,e.id,s.company_id,s.balance_id,r.id,r.weight_kg,e.sequence
              FROM stockin_receipt s JOIN wms_psms_task t ON t.wms_order_id=s.order_id
              JOIN psms01_claim c ON c.task_key=t.id
              JOIN wms_psms_reservation r ON r.id=c.reservation_key AND r.inbound_line_id=s.order_line_id
                AND r.state='BOUND' AND r.location_id=s.location_id AND r.good_id=s.good_id AND r.batch_code=s.batch_code
              JOIN wms_psms_outbox e ON e.task_id=t.id AND e.sequence=t.last_sequence
              WHERE s.order_id=? AND s.operation_code=? AND s.order_line_id=?
                AND (CAST(e.payload AS jsonb)->>'receiptOperationCode')=s.operation_code
            """).params(order,op,in.lineId()).query((r,i)->new Link(r.getLong(1),r.getLong(2),r.getLong(3),
                r.getLong(4),r.getLong(5),r.getBigDecimal(6),r.getInt(7))).list();
        if(links.size()!=1)throw conflict("缺少唯一绑定预留或收货事件");
        var x=links.get(0);
        if(!((x.sequence==2 && weights.size()==5)||(x.sequence==3 && weights.size()==7)))
            throw conflict("本次联调须先收 5 捆再收 7 捆");
        for(int i=0;i<weights.size();i++){
            var v=weights.get(i);
            if(v==null || !in.serialCodes().get(i).strip().equals(v.label()) || v.kg()==null || v.kg().signum()<=0
                    || v.kg().scale()>4 || v.kg().compareTo(x.target)>0 || v.evidence()==null
                    || v.evidence().isBlank() || v.evidence().length()>128)
                throw conflict("逐捆标签、实重或称重凭据有误");
            long serial=db.sql("""
                UPDATE inv_serial SET weight_kg=? WHERE company_id=? AND balance_id=? AND serial_code=?
                AND source='STOCKIN' AND weight_kg=0 RETURNING id
                """).params(v.kg(),x.company,x.balance,v.label()).query(Long.class).single();
            db.sql("INSERT INTO psms01_bundle(receipt_id,serial_id,event_key,weight_kg,evidence) VALUES(?,?,?,?,?)")
                .params(x.receipt,serial,x.event,v.kg(),v.evidence().strip()).update();
        }
        var sum=db.sql("""
            SELECT sum(b.weight_kg) FROM psms01_bundle b JOIN stockin_receipt s ON s.id=b.receipt_id
            WHERE s.order_id=? AND s.order_line_id=?
            """).params(order,in.lineId()).query(BigDecimal.class).single();
        if(x.sequence==3 ? sum.compareTo(x.target)!=0 : sum.compareTo(x.target)>=0)
            throw conflict("累计实重与预留重量不符，请复核称重记录；本次收货已回滚");
    }
}
