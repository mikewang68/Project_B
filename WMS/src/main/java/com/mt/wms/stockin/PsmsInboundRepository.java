package com.mt.wms.stockin;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PsmsInboundRepository {
    private final JdbcClient jdbc;
    PsmsInboundRepository(JdbcClient jdbc){this.jdbc=jdbc;}
    record Scope(long companyId,long ownerId){}
    record TaskRow(long id,String taskId,int version,String eventId,String requestHash,String requestBody,
            long companyId,long ownerId,String companyCode,String ownerCode,String projectId,String regionId,String planId,String workOrderId,
            OffsetDateTime expectedArrivalAt,String status,Long warehouseId,String warehouseCode,
            Long wmsOrderId,String wmsOrderCode,int lastSequence){}
    record TaskLine(long id,String lineId,long goodId,String goodCode,String goodName,String specification,String unit,BigDecimal plannedQty,
            BigDecimal receivedQty,BigDecimal remainingQty,String batchCode,String supplierCode,Long orderLineId){}
    record Delivery(String state,String lastError){}
    record Outbox(long id,String eventId,String taskId,String payload,int attempts,String leaseToken){}

    Scope lockScope(String company,String owner){
        // Serializes intake/idempotency for this one configured tenant; no stock is touched.
        return jdbc.sql("SELECT c.id AS company_id,o.id AS owner_id FROM auth_company c JOIN wms_owner o ON o.company_id=c.id WHERE c.code=:c AND o.code=:o AND c.status='ENABLED' AND o.status='ENABLED' FOR UPDATE")
                .param("c",company).param("o",owner).query(Scope.class).optional()
                .orElseThrow(()->PsmsInboundException.invalid("PSMS_TENANT_INVALID","公司或货主不存在或已停用"));
    }
    long validateGood(long company,long owner,PsmsInboundModels.TaskLineRequest line){
        record Good(long id,String unit){}
        var good=jdbc.sql("SELECT id,unit FROM wms_good WHERE company_id=:c AND owner_id=:o AND code=:code AND status='ENABLED' FOR SHARE")
                .param("c",company).param("o",owner).param("code",line.goodCode()).query(Good.class).optional()
                .orElseThrow(()->PsmsInboundException.invalid("GOOD_NOT_FOUND","物料不存在或已停用："+line.goodCode()));
        if(!line.unit().equals(good.unit()))throw PsmsInboundException.invalid("UNIT_MISMATCH","物料库存单位不匹配："+line.goodCode());
        if(line.supplierCode()!=null && !line.supplierCode().isBlank()){
            if(jdbc.sql("SELECT id FROM wms_partner WHERE company_id=:c AND code=:code AND status='ENABLED' AND partner_type IN ('SUPPLIER','CLIENT_SUPPLIER') FOR SHARE")
                    .param("c",company).param("code",line.supplierCode()).query(Long.class).optional().isEmpty())
                throw PsmsInboundException.invalid("SUPPLIER_NOT_FOUND","供应商不存在或已停用："+line.supplierCode());
        }
        return good.id();
    }
    private static final String COLUMNS="id,task_id,version,event_id,request_hash,request_body,company_id,owner_id,company_code,owner_code,project_id,region_id,plan_id,work_order_id,expected_arrival_at,status,warehouse_id,warehouse_code,wms_order_id,wms_order_code,last_sequence";
    Optional<TaskRow> byEvent(String event){return jdbc.sql("SELECT "+COLUMNS+" FROM wms_psms_task WHERE source_system='PSMS' AND event_id=:e").param("e",event).query(TaskRow.class).optional();}
    Optional<TaskRow> findByCodes(String task,String company,String owner,String project,String region){return jdbc.sql("SELECT "+COLUMNS+" FROM wms_psms_task WHERE task_id=:t AND company_code=:c AND owner_code=:o AND project_id=:p AND region_id=:r")
            .param("t",task).param("c",company).param("o",owner).param("p",project).param("r",region).query(TaskRow.class).optional();}
    Optional<TaskRow> find(String task,long company,long owner,boolean lock){
        var filter=scopeFilter();
        var query=jdbc.sql("SELECT "+COLUMNS+" FROM wms_psms_task WHERE source_system='PSMS' AND task_id=:t AND company_id=:c AND owner_id=:o"+(filter==null?"":filter.my_info_template())+(lock?" FOR UPDATE":""))
            .param("t",task).param("c",company).param("o",owner);
        if(filter!=null)query=query.params(filter.scope_params());return query.query(TaskRow.class).optional();}
    Optional<TaskRow> byOrder(long order,boolean lock){return jdbc.sql("SELECT "+COLUMNS+" FROM wms_psms_task WHERE wms_order_id=:o"+(lock?" FOR UPDATE":"")).param("o",order).query(TaskRow.class).optional();}
    void markReceiptTransaction(long order){jdbc.sql("SELECT set_config('wms.psms_write',:orderId,true)").param("orderId",Long.toString(order)).query(String.class).single();}
    List<TaskRow> list(long company,long owner,long warehouse){var filter=scopeFilter();var query=jdbc.sql("SELECT "+COLUMNS+" FROM wms_psms_task WHERE company_id=:c AND owner_id=:o AND (warehouse_id IS NULL OR warehouse_id=:w)"+(filter==null?"":filter.my_info_template())+" ORDER BY id DESC LIMIT 200")
            .param("c",company).param("o",owner).param("w",warehouse);if(filter!=null)query=query.params(filter.scope_params());return query.query(TaskRow.class).list();}
    private com.bproject.iam.context.ScopeSql.Filters scopeFilter(){var scope=com.mt.wms.auth.sso.WmsCentralScope.current();return scope==null?null:com.bproject.iam.context.ScopeSql.build(scope.scopeMode(),scope.activeScope());}
    void requireWarehouseScope(long warehouse,long company,String project,String region){
        if(jdbc.sql("SELECT id FROM wms_warehouse WHERE id=:w AND company_id=:c AND project_id=:p AND region_id=:r AND subsystem_code='WMS' AND status='ENABLED' FOR SHARE")
                .param("w",warehouse).param("c",company).param("p",project).param("r",region).query(Long.class).optional().isEmpty())
            throw new PsmsInboundException(403,"PSMS_WAREHOUSE_SCOPE_MISMATCH","所选仓库不属于该调度任务的项目与区域");
    }
    List<String> arrangementLocations(long company, long warehouse) {
        return jdbc.sql("""
                SELECT code FROM wms_location
                WHERE company_id=:company AND warehouse_id=:warehouse AND status='ENABLED' ORDER BY code
                """).param("company",company).param("warehouse",warehouse).query(String.class).list();
    }
    private static final String ASSIGNABLE_STAFF = """
            SELECT u.id,u.display_name AS name,u.username FROM auth_user u
            JOIN auth_user_warehouse uw ON uw.user_id=u.id AND uw.warehouse_id=:warehouse AND uw.revoked_at IS NULL
            JOIN auth_user_owner uo ON uo.user_id=u.id AND uo.owner_id=:owner AND uo.revoked_at IS NULL
            WHERE u.company_id=:company AND u.status='ENABLED' AND u.login_enabled=true
            """;
    List<PsmsInboundModels.StaffOption> arrangementStaff(long company, long warehouse, long owner) {
        return jdbc.sql(ASSIGNABLE_STAFF+" ORDER BY u.display_name,u.id").param("company",company)
                .param("warehouse",warehouse).param("owner",owner).query(PsmsInboundModels.StaffOption.class).list();
    }
    boolean lockArrangementStaff(long company, long warehouse, long owner, java.util.Set<Long> ids) {
        return jdbc.sql(ASSIGNABLE_STAFF+" AND u.id IN (:ids) ORDER BY u.id FOR SHARE").param("company",company)
                .param("warehouse",warehouse).param("owner",owner).param("ids",ids)
                .query(PsmsInboundModels.StaffOption.class).list().size()==ids.size();
    }
    void saveArrangement(long task, PsmsInboundModels.ArrangementRequest request, long operator) {
        jdbc.sql("""
                INSERT INTO wms_psms_arrangement(task_id,leader_id,note,arranged_by)
                VALUES(:task,:leader,:note,:operator)
                """).param("task",task).param("leader",request.leaderId())
                .param("note",request.note()).param("operator",operator).update();
        for (long member : request.memberIds()) {
            jdbc.sql("INSERT INTO wms_psms_arrangement_member(task_id,user_id) VALUES(:task,:user)")
                    .param("task",task).param("user",member).update();
        }
    }
    Optional<PsmsInboundModels.ArrangementView> arrangement(long task) {
        record Header(String leaderName, String note, String arrangedBy, OffsetDateTime arrangedAt) {}
        return jdbc.sql("""
                SELECT leader.display_name AS leader_name,a.note,operator.display_name AS arranged_by,a.arranged_at
                FROM wms_psms_arrangement a JOIN auth_user leader ON leader.id=a.leader_id
                JOIN auth_user operator ON operator.id=a.arranged_by WHERE a.task_id=:task
                """).param("task",task).query(Header.class).optional().map(header->{
            var members=jdbc.sql("""
                    SELECT u.display_name FROM wms_psms_arrangement_member m JOIN auth_user u ON u.id=m.user_id
                    WHERE m.task_id=:task ORDER BY u.display_name,u.id
                    """).param("task",task).query(String.class).list();
            var locations=jdbc.sql("""
                    SELECT l.line_id,p.code AS location_code FROM wms_psms_task_line l
                    JOIN stockin_order_line s ON s.id=l.order_line_id
                    JOIN wms_location p ON p.id=s.preferred_location_id WHERE l.task_id=:task ORDER BY l.id
                    """).param("task",task).query(PsmsInboundModels.PlannedLocation.class).list();
            return new PsmsInboundModels.ArrangementView(header.leaderName(),members,header.note(),
                    header.arrangedBy(),header.arrangedAt(),locations);
        });
    }
    long insert(PsmsInboundModels.TaskRequest r,Scope s,String hash,String body,String project,String region){return jdbc.sql("""
            INSERT INTO wms_psms_task(source_system,task_id,version,event_id,request_hash,request_body,company_id,owner_id,
              company_code,owner_code,project_id,region_id,subsystem_code,plan_id,work_order_id,expected_arrival_at,status)
            VALUES('PSMS',:t,1,:e,:h,:b,:c,:o,:cc,:oc,:project,:region,'WMS',:p,:w,:at,'WAITING_WAREHOUSE') RETURNING id
            """).param("t",r.taskId()).param("e",r.eventId()).param("h",hash).param("b",body).param("c",s.companyId()).param("o",s.ownerId())
            .param("cc",r.companyCode()).param("oc",r.ownerCode()).param("project",project).param("region",region).param("p",r.planId()).param("w",r.workOrderId()).param("at",r.expectedArrivalAt()).query(Long.class).single();}
    void insertLine(long task,PsmsInboundModels.TaskLineRequest l,long good){jdbc.sql("INSERT INTO wms_psms_task_line(task_id,line_id,good_id,good_code,unit,planned_qty,batch_code,supplier_code) VALUES(:t,:l,:g,:code,:u,:q,:b,:s)")
            .param("t",task).param("l",l.lineId()).param("g",good).param("code",l.goodCode()).param("u",l.unit()).param("q",l.plannedQty()).param("b",l.batchCode()).param("s",l.supplierCode()).update();}
    List<TaskLine> lines(long task){return jdbc.sql("""
            SELECT l.id,l.line_id,l.good_id,l.good_code,g.name AS good_name,g.specification,l.unit,l.planned_qty,
              COALESCE(s.received_qty,0) AS received_qty,l.planned_qty-COALESCE(s.received_qty,0) AS remaining_qty,
              l.batch_code,l.supplier_code,l.order_line_id FROM wms_psms_task_line l
              JOIN wms_good g ON g.id=l.good_id
              LEFT JOIN stockin_order_line s ON s.id=l.order_line_id WHERE l.task_id=:t ORDER BY l.id
            """).param("t",task).query(TaskLine.class).list();}
    void linkLine(long id,long orderLine){jdbc.sql("UPDATE wms_psms_task_line SET order_line_id=:o WHERE id=:id AND order_line_id IS NULL").param("id",id).param("o",orderLine).update();}
    void confirm(long id,long warehouse,String warehouseCode,StockinModels.OrderDetail order){
        int changed=jdbc.sql("UPDATE wms_psms_task SET warehouse_id=:w,warehouse_code=:wc,wms_order_id=:o,wms_order_code=:oc,status='WAREHOUSE_CONFIRMED',updated_at=CURRENT_TIMESTAMP WHERE id=:id AND wms_order_id IS NULL")
                .param("w",warehouse).param("wc",warehouseCode).param("o",order.id()).param("oc",order.orderCode()).param("id",id).update();
        if(changed!=1)throw PsmsInboundException.conflict("该任务已经确认，请刷新查看");
    }
    /** An inbound reservation belongs to a single original line. It cannot be repurposed by a later task. */
    void claimPortable(long task,PsmsInboundModels.TaskRequest request,Scope scope,PsmsInboundSettings settings,long good){
        PortableBundles.claim(jdbc,task,request,scope,settings,good);
    }
    void bindPlacement(TaskRow task,long warehouse,TaskLine line,long orderLine,String location,boolean strict){
        record Binding(long id,long warehouseId,long goodId,BigDecimal quantity,String batchCode,String code,String state,boolean overdue){}
        var pending=jdbc.sql("""
            SELECT r.id,r.warehouse_id,r.good_id,r.quantity,r.batch_code,p.code,r.state,r.expires_at<=clock_timestamp() AS overdue
              FROM wms_psms_reservation r JOIN wms_location p ON p.id=r.location_id
             WHERE r.company_id=? AND r.owner_id=? AND r.project_id=? AND r.region_id=? AND r.work_order_id=?
               AND r.plan_id=? AND r.line_id=? AND r.purpose='IN' AND r.state IN ('HELD','BOUND') FOR UPDATE OF r
            """).params(task.companyId,task.ownerId,task.projectId,task.regionId,task.workOrderId,task.planId,line.lineId)
                .query(Binding.class).list();
        if(pending.isEmpty()){
            if(strict)throw PsmsInboundException.conflict("未找到原预留，禁止确认");
            return;
        }
        var b=pending.get(0);
        if(pending.size()!=1||b.warehouseId!=warehouse||b.goodId!=line.goodId||!b.code.equals(location)||
           !b.batchCode.equals(line.batchCode)||line.plannedQty.compareTo(b.quantity)!=0||b.overdue||!"HELD".equals(b.state))
            throw PsmsInboundException.conflict("目的仓位或明细与原预留不符、已过期或已绑定，请复核");
        if(strict && jdbc.sql("SELECT count(*) FROM psms01_claim WHERE task_key=? AND reservation_key=?")
                .params(task.id,b.id).query(Integer.class).single()!=1)
            throw PsmsInboundException.conflict("预留已更换，禁止确认");
        jdbc.sql("UPDATE wms_psms_reservation SET state='BOUND',inbound_line_id=?,updated_at=now() WHERE id=?")
            .params(orderLine,b.id).update();
    }
    void recheckSteel(TaskRow task,long warehouse,long orderLine){
        record Held(long id,long location,long good,String batch,BigDecimal remaining){}
        var hold=jdbc.sql("""
            SELECT r.id,p.id,r.good_id,r.batch_code,r.weight_kg-COALESCE((
                SELECT sum(b.weight_kg) FROM psms01_bundle b JOIN stockin_receipt s ON s.id=b.receipt_id
                WHERE s.order_line_id=r.inbound_line_id),0)
            FROM psms01_claim c JOIN wms_psms_reservation r ON r.id=c.reservation_key
            JOIN wms_location p ON p.id=r.location_id
            WHERE c.task_key=? AND r.warehouse_id=? AND r.inbound_line_id=? AND r.state='BOUND'
            FOR UPDATE OF p
            """).params(task.id,warehouse,orderLine)
            .query((r,i)->new Held(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getBigDecimal(5)))
            .optional().orElseThrow(()->PsmsInboundException.conflict("缺少 01 跨绑定预留"));
        boolean ok=new com.mt.wms.panel.PlacementCatalog(jdbc)
            .find(task.companyId,warehouse,task.ownerId,hold.good,"R16",null,hold.batch,true,false,
                BigDecimal.ZERO,hold.remaining,hold.id,true).stream()
            .anyMatch(p->p.locationId()==hold.location && p.eligible());
        if(!ok)throw PsmsInboundException.conflict("01 跨货位占用、物料限制或剩余承载已变化");
    }

    void checkPlacement(TaskRow task,long orderLine,String location,boolean steel01){
        record Site(long id,String kind,boolean blocked,String scenario){}
        var p=jdbc.sql(steel01 ? """
            SELECT p.id,p.location_kind AS kind,
                (p.status<>'ENABLED' OR a.status<>'ENABLED' OR a.code<>'REBAR-BAY-01'
                 OR a.area_kind<>'STEEL_SPAN' OR p.location_kind<>'STEEL_STORAGE'
                 OR p.code<>'01-03' OR a.deleted_at IS NOT NULL) AS blocked,
                CAST(NULL AS varchar) AS scenario
            FROM wms_location p JOIN wms_work_area a ON a.id=p.work_area_id
                AND a.company_id=p.company_id AND a.warehouse_id=p.warehouse_id
            WHERE p.company_id=? AND p.warehouse_id=? AND p.code=? AND p.deleted_at IS NULL FOR UPDATE OF p
            """ : """
            SELECT p.id,p.location_kind AS kind,(p.status<>'ENABLED' OR a.status<>'ENABLED' OR p.lab_locked OR a.lab_isolated) AS blocked,
              CASE WHEN t.scenario='NORMAL' AND t.level_m>=b.high_level_m THEN 'HIGH' ELSE t.scenario END AS scenario
            FROM wms_location p JOIN wms_work_area a ON a.id=p.work_area_id LEFT JOIN wms_silo b ON b.location_id=p.id
              LEFT JOIN wms_silo_state t ON t.silo_id=p.id
            WHERE p.company_id=? AND p.warehouse_id=? AND p.code=? AND p.deleted_at IS NULL FOR UPDATE OF p
            """).params(task.companyId,task.warehouseId,location).query(Site.class).optional()
                .orElseThrow(()->PsmsInboundException.conflict("目的仓位不可用"));
        if(p.blocked||!java.util.Set.of("STEEL_STORAGE","SILO").contains(p.kind)||
            ("SILO".equals(p.kind)&&!"NORMAL".equals(p.scenario)))
            throw PsmsInboundException.conflict("目的仓位未开放、处于隔离或仓况不允许收货");
        if(steel01)recheckSteel(task,task.warehouseId,orderLine);
        int bad=jdbc.sql("""
            SELECT count(*) FROM wms_psms_reservation r LEFT JOIN stockin_order_line sl ON sl.id=r.inbound_line_id
            WHERE r.company_id=? AND r.warehouse_id=? AND r.purpose='IN' AND
             ((r.inbound_line_id=? AND r.location_id<>?) OR
              (r.location_id=? AND (r.state='HELD' AND r.expires_at>clock_timestamp()
              OR r.state='BOUND' AND r.inbound_line_id<>? AND sl.received_qty<sl.planned_qty)))
            """).params(task.companyId,task.warehouseId,orderLine,p.id,p.id,orderLine).query(Integer.class).single();
        if(bad>0)throw PsmsInboundException.conflict("实收位置与原预留冲突，请核对");
    }
    void appendEvent(TaskRow task,PsmsInboundModels.InboundEvent event,String payload){
        int changed=jdbc.sql("UPDATE wms_psms_task SET status=:s,last_sequence=:seq,updated_at=CURRENT_TIMESTAMP WHERE id=:id AND last_sequence=:prev")
                .param("s",event.eventType()).param("seq",event.sequence()).param("prev",task.lastSequence()).param("id",task.id()).update();
        if(changed!=1)throw PsmsInboundException.conflict("任务回执版本变化，请重试原请求");
        jdbc.sql("INSERT INTO wms_psms_outbox(task_id,event_id,sequence,payload,state) VALUES(:t,:e,:seq,:p,'PENDING')")
                .param("t",task.id()).param("e",event.eventId()).param("seq",event.sequence()).param("p",payload).update();
    }
    Optional<Delivery> delivery(long task){return jdbc.sql("SELECT state,last_error FROM wms_psms_outbox WHERE task_id=:t ORDER BY CASE WHEN state='DELIVERED' THEN 1 ELSE 0 END,sequence LIMIT 1").param("t",task).query(Delivery.class).optional();}
    void retryDelivery(long task){jdbc.sql("UPDATE wms_psms_outbox SET state='PENDING',next_attempt_at=CURRENT_TIMESTAMP,last_error=NULL,updated_at=CURRENT_TIMESTAMP WHERE task_id=:t AND state IN ('PENDING','BLOCKED')").param("t",task).update();}
    Optional<Outbox> claim(String lease,String company,String owner,String project,String region){
        return claim(lease,company,owner,project,region,"","");
    }
    Optional<Outbox> claim(String lease,String company,String owner,String project,String region,String task,String warehouse){
        record Candidate(long id,String eventId,String taskId,String payload,int attempts){}
        // Keep the generic queue independent of the optional pilot tables.
        String pilot=task.isBlank()?"":" AND t.task_id=:task AND t.warehouse_code=:warehouse "+
            "AND EXISTS (SELECT 1 FROM psms01_claim c JOIN wms_psms_reservation r ON r.id=c.reservation_key "+
            "WHERE c.task_key=t.id AND r.state='BOUND' AND r.warehouse_id=t.warehouse_id) ";
        var sql="""
                SELECT x.id,x.event_id,t.task_id,x.payload,x.attempts FROM wms_psms_outbox x
                  JOIN wms_psms_task t ON t.id=x.task_id
                 WHERE t.company_code=:company AND t.owner_code=:owner AND t.project_id=:project AND t.region_id=:region AND ((x.state='PENDING' AND x.next_attempt_at<=CURRENT_TIMESTAMP)
                      OR (x.state='SENDING' AND x.lease_until<CURRENT_TIMESTAMP))
                  AND NOT EXISTS(SELECT 1 FROM wms_psms_outbox prior WHERE prior.task_id=x.task_id AND prior.sequence<x.sequence AND prior.state<>'DELIVERED')
                """ + pilot + " ORDER BY x.id LIMIT 1 FOR UPDATE OF x";
        var query=jdbc.sql(sql)
            .param("company",company).param("owner",owner).param("project",project).param("region",region);
        if(!task.isBlank())query=query.param("task",task).param("warehouse",warehouse);
        var row=query.query(Candidate.class).optional();
        if(row.isEmpty())return Optional.empty();var x=row.get();
        jdbc.sql("UPDATE wms_psms_outbox SET state='SENDING',lease_token=:l,lease_until=CURRENT_TIMESTAMP+INTERVAL '60 seconds',attempts=attempts+1,updated_at=CURRENT_TIMESTAMP WHERE id=:id")
                .param("l",lease).param("id",x.id()).update();
        return Optional.of(new Outbox(x.id(),x.eventId(),x.taskId(),x.payload(),x.attempts()+1,lease));
    }
    void delivered(Outbox x){jdbc.sql("UPDATE wms_psms_outbox SET state='DELIVERED',delivered_at=CURRENT_TIMESTAMP,last_error=NULL,lease_token=NULL,lease_until=NULL,updated_at=CURRENT_TIMESTAMP WHERE id=:id AND lease_token=:l AND state='SENDING'")
            .param("id",x.id()).param("l",x.leaseToken()).update();}
    void failed(Outbox x,boolean blocked,String reason){
        long delay=Math.min(300,5L*(1L<<Math.min(6,x.attempts()-1)));
        jdbc.sql("UPDATE wms_psms_outbox SET state=:s,last_error=:e,lease_token=NULL,lease_until=NULL,next_attempt_at=:next,updated_at=CURRENT_TIMESTAMP WHERE id=:id AND lease_token=:l AND state='SENDING'")
                .param("s",blocked?"BLOCKED":"PENDING").param("e",reason).param("next",OffsetDateTime.now().plusSeconds(delay)).param("id",x.id()).param("l",x.leaseToken()).update();
    }
}
