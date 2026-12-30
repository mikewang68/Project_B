package com.mt.wms.stockout;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mt.wms.masterdata.BusinessSequenceService;
import com.mt.wms.panel.PlacementCatalog;
import com.mt.wms.panel.PlacementCatalog.Candidate;
import com.mt.wms.stockin.PsmsInboundException;
import com.mt.wms.stockin.PsmsInboundSettings;
import static com.mt.wms.stockout.PsmsExchangeController.*;
import static java.math.BigDecimal.ZERO;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** One scope per approved machine binding. Warehouse row serializes claim/replay/expiry. */
@Service
class PsmsExchangeService {
    final JdbcClient db;
    final PsmsInboundSettings cfg;
    private final ObjectMapper json;
    private final PlacementCatalog catalog;
    private final StockoutRepository stock;
    private final BusinessSequenceService sequence;
    PsmsExchangeService(JdbcClient db, PsmsInboundSettings cfg,ObjectMapper json,PlacementCatalog catalog,
                        StockoutRepository stock,BusinessSequenceService sequence){
        this.db=db;this.cfg=cfg;this.json=json;this.catalog=catalog;this.stock=stock;this.sequence=sequence;
    }
    record Scope(long c,long w,long o,long actor){}
    record Good(long id,String name,String spec,String unit){}
    record Hold(long id,String reservationId,String requestBody,String state,long locationId,Long balanceId,
                String holdOperation,String releaseOperation,OffsetDateTime expiresAt,boolean overdue){}
    record View(String reservationId,String state,Line line,String locationCode,OffsetDateTime expiresAt,
                BigDecimal reservedQty,Candidate current,String holdOperation,String releaseOperation,String reason){}
    record Dispatch(String requestBody,String status,String reason,Long orderId,String orderCode,String reservationId){}
    record Accepted(String instructionId,String lineId,String status,String reason,String reservationId,String wmsOrderCode){}
    static PsmsInboundException error(int status,String code,String message){return new PsmsInboundException(status,code,message);}
    static PsmsInboundException missing(){return error(404,"PSMS_NOT_FOUND","当前授权范围未找到原单");}
    static PsmsInboundException conflict(String text){return error(409,"PSMS_CONFLICT",text);}
    String encode(Object value){
        try{return json.writeValueAsString(value);}catch(JsonProcessingException e){throw new IllegalStateException("无法保存工艺请求",e);}
    }
    <T>T decode(String value,Class<T> type){
        try{return json.readValue(value,type);}catch(JsonProcessingException e){throw new IllegalStateException("无法读取工艺请求",e);}
    }
    Scope scope(boolean lock){
        if(!cfg.exchange())throw error(503,"PSMS_EX_DISABLED","工艺扩展未启用");
        return db.sql("""
            SELECT c.id AS c,w.id AS w,o.id AS o,u.id AS actor
            FROM auth_company c JOIN wms_owner o ON o.company_id=c.id JOIN wms_warehouse w ON w.company_id=c.id
            JOIN auth_user u ON u.company_id=c.id JOIN auth_user_warehouse uw ON uw.user_id=u.id AND uw.warehouse_id=w.id
            JOIN auth_user_owner uo ON uo.user_id=u.id AND uo.owner_id=o.id
            WHERE c.code=? AND w.code=? AND o.code=? AND w.project_id=? AND w.region_id=? AND w.subsystem_code='WMS'
            AND c.status='ENABLED' AND w.status='ENABLED' AND o.status='ENABLED' AND u.status='ENABLED'
            AND u.username=? AND u.login_enabled=false AND uw.revoked_at IS NULL AND uo.revoked_at IS NULL
            """+(lock?" FOR UPDATE OF w":"")).params(cfg.companyCode(),cfg.warehouse(),cfg.ownerCode(),
                cfg.projectId(),cfg.regionId(),cfg.actor()).query(Scope.class).optional()
                .orElseThrow(()->error(403,"PSMS_SCOPE_FORBIDDEN","服务主体、仓库或项目区域未授权"));
    }
    void check(Line line){
        if(!cfg.companyCode().equals(line.companyCode())||!cfg.ownerCode().equals(line.ownerCode())||
            !cfg.warehouse().equals(line.warehouseCode()))throw error(403,"PSMS_SCOPE_FORBIDDEN","公司、仓库或货主越权");
        if(line.quantity().stripTrailingZeros().scale()>0)throw error(422,"INTEGER_QUANTITY_REQUIRED","仅接受正整数库存单位");
    }
    Good product(Scope s,Line line){
        check(line);
        if(cfg.steel01() && (!"IN".equals(line.purpose()) || !"R16".equals(line.goodCode())
                || !"01".equals(line.lineId()) || !"ST-01".equals(line.stationCode())
                || line.quantity().compareTo(BigDecimal.valueOf(12))!=0 || line.weightKg()==null
                || line.weightKg().compareTo(BigDecimal.valueOf(24120))!=0))
            throw error(422,"PSMS_STEEL01_SCOPE","仅允许 01 跨 R16 首单");
        var g=db.sql("""
            SELECT id,name,specification AS spec,unit FROM wms_good
            WHERE company_id=? AND owner_id=? AND code=? AND status='ENABLED' AND deleted_at IS NULL
            """).params(s.c,s.o,line.goodCode()).query(Good.class).optional()
            .orElseThrow(()->error(422,"GOOD_NOT_FOUND","物料不存在或已停用"));
        if(!line.specification().equals(g.spec)||!line.unit().equals(g.unit)||
           !Set.of("t","捆").contains(g.unit))throw error(422,"MATERIAL_MISMATCH","物料、规格或单位不符");
        if("IN".equals(line.purpose())&&"捆".equals(g.unit)&&line.weightKg()==null)
            throw error(422,"WEIGHT_REQUIRED","钢材入位需要总实重 kg");
        return g;
    }
    List<Candidate> find(Scope s,Line l,Good g,long exclude){
        boolean in="IN".equals(l.purpose());
        return catalog.find(s.c,s.w,s.o,g.id,l.goodCode(),g.name,l.batchCode(),in,"t".equals(g.unit),
                exclude>0&&!in?ZERO:l.quantity(),l.weightKg(),exclude,cfg.steel01());
    }
    @Transactional
    List<Candidate> candidates(Line line){
        check(line);var s=scope(!cfg.preflightOnly());
        if(!cfg.preflightOnly())expire(s);
        return find(s,line,product(s,line),0);
    }
    Optional<Hold> hold(Scope s,String id){
        return db.sql("""
            SELECT id,reservation_id,request_body,state,location_id,balance_id,hold_operation,release_operation,
                   expires_at,expires_at<=clock_timestamp() AS overdue FROM wms_psms_reservation
            WHERE company_id=? AND warehouse_id=? AND owner_id=? AND project_id=? AND region_id=? AND reservation_id=?
            """).params(s.c,s.w,s.o,cfg.projectId(),cfg.regionId(),id).query(Hold.class).optional();
    }
    private void ledger(Scope s,StockoutRepository.BalanceRow b,BigDecimal amount,String op,String note){
        long id=stock.operation(s.c,s.w,s.o,op,s.actor,note,"S1-"+op);
        stock.operationLine(id,b,b.total(),amount.abs(),amount.abs(),note);
        stock.transaction(s.c,s.w,s.o,b,op,ZERO,amount,"S1-"+op,s.actor,note);
    }
    private void release(Scope s,Hold h,String state){
        if(!"HELD".equals(h.state))return;
        String op=null;
        if(h.balanceId!=null){
            var r=decode(h.requestBody,Reserve.class);
            var b=stock.lockBalance(h.balanceId);
            op=sequence.nextScoped("PR",s.c,s.w,s.o);
            stock.unallocateBalance(b.id(),r.line().quantity());
            ledger(s,b,r.line().quantity(),op,"工艺预留释放 "+h.reservationId);
        }
        db.sql("UPDATE wms_psms_reservation SET state=?,release_operation=?,updated_at=now() WHERE id=? AND state='HELD'")
          .params(state,op,h.id).update();
    }
    private void expire(Scope s){
        var ids=db.sql("""
            SELECT reservation_id FROM wms_psms_reservation WHERE company_id=? AND warehouse_id=? AND owner_id=?
              AND project_id=? AND region_id=? AND state='HELD' AND expires_at<=clock_timestamp() ORDER BY id
            """).params(s.c,s.w,s.o,cfg.projectId(),cfg.regionId()).query(String.class).list();
        for(String id:ids)release(s,hold(s,id).orElseThrow(),"EXPIRED");
    }
    @Transactional
    @Scheduled(fixedDelay=10000,initialDelay=5000)
    public void sweep(){if(cfg.exchange()&&!cfg.preflightOnly())expire(scope(true));}
    @Transactional
    View reserve(Reserve r){
        check(r.line());var s=scope(true);expire(s);
        var old=hold(s,r.reservationId());
        if(old.isPresent()){
            if(!old.get().requestBody.equals(encode(r)))throw conflict("预留号已用于其他内容");
            return view(s,old.get());
        }
        var g=product(s,r.line());
        return view(s,createHold(s,r,g));
    }
    private Hold createHold(Scope s,Reserve r,Good g){
        var l=r.line();
        if(db.sql("""
            SELECT count(*) FROM wms_psms_reservation WHERE company_id=? AND warehouse_id=? AND owner_id=?
            AND work_order_id=? AND plan_id=? AND line_id=? AND purpose=? AND state IN ('HELD','BOUND')
            """).params(s.c,s.w,s.o,l.workOrderId(),l.planId(),l.lineId(),l.purpose()).query(Integer.class).single()>0)
            throw conflict("原工单行已有有效预留或已关联业务单");
        db.sql("SELECT id FROM wms_location WHERE company_id=? AND warehouse_id=? AND code=? FOR UPDATE")
          .params(s.c,s.w,r.locationCode()).query(Long.class).optional().orElseThrow(PsmsExchangeService::missing);
        var p=find(s,l,g,0).stream().filter(v->r.locationCode().equals(v.locationCode())).findFirst()
            .orElseThrow(()->conflict("位置与物料类型不符"));
        if(!p.eligible())throw conflict(p.reason());
        Long balance=null;String op=null;
        if("OUT".equals(l.purpose())){
            balance=p.balanceId();var b=stock.lockBalance(balance);
            if(b.frozenQty().signum()>0||b.availableQty().compareTo(l.quantity())<0)throw conflict("余额已变化，请重新匹配");
            op=sequence.nextScoped("PH",s.c,s.w,s.o);
            stock.allocateBalance(balance,l.quantity());
            ledger(s,b,l.quantity().negate(),op,"工艺预留 "+r.reservationId());
        }
        db.sql("""
            INSERT INTO wms_psms_reservation(company_id,warehouse_id,owner_id,project_id,region_id,reservation_id,
              work_order_id,plan_id,line_id,purpose,location_id,balance_id,good_id,batch_code,quantity,weight_kg,
              request_body,state,expires_at,hold_operation)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'HELD',clock_timestamp()+? * INTERVAL '1 second',?)
            """).params(s.c,s.w,s.o,cfg.projectId(),cfg.regionId(),r.reservationId(),l.workOrderId(),l.planId(),
                l.lineId(),l.purpose(),p.locationId(),balance,g.id,l.batchCode(),l.quantity(),l.weightKg(),encode(r),cfg.ttl(),op).update();
        return hold(s,r.reservationId()).orElseThrow();
    }
    @Transactional
    View recheck(String id,boolean drop){
        var s=scope(true);expire(s);
        var h=hold(s,id).orElseThrow(PsmsExchangeService::missing);
        if(drop){
            if("BOUND".equals(h.state))throw conflict("已关联作业单，保留原单并由仓管复核，禁止直接释放");
            release(s,h,"RELEASED");h=hold(s,id).orElseThrow();
        }
        return view(s,h);
    }
    View view(Scope s,Hold h){
        var r=decode(h.requestBody,Reserve.class);
        boolean held="HELD".equals(h.state);
        var p=find(s,r.line(),product(s,r.line()),held?h.id:0).stream()
            .filter(x->x.locationId()==h.locationId).findFirst().orElse(null);
        String reason=!held?"预留已结束，按原单核验":p==null?"原货位不可用":p.reason();
        return new View(h.reservationId,h.state,r.line(),r.locationCode(),h.expiresAt,
                held?r.line().quantity():ZERO,p,h.holdOperation,h.releaseOperation,reason);
    }

    Optional<Dispatch> dispatchRow(Scope s,String field,String value){
        String by=switch(field){
            case "INSTRUCTION"->"d.instruction_id";case "ORDER"->"x.order_code";case "RESERVATION"->"r.reservation_id";
            default->throw error(400,"PSMS_INVALID_REQUEST","无效的查询类型");
        };
        return db.sql("""
            SELECT d.request_body,d.status,d.reason,d.order_id,x.order_code,r.reservation_id
            FROM wms_psms_dispatch d LEFT JOIN stockout_order x ON x.id=d.order_id
            LEFT JOIN wms_psms_reservation r ON r.id=d.reservation_key
            WHERE d.company_id=? AND d.warehouse_id=? AND d.owner_id=? AND d.project_id=? AND d.region_id=? AND
            """+by+"=?").params(s.c,s.w,s.o,cfg.projectId(),cfg.regionId(),value).query(Dispatch.class).optional();
    }
    private Accepted remember(Scope s,Instruction x,String status,String reason,Hold h,Long order,Long line,String code){
        db.sql("""
            INSERT INTO wms_psms_dispatch(company_id,warehouse_id,owner_id,project_id,region_id,instruction_id,
               request_body,reservation_key,order_id,order_line_id,status,reason) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """).params(s.c,s.w,s.o,cfg.projectId(),cfg.regionId(),x.instructionId(),encode(x),
               h==null?null:h.id,order,line,status,reason).update();
        return new Accepted(x.instructionId(),x.line().lineId(),status,reason,h==null?null:h.reservationId,code);
    }
    @Transactional
    Accepted dispatch(Instruction x){
        Line l=x.line();check(l);
        var s=scope(true);expire(s);
        var old=dispatchRow(s,"INSTRUCTION",x.instructionId());
        if(old.isPresent()){
            var d=old.get();
            if(!d.requestBody.equals(encode(x)))throw conflict("出库指令号已占用，禁止覆盖");
            return new Accepted(x.instructionId(),l.lineId(),d.status,d.reason,d.reservationId,d.orderCode);
        }
        Good g=product(s,l);
        if(!"OUT".equals(l.purpose())||!"捆".equals(g.unit)||!Set.of("螺纹钢","盘条").contains(g.name))
            return remember(s,x,"REJECTED","FY-1204 只接收钢材出库",null,null,null,null);
        if(stock.externalExists(s.c,s.w,s.o,x.instructionId()))throw conflict("原指令号已用于库内单据");
        Hold h;
        if(x.reservationId()!=null){
            h=hold(s,x.reservationId()).orElseThrow(PsmsExchangeService::missing);
            if(!"HELD".equals(h.state)||h.overdue||!decode(h.requestBody,Reserve.class).line().equals(l))
                throw conflict("预留不可用或工单行与原预留不一致");
            var current=view(s,h);
            if(current.current==null||!current.current.eligible())throw conflict(current.reason);
        }else{
            var best=find(s,l,g,0).stream().filter(Candidate::eligible).findFirst();
            if(best.isEmpty())return remember(s,x,"SHORTAGE","无符合要求且整行可发的单一库存批次",null,null,null,null);
            h=createHold(s,new Reserve("AUTO-"+UUID.randomUUID(),best.get().locationCode(),l),g);
        }
        var b=stock.lockBalance(h.balanceId);
        if(b.frozenQty().signum()>0||b.allocatedQty().compareTo(l.quantity())<0||!b.goodId().equals(g.id)||
            !b.locationId().equals(h.locationId)||!b.batchCode().equals(l.batchCode()))throw conflict("预留库存发生变化");
        var code=sequence.nextScoped("O",s.c,s.w,s.o);
        String note="FY-1204 "+x.plateNo()+" "+l.stationCode()+" "+x.requirements();
        long order=stock.createOrder(s.c,s.w,s.o,code,x.instructionId(),l.workOrderId(),"NORMAL","CUSTOM",null,
            LocalDate.now(ZoneId.of("Asia/Shanghai")),null,null,null,null,null,ZERO,null,null,s.actor,note,"PSMS-"+UUID.randomUUID());
        long line=stock.createLine(order,1,g.id,l.quantity(),b.supplierCode(),b.qualityType(),b.batchCode(),ZERO,l.lineId());
        long allocation=stock.allocation(s.c,s.w,s.o,order,line,b,l.quantity());
        stock.addAllocated(line,l.quantity());
        stock.event(s.c,s.w,s.o,order,line,allocation,"ALLOCATE",h.holdOperation,l.quantity(),b.locationId(),s.actor,note);
        stock.states(order,"FULL","NO","NO","PROCESSING",false);
        int changed=db.sql("UPDATE wms_psms_reservation SET state='BOUND',updated_at=now() WHERE id=? AND state='HELD' AND expires_at>clock_timestamp()")
            .param(h.id).update();
        if(changed!=1)throw conflict("预留已到期，请重新选位");
        return remember(s,x,"ACCEPTED","已分配，待仓管实际拣货、发运",h,order,line,code);
    }
}
