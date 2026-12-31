package com.mt.wms.sys;

import com.bproject.iam.context.UserContext;
import com.mt.wms.auth.sso.WmsCentralScope;
import com.mt.wms.sys.SteelLayoutController.Change;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Service
public class SteelLayout {
    private final JdbcClient db;
    private final SysEvents events;
    SteelLayout(JdbcClient db,SysEvents events){this.db=db;this.events=events;}
    static final class Conflict extends RuntimeException {
        final String code;
        final Plan plan;
        Conflict(String code,String message,Plan plan){super(message);this.code=code;this.plan=plan;}
    }
    private static Conflict invalid(String msg){return new Conflict("LAYOUT_CONFLICT",msg,null);}
    public record Block(String area,String location,BigDecimal quantity,List<String> reasons){}
    public static class Plan {
        public int spanCount,slotsPerSpan,fromSpanCount,fromStorageCount;
        public boolean canApply,applied;
        public String boardRevision,newRevision,eventId;
        public final List<String> createdAreas=new ArrayList<>(),createdLocations=new ArrayList<>(),
            reactivatedAreas=new ArrayList<>(),reactivatedLocations=new ArrayList<>(),
            disabledAreas=new ArrayList<>(),disabledLocations=new ArrayList<>(),heldLocations=new ArrayList<>();
        public final List<Block> blockedLocations=new ArrayList<>();
    }
    record Area(long id,String code,String status,String kind,String stamp){}
    record Place(long id,long area,long zone,String code,String kind,String status,String remark,String stamp){}
    record Snapshot(Map<String,Area> areas,Map<String,Place> places,String revision){}
    static String num(int n){return String.format(Locale.ROOT,"%02d",n);}
    static String slot(int span,int index){return num(span)+"-"+num(index>10?index+3:index);}
    static final String OFF="[SYS-LAYOUT-OFF]", HOLD="[SYS-LAYOUT-HOLD]";
    static boolean retired(Place l){return l.status.equals("DISABLED")&&(l.remark.startsWith(OFF)||l.remark.startsWith(HOLD));}

    private Snapshot read(long company,long warehouse){
        var areas=new TreeMap<String,Area>();
        db.sql("select id,code,status,area_kind,updated_at from wms_work_area where company_id=? and warehouse_id=? order by id")
            .params(company,warehouse).query((r,i)->new Area(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)))
            .list().forEach(a->areas.put(a.code,a));
        var places=new TreeMap<String,Place>();
        db.sql("select id,work_area_id,area_id,code,location_kind,status,coalesce(remark,''),updated_at from wms_location where company_id=? and warehouse_id=? order by id")
            .params(company,warehouse).query((r,i)->new Place(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8)))
            .list().forEach(l->places.put(l.code,l));
        try{
            var hash=MessageDigest.getInstance("SHA-256").digest((company+":"+warehouse+":"+areas+":"+places).getBytes(StandardCharsets.UTF_8));
            return new Snapshot(areas,places,HexFormat.of().formatHex(hash));
        }catch(java.security.NoSuchAlgorithmException ex){throw new IllegalStateException(ex);}
    }

    @Transactional
    public Plan execute(long company,long warehouse,SysClient.Params target,Change change,UserContext actor){
        if(!WmsCentralScope.layoutAdmin(actor))throw new org.springframework.security.access.AccessDeniedException("仓库范围不符");
        if(!"SYS".equals(target.source())||target.spanCount()<1||target.spanCount()>99||target.slotsPerSpan()<1||target.slotsPerSpan()>60)
            throw invalid("SYS 参数不可用");
        boolean write=change!=null;
        long zone=db.sql("""
            SELECT z.id FROM wms_warehouse w JOIN wms_area z ON z.warehouse_id=w.id AND z.company_id=w.company_id
             WHERE w.company_id=? AND w.id=? AND w.status='ENABLED' AND w.deleted_at IS NULL
               AND w.project_id='PROJECT_B' AND w.region_id='SHEN_TIE' AND w.subsystem_code='WMS'
               AND z.code='AREA-STEEL-BAY' AND z.status='ENABLED' AND z.deleted_at IS NULL
            """+(write?" FOR UPDATE NOWAIT":"")).params(company,warehouse).query(Long.class).optional()
            .orElseThrow(()->invalid("当前仓库未配置沈铁钢筋仓库区"));
        if(write){
            db.sql("LOCK TABLE wms_work_area,wms_location IN SHARE ROW EXCLUSIVE MODE NOWAIT").update();
            if(change.expectedSpanCount()!=target.spanCount()||change.expectedSlotsPerSpan()!=target.slotsPerSpan())
                throw invalid("SYS 目标已变化，请重新预检");
        }
        var snapshot=read(company,warehouse);
        if(write&&!snapshot.revision.equals(change.expectedRevision()))throw invalid("预检版本失效，请重新核对差异");
        var p=new Plan();
        p.boardRevision=snapshot.revision;p.spanCount=target.spanCount();p.slotsPerSpan=target.slotsPerSpan();
        var affected=new LinkedHashMap<String,String>();
        var byArea=new HashMap<Long,List<Place>>();
        for(var l:snapshot.places.values())if(!"DELETED".equals(l.status))
            byArea.computeIfAbsent(l.area,x->new ArrayList<>()).add(l);
        for(var a:snapshot.areas.values()){
            if(!"STEEL_SPAN".equals(a.kind)||"DELETED".equals(a.status))continue;
            if(!a.code.matches("REBAR-BAY-[0-9]{2}")||a.code.endsWith("-00"))throw invalid("发现非标准钢材跨 "+a.code);
            boolean remove=Integer.parseInt(a.code.substring(10))>p.spanCount;
            if(a.status.equals("ENABLED")){
                p.fromSpanCount++;
                if(remove)p.disabledAreas.add(a.code);
            }
            for(var l:byArea.getOrDefault(a.id,List.of())){
                if(l.zone!=zone)throw invalid("库区不一致 "+l.code);
                if(retired(l))continue;
                boolean storage="STEEL_STORAGE".equals(l.kind);
                if(storage){
                    if(!l.code.matches(a.code.substring(10)+"-[0-9]{2}"))throw invalid("非标准存储位 "+l.code);
                    int pos=Integer.parseInt(l.code.substring(3));
                    if(pos==0||pos>=11&&pos<=13)throw invalid("非标准存储位 "+l.code);
                    if(a.status.equals("ENABLED"))p.fromStorageCount++;
                    if((pos>13?pos-3:pos)>p.slotsPerSpan)affected.put(l.code,a.code);
                }else if(!Set.of("TRAFFIC","TRANSFER","NO_STORAGE").contains(l.kind))throw invalid("跨内存在非标准库位 "+l.code);
                if(remove)affected.put(l.code,a.code);
            }
        }
        for(int i=1;i<=p.spanCount;i++){
            String code="REBAR-BAY-"+num(i);
            var a=snapshot.areas.get(code);
            if(a==null)p.createdAreas.add(code);
            else if(!"STEEL_SPAN".equals(a.kind)||a.status.equals("DELETED"))throw invalid("跨编码冲突 "+code);
            else if(a.status.equals("DISABLED"))p.reactivatedAreas.add(code);
            for(int k=1;k<=p.slotsPerSpan;k++){
                String name=slot(i,k);
                var l=snapshot.places.get(name);
                if(l==null)p.createdLocations.add(name);
                else if(a==null||l.area!=a.id||!l.kind.equals("STEEL_STORAGE")||l.status.equals("DELETED"))throw invalid("库位编码冲突 "+name);
                else if(retired(l))p.reactivatedLocations.add(name);
                else if(l.status.equals("DISABLED"))p.heldLocations.add(name);
            }
            if(a!=null)for(var l:byArea.getOrDefault(a.id,List.of()))
                if(!l.kind.equals("STEEL_STORAGE")&&retired(l))p.reactivatedLocations.add(l.code);
        }
        p.disabledLocations.addAll(affected.keySet());
        if(!affected.isEmpty())checkBlocks(p,affected,warehouse,write);
        boolean changed=!(p.createdAreas.isEmpty()&&p.createdLocations.isEmpty()&&p.disabledAreas.isEmpty()
            &&p.disabledLocations.isEmpty()&&p.reactivatedAreas.isEmpty()&&p.reactivatedLocations.isEmpty());
        p.canApply=changed&&p.blockedLocations.isEmpty();
        if(!write)return p;
        if(!p.canApply)throw new Conflict(changed?"LOCATION_IN_USE":"NO_CHANGE",changed?"有库存或作业占用，已整单阻断":"无布局差异",p);
        save(p,snapshot,company,warehouse,zone);
        p.newRevision=read(company,warehouse).revision;
        p.eventId=events.layout(p,warehouse,actor,change.reason().strip());
        p.applied=true;p.canApply=false;
        return p;
    }

    private void checkBlocks(Plan plan,Map<String,String> affected,long warehouse,boolean write){
        // Inventory and work can be created between preview and confirmation, across all owners.
        if(write)db.sql("""
            LOCK TABLE inv_balance,inv_serial,stockin_order_line,stockin_order,stockin_receipt,
            stockout_order,stockout_allocation,inv_count,inv_count_task,inv_count_observation,
            inv_operation,inv_operation_line,wms_location_assignment,stock_weighing,
            wms_good,inv_replenishment_rule IN SHARE MODE NOWAIT
            """).update();
        var reasons=new TreeMap<String,Set<String>>();
        var quantities=new HashMap<String,BigDecimal>();
        db.sql("""
          WITH loc AS (SELECT id,code FROM wms_location WHERE warehouse_id=? AND deleted_at IS NULL),
          busy AS (
            SELECT location_id AS lid,'余额/冻结/分配' AS why,sum(available_qty+allocated_qty+frozen_qty) AS qty
              FROM inv_balance WHERE available_qty<>0 OR allocated_qty<>0 OR frozen_qty<>0 GROUP BY location_id
            UNION ALL SELECT location_id,CASE WHEN min(coalesce(weight_kg,0))<=0 THEN '在库标签含待核重' ELSE '在库标签' END,count(*)
              FROM inv_serial WHERE state='ACTIVE' GROUP BY location_id
            UNION ALL SELECT l.preferred_location_id,'入库 '||o.order_code,0 FROM stockin_order_line l JOIN stockin_order o ON o.id=l.order_id WHERE o.state NOT IN ('COMPLETED','CANCELLED')
            UNION ALL SELECT r.location_id,'收货 '||o.order_code,0 FROM stockin_receipt r JOIN stockin_order o ON o.id=r.order_id WHERE o.state NOT IN ('COMPLETED','CANCELLED')
            UNION ALL SELECT a.location_id,'出库 '||o.order_code,0 FROM stockout_allocation a JOIN stockout_order o ON o.id=a.order_id WHERE a.state='ACTIVE' OR (a.state<>'CANCELLED' AND o.state NOT IN ('COMPLETED','CANCELLED'))
            UNION ALL SELECT l.id,'移库/库存作业 '||o.operation_code,0 FROM inv_operation_line x JOIN inv_operation o ON o.id=x.operation_id JOIN loc l ON l.id=x.source_location_id OR l.id=x.destination_location_id WHERE o.state NOT IN ('EXECUTED','CANCELLED')
            UNION ALL SELECT l.id,'盘点任务 '||t.id,0 FROM inv_count_task t JOIN loc l ON t.location_id=l.id OR t.location_id IS NULL WHERE t.warehouse_id=? AND t.state NOT IN ('CLOSED','CANCELLED')
            UNION ALL SELECT l.id,'盘点 '||c.id,0 FROM inv_count c JOIN loc l ON c.location_code=l.code WHERE c.warehouse_id=? AND c.state='PENDING'
            UNION ALL SELECT x.location_id,'盘点观察 '||c.id,0 FROM inv_count_observation x JOIN inv_count c ON c.id=x.count_id WHERE c.state='PENDING'
            UNION ALL SELECT location_id,'任务分配 '||id,0 FROM wms_location_assignment WHERE state IN ('PENDING','CONFIRMED','IN_PROGRESS')
            UNION ALL SELECT l.id,'称重 '||t.ticket_no,0 FROM stock_weighing t JOIN loc l ON l.code=t.location_code WHERE t.warehouse_id=? AND t.operation_id IS NULL
            UNION ALL SELECT default_location_id,'默认库位 '||code,0 FROM wms_good WHERE deleted_at IS NULL AND status='ENABLED'
            UNION ALL SELECT location_id,'补货规则 '||id,0 FROM inv_replenishment_rule WHERE status='ENABLED'
          ) SELECT l.code,b.why,b.qty FROM busy b JOIN loc l ON l.id=b.lid
          """).params(warehouse,warehouse,warehouse,warehouse).query((r,i)->{
              String code=r.getString(1);
              if(affected.containsKey(code)){
                  reasons.computeIfAbsent(code,k->new TreeSet<>()).add(r.getString(2));
                  quantities.merge(code,r.getBigDecimal(3),BigDecimal::max);
              }
              return true;
          }).list();
        reasons.forEach((code,why)->plan.blockedLocations.add(new Block(affected.get(code),code,quantities.get(code),List.copyOf(why))));
    }

    private void save(Plan p,Snapshot snap,long company,long wh,long zone){
        for(String code:p.createdAreas){
            db.sql("""
                INSERT INTO wms_work_area(company_id,warehouse_id,code,name,area_kind,status)
                VALUES(?,?,?,?,'STEEL_SPAN','ENABLED')
                """).params(company,wh,code,"钢筋库 "+code.substring(10)+" 跨").update();
        }
        for(String code:p.reactivatedAreas)state(snap.areas.get(code).id,"ENABLED");
        for(String code:p.createdLocations){
            int rows=db.sql("""
                INSERT INTO wms_location(company_id,warehouse_id,area_id,work_area_id,code,operation_order,
                    max_weight_kg,status,location_kind,remark)
                SELECT company_id,warehouse_id,?,id,?,?,40000,'ENABLED','STEEL_STORAGE',?
                  FROM wms_work_area WHERE company_id=? AND warehouse_id=? AND code=? AND status='ENABLED'
                """).params(zone,code,Integer.parseInt(code.substring(3)),"钢筋库存放位 "+code,company,wh,"REBAR-BAY-"+code.substring(0,2)).update();
            if(rows!=1)throw invalid("跨写入失败 "+code);
        }
        for(String code:p.disabledLocations){
            Place l=snap.places.get(code);
            var mark=l.status.equals("ENABLED")?OFF:HOLD;
            if(l.remark.length()+mark.length()>256)throw invalid("库位备注过长 "+code);
            update(l.id,"DISABLED",mark+l.remark);
        }
        for(String code:p.reactivatedLocations){
            Place l=snap.places.get(code);
            boolean held=l.remark.startsWith(HOLD);
            update(l.id,held?"DISABLED":"ENABLED",l.remark.substring(held?HOLD.length():OFF.length()));
            if(held)p.heldLocations.add(code);
        }
        for(String code:p.disabledAreas)state(snap.areas.get(code).id,"DISABLED");
    }
    private void state(long id,String status){
        if(db.sql("UPDATE wms_work_area SET status=?,updated_at=current_timestamp WHERE id=? AND deleted_at IS NULL")
            .params(status,id).update()!=1)throw invalid("跨状态已变化");
    }
    private void update(long id,String status,String remark){
        if(db.sql("UPDATE wms_location SET status=?,remark=?,updated_at=current_timestamp WHERE id=? AND deleted_at IS NULL")
            .params(status,remark,id).update()!=1)throw invalid("库位状态已变化");
    }
}
