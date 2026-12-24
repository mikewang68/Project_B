package com.mt.wms.panel;

import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import static com.mt.wms.panel.PanelController.Scope;

/** 本机演示仓。数量以实际存放位为准，显示顺序独立于装填顺序。 */
@Service
@Profile("dev & panel")
@ConditionalOnProperty(name="wms.panel.local",havingValue="true")
class LabSpanLayout {
    private final JdbcClient db;
    LabSpanLayout(JdbcClient db) { this.db=db; }
    record Layout(int columns,String flow,List<String> removable,List<String> retired) {}
    record Change(String area,int count,int columns,String flow,List<String> remove,long revision) {}
    private record Slot(long id,long areaId,long zone,String area,String code,int pos,
                        int columns,String flow,boolean retired,boolean removable) {}

    // 查所有货主，已有业务关联的货位即使余额为零也保留。
    private List<Slot> slots(Scope s) {
        return db.sql("""
            SELECT l.id,a.id,l.area_id,a.code,l.code,l.operation_order,a.lab_columns,a.lab_flow,l.lab_retired,
              NOT a.lab_isolated AND NOT l.lab_locked AND NOT l.system_defined AND l.status='ENABLED'
              AND NOT EXISTS (SELECT 1 FROM inv_balance WHERE location_id=l.id)
              AND NOT EXISTS (SELECT 1 FROM inv_serial WHERE location_id=l.id)
              AND NOT EXISTS (SELECT 1 FROM wms_psms_reservation WHERE location_id=l.id)
              AND NOT EXISTS (SELECT 1 FROM stockin_order_line WHERE preferred_location_id=l.id)
              AND NOT EXISTS (SELECT 1 FROM stockin_receipt WHERE location_id=l.id)
              AND NOT EXISTS (SELECT 1 FROM stockout_allocation WHERE location_id=l.id)
              AND NOT EXISTS (SELECT 1 FROM stockout_event WHERE location_id=l.id)
              AND NOT EXISTS (SELECT 1 FROM inv_replenishment_rule WHERE location_id=l.id)
              AND NOT EXISTS (SELECT 1 FROM wms_good WHERE default_location_id=l.id)
              AND NOT EXISTS (SELECT 1 FROM inv_transaction WHERE location_id=l.id OR related_location_id=l.id)
              AND NOT EXISTS (SELECT 1 FROM inv_operation_line WHERE source_location_id=l.id OR destination_location_id=l.id)
            FROM wms_location l JOIN wms_work_area a ON a.id=l.work_area_id
            WHERE l.company_id=? AND l.warehouse_id=? AND a.warehouse_id=l.warehouse_id
              AND a.area_kind='STEEL_SPAN' AND a.deleted_at IS NULL AND a.status='ENABLED'
              AND l.location_kind='STEEL_STORAGE' AND (l.deleted_at IS NULL OR l.lab_retired)
            ORDER BY a.code,l.operation_order,l.id
            """).params(s.company(),s.warehouse()).query((r,i)->new Slot(r.getLong(1),r.getLong(2),
            r.getLong(3),r.getString(4),r.getString(5),r.getInt(6),r.getInt(7),r.getString(8),
            r.getBoolean(9),r.getBoolean(10))).list();
    }

    Map<String,Layout> read(Scope s) {
        var result=new LinkedHashMap<String,Layout>();
        for(var p:slots(s)) {
            var layout=result.computeIfAbsent(p.area,k->new Layout(p.columns,p.flow,new ArrayList<>(),new ArrayList<>()));
            if(p.retired) layout.retired.add(p.code);
            else if(p.removable) layout.removable.add(p.code);
        }
        return result;
    }

    List<String> apply(Scope s,Change in) {
        if(in.area==null || !in.area.matches("SP-(0[1-9]|1[0-3])") || in.count<1 || in.count>60 ||
           in.columns<1 || in.columns>6 || in.flow==null || !Set.of("ROW","COLUMN","SNAKE").contains(in.flow)
           || in.remove==null) throw new IllegalArgumentException("请核对跨号、货位数量与排列方式");
        db.sql("""
            SELECT l.id FROM wms_location l JOIN wms_work_area a ON a.id=l.work_area_id
            WHERE l.company_id=? AND l.warehouse_id=? AND a.code=? AND l.location_kind='STEEL_STORAGE'
            ORDER BY l.id FOR UPDATE OF l
            """).params(s.company(),s.warehouse(),in.area).query(Long.class).list();
        var all=slots(s).stream().filter(p->in.area.equals(p.area)).toList();
        var active=all.stream().filter(p->!p.retired).toList();
        if(active.isEmpty()) throw new IllegalArgumentException("当前跨不存在或已停用");
        var first=active.get(0);
        int delta=in.count-active.size();
        var remove=active.stream().filter(p->p.removable && in.remove.contains(p.code)).toList();
        if(remove.size()!=Math.max(0,-delta) || remove.size()!=in.remove.size())
            throw new IllegalArgumentException("仅能撤下本跨未占用、未锁定且无业务关联的空位，请刷新核对");
        for(var p:remove) {
            db.sql("""
                UPDATE wms_location SET status='DELETED',lab_retired=true,deleted_at=now(),updated_at=now()
                WHERE id=?
                """).params(p.id).update();
        }
        var added=new ArrayList<String>();
        for(var p:all) {
            if(added.size()>=delta) break;
            if(!p.retired) continue;
            db.sql("""
                UPDATE wms_location SET status='ENABLED',lab_retired=false,deleted_at=NULL,updated_at=now()
                WHERE id=?
                """).params(p.id).update();
            added.add(p.code);
        }
        // 11～13 分别保留给转接、通道、禁放位置。
        int pos=Math.max(13,all.stream().mapToInt(Slot::pos).max().orElse(0));
        while(added.size()<delta) {
            String code=in.area.substring(3)+"-"+(++pos);
            db.sql("""
                INSERT INTO wms_location(company_id,warehouse_id,area_id,work_area_id,code,operation_order,
                    max_weight_kg,location_kind) VALUES (?,?,?,?,?,?,40000,'STEEL_STORAGE')
                """).params(s.company(),s.warehouse(),first.zone,first.areaId,code,pos).update();
            added.add(code);
        }
        db.sql("UPDATE wms_work_area SET lab_columns=?,lab_flow=? WHERE id=?")
            .params(in.columns,in.flow,first.areaId).update();
        return added;
    }
}
