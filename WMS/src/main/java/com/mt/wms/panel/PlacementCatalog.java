package com.mt.wms.panel;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import static com.mt.wms.panel.PanelRules.*;
import static java.math.BigDecimal.ZERO;

/** 看板和工艺选位共用余额、有效标签、承载和测点规则。只读建议不产生占用。 */
@Component
public class PlacementCatalog {
    final JdbcClient db;
    public PlacementCatalog(JdbcClient db){this.db=db;}
    static List<Location> read(JdbcClient db,long company,long warehouse,long owner){
        return read(db,company,warehouse,owner,null);
    }
    private static List<Location> read(JdbcClient db,long company,long warehouse,long owner,Long good){
        var labels=new HashMap<Long,List<Bundle>>();
        db.sql("""
            SELECT balance_id,serial_code,weight_kg FROM inv_serial
            WHERE company_id=? AND warehouse_id=? AND owner_id=? AND state='ACTIVE' ORDER BY serial_code
            """).params(company,warehouse,owner).query((r,i)->{
                labels.computeIfAbsent(r.getLong(1),k->new ArrayList<>()).add(new Bundle(r.getString(2),r.getBigDecimal(3)));
                return true;
            }).list();
        var lots=new HashMap<Long,List<Lot>>();
        db.sql("""
            SELECT b.id,b.location_id,g.code,g.name,g.specification,b.batch_code,b.available_qty,b.frozen_qty,b.allocated_qty
            FROM inv_balance b JOIN wms_good g ON g.id=b.good_id
            WHERE b.company_id=? AND b.warehouse_id=? AND b.owner_id=?
             AND b.available_qty+b.frozen_qty+b.allocated_qty>0 ORDER BY b.id
            """).params(company,warehouse,owner).query((r,i)->{
                lots.computeIfAbsent(r.getLong(2),k->new ArrayList<>()).add(new Lot(r.getString(3),r.getString(4),r.getString(5),
                    r.getString(6),r.getBigDecimal(7),r.getBigDecimal(8),r.getBigDecimal(9),labels.getOrDefault(r.getLong(1),List.of())));
                return true;
            }).list();
        return db.sql(good!=null ? """
            SELECT l.id,l.code,3,l.location_kind,'SP-01',a.bridge_equipment_code,false,
              l.status='ENABLED' AND a.status='ENABLED',
              (EXISTS(SELECT 1 FROM wms_location_material_rule WHERE location_id=l.id)
               AND NOT EXISTS(SELECT 1 FROM wms_location_material_rule WHERE location_id=l.id AND good_id=? AND enabled))
              OR EXISTS(SELECT 1 FROM wms_location_assignment WHERE location_id=l.id
                        AND released_at IS NULL AND state IN ('PENDING','CONFIRMED','IN_PROGRESS')),
              NULL,l.max_weight_kg,1,NULL,NULL,NULL,NULL,0
            FROM wms_location l JOIN wms_work_area a ON a.id=l.work_area_id AND a.warehouse_id=l.warehouse_id
            WHERE l.company_id=? AND l.warehouse_id=? AND l.deleted_at IS NULL AND a.deleted_at IS NULL
              AND a.code='REBAR-BAY-01' AND a.area_kind='STEEL_SPAN' AND l.location_kind='STEEL_STORAGE' AND l.code='01-03'
            """ : """
            SELECT l.id,l.code,l.operation_order,l.location_kind,a.code,a.bridge_equipment_code,a.lab_isolated,
              l.status='ENABLED' AND a.status='ENABLED',l.lab_locked,l.lab_material,l.max_weight_kg,b.phase,
              t.scenario,b.high_level_m,t.level_m,t.measured_kg,extract(epoch from coalesce(t.updated_at,l.updated_at))*1000
            FROM wms_location l JOIN wms_work_area a ON a.id=l.work_area_id
            LEFT JOIN wms_silo b ON b.location_id=l.id LEFT JOIN wms_silo_state t ON t.silo_id=l.id
            WHERE l.company_id=? AND l.warehouse_id=? AND l.deleted_at IS NULL AND a.deleted_at IS NULL
              AND (b.location_id IS NOT NULL OR a.area_kind='STEEL_SPAN')
            ORDER BY a.code,l.operation_order,l.id
            """).params(good==null?new Object[]{company,warehouse}:new Object[]{good,company,warehouse}).query((r,i)->new Location(r.getLong(1),r.getString(2),r.getInt(3),
                r.getString(4),r.getString(5),r.getString(6),r.getBoolean(7),r.getBoolean(8),r.getBoolean(9),
                r.getString(10),r.getBigDecimal(11),r.getInt(12),r.getString(13),r.getBigDecimal(14),
                r.getBigDecimal(15),r.getBigDecimal(16),Long.toString(r.getLong(17)),lots.getOrDefault(r.getLong(1),List.of()))).list();
    }

    public record Candidate(String areaCode,String locationCode,BigDecimal availableQty,BigDecimal allocatedQty,
          BigDecimal frozenQty,BigDecimal remainingKg,boolean eligible,String reason,String warning,
          @com.fasterxml.jackson.annotation.JsonIgnore long locationId,
          @com.fasterxml.jackson.annotation.JsonIgnore Long balanceId,
          @com.fasterxml.jackson.annotation.JsonIgnore int rank){}
    record Row(long id,long location,BigDecimal available,BigDecimal allocated,BigDecimal frozen){}
    public List<Candidate> find(long c,long w,long o,long good,String product,String name,String batch,
                     boolean inbound,boolean bulk,BigDecimal qty,BigDecimal kg,long recheckId){
        return find(c,w,o,good,product,name,batch,inbound,bulk,qty,kg,recheckId,false);
    }
    public List<Candidate> find(long c,long w,long o,long good,String product,String name,String batch,
                     boolean inbound,boolean bulk,BigDecimal qty,BigDecimal kg,long recheckId,boolean steel01){
        var balances=db.sql("""
            SELECT id,location_id AS location,available_qty AS available,allocated_qty AS allocated,frozen_qty AS frozen
            FROM inv_balance WHERE company_id=? AND warehouse_id=? AND owner_id=? AND good_id=?
              AND batch_code=? AND quality_type='ZP' ORDER BY available_qty DESC,id
            """).params(c,w,o,good,batch).query(Row.class).list();
        var blocked=new HashSet<>(db.sql("""
            SELECT location_id FROM inv_balance WHERE company_id=? AND warehouse_id=? AND owner_id<>?
            AND available_qty+allocated_qty+frozen_qty>0
            UNION SELECT r.location_id FROM wms_psms_reservation r
            LEFT JOIN stockin_order_line sl ON sl.id=r.inbound_line_id
            WHERE r.company_id=? AND r.warehouse_id=? AND r.id<>? AND (r.purpose='IN' OR ?='IN')
            AND (r.state='HELD' OR (r.state='BOUND' AND sl.received_qty<sl.planned_qty))
            """).params(c,w,o,c,w,recheckId,inbound?"IN":"OUT").query(Long.class).list());
        var active=new HashSet<>(db.sql("""
            SELECT balance_id FROM inv_count WHERE company_id=? AND warehouse_id=? AND owner_id=? AND state='PENDING'
            """).params(c,w,o).query(Long.class).list());
        var input=new Input(inbound?"IN":"OUT",product,batch,null,null,null,null,null,false,0);
        var options=new ArrayList<Candidate>();
        for(var p:read(db,c,w,o,steel01?good:null)){
            if(p.silo()!=bulk || (bulk&&p.phase()!=1)) continue;
            var rows=balances.stream().filter(b->b.location==p.id()).toList();
            var row=rows.stream().filter(b->!active.contains(b.id)&&b.frozen.signum()==0).findFirst().orElse(null);
            var available=row==null?ZERO:row.available;
            var allocated=rows.stream().map(Row::allocated).reduce(ZERO,BigDecimal::add);
            var frozen=rows.stream().map(Row::frozen).reduce(ZERO,BigDecimal::add);
            var capacity=bulk?p.limitKg().subtract(p.qty().movePointRight(3)):p.unknown()?null:p.limitKg().subtract(p.known());
            String why=null;
            if(blocked.contains(p.id())) why="其他货主在库或已有互斥预留";
            else if(p.lots().stream().anyMatch(l->l.frozen().signum()>0))why="存在冻结库存";
            else if(rows.stream().anyMatch(b->active.contains(b.id)))why="盘点差异待核";
            else if(bulk)why=siloReason(p,input,inbound?qty.movePointRight(3):ZERO);
            else if(inbound)why=steelReason(p,name,product,kg);
            else if(!"STEEL_STORAGE".equals(p.kind())||!p.enabled()||p.locked()||p.isolated())why="非可作业存放位";
            else if(p.material()!=null&&!p.material().equals(name))why="货位品种不符";
            if(!inbound&&why==null&&available.compareTo(qty)<0)why="单一库存批次可用量不足";
            String warning=bulk?(!"NORMAL".equals(p.scenario())?p.scenario():
                p.level()!=null&&p.level().compareTo(p.threshold())>=0?"HIGH":"NORMAL"):null;
            int rank=why!=null?9:(p.qty().signum()==0)==bulk?0:1;
            options.add(new Candidate(p.area(),p.code(),available,allocated,frozen,capacity,why==null,
                    why==null?"满足条件":why,warning,p.id(),row==null?null:row.id(),rank));
        }
        options.sort(Comparator.comparingInt(Candidate::rank));
        return options;
    }
}
