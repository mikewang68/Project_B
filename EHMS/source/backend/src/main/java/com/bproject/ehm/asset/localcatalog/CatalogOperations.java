package com.bproject.ehm.asset.localcatalog;

import com.bproject.ehm.alarm.domain.model.*;
import com.bproject.ehm.asset.domain.model.*;
import com.bproject.ehm.caseflow.domain.model.*;
import com.bproject.ehm.maintenance.domain.model.*;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.reliability.domain.model.FailureMode;
import com.bproject.ehm.workbench.domain.model.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Local H2 only. Runs inside the catalog tick transaction, without field or remote clients. */
final class CatalogOperations {
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private static final String TEAM="模拟运维班";
    private final OpenGaussJsonStore store;
    record Cursor(long day, long shift, long window, int devices) {}
    CatalogOperations(OpenGaussJsonStore store){this.store=store;}

    Optional<String> advance(Map<String,List<MeasurementPoint>> devices,Map<String,CatalogSimulation.Tick> frames,Instant now){
        if(devices.isEmpty())return Optional.empty();
        var today=now.atZone(ZONE).toLocalDate();
        long day=today.toEpochDay(), shift=day*2+now.atZone(ZONE).getHour()/12, window=now.getEpochSecond()/1800;
        var old=store.find("catalog-ops","cursor",Cursor.class).orElse(null);
        if(old==null||old.day()!=day||old.devices()!=devices.size()||old.window()!=window){
            var assets=new TreeMap<String,Asset>();
            for(var a:store.findAll("asset",Asset.class))if(devices.containsKey(a.code()))assets.put(a.code(),a);
            if(old==null)dictionary(now);
            inspect(assets,devices,now,today);
            // Seven local dates including today. Never replay unseen alarms or handovers.
            for(long d=old==null?day:Math.max(old.day()+1,day-6);d<=day;d++){
                var date=LocalDate.ofEpochDay(d);
                for(String line:List.of("P","S")){
                    var pool=assets.keySet().stream().filter(c->c.startsWith("CAT-"+line)).toList();
                    if(pool.isEmpty())continue;
                    String code=pool.get(Math.floorMod(d,pool.size()));
                    daily(assets.get(code),devices.get(code),date,now);
                }
            }
            var triggered=alarm(assets,devices,frames,window,now);
            if(old==null||old.shift()!=shift)handover(shift,today,now);
            store.save("catalog-ops","cursor",new Cursor(day,shift,window,devices.size()));
            return triggered;
        }
        return Optional.empty();
    }

    private Optional<String> alarm(Map<String,Asset> assets,Map<String,List<MeasurementPoint>> devices,
                       Map<String,CatalogSimulation.Tick> frames,long window,Instant now){
        var s=CatalogSignals.scenario(now.getEpochSecond()/60);
        String code=s.point().substring(0,10), id="CSIM-AL-"+window;
        if(!devices.containsKey(code)||store.find("alarm",id,Alarm.class).isPresent())return Optional.empty();
        var p=devices.get(code).stream().filter(x->x.code().equals(s.point())&&x.unit().equals(s.unit())).findFirst().orElse(null);
        if(p==null)return Optional.empty();
        var tick=frames.get(code);
        Double value=tick.values().get(p.code());
        if(value==null||value<=s.limit())return Optional.empty();
        String name=assets.get(code).name();
        String description="[模拟] "+s.symptom()+" · "+p.code()+" "+value+p.unit()+" > 示例限值 "+s.limit()+p.unit();
        var at=Instant.ofEpochSecond(tick.at());
        store.save("alarm",id,new Alarm(id,code,name,p.componentCode(),"L2 警告","warn",description,
                AlarmStatus.NEW,"待核查","模拟测点越限",at,null,null,TEAM,List.of(),null));
        store.save("maintenance-case",id,MaintenanceCase.open(id,code,name,p.componentCode(),"L2",description,
                List.of(new EvidenceItem("SIMULATION",p.name(),description,p.code(),at)),now).withVersion(1L));
        todo(id,"ALARM",code,"告警核查",name,description,now,now.plusSeconds(3600));
        return Optional.of(code);
    }

    private void daily(Asset asset,List<MeasurementPoint> points,LocalDate day,Instant now){
        String code=asset.code(),id="CSIM-WO-"+day.format(DateTimeFormatter.BASIC_ISO_DATE)+"-"+code.charAt(4);
        if(store.find("work-order",id,WorkOrder.class).isPresent())return;
        var p=representative(points);
        var at=day.equals(now.atZone(ZONE).toLocalDate())?now:day.atStartOfDay(ZONE).toInstant();
        String desc="[模拟] "+day+" 核查 "+p.componentCode()+"，检查外观与连接，记录 "+p.name()+"（"+p.code()+"，"+p.unit()+"）并复测。"
                +(at.equals(now)?"":"停机补建。");
        store.save("work-order",id,WorkOrder.create(id,code,asset.name(),"[模拟] "+asset.name()+" · 日常预防性维护",
                "P2 中",TEAM,"模拟周期计划",desc,day+" 当班","本地模拟调度",at));
        todo(id,"WORK_ORDER",code,"工单审批",asset.name(),desc,at,day.plusDays(1).atStartOfDay(ZONE).toInstant());
    }

    private void todo(String id,String type,String code,String action,String name,String desc,Instant now,Instant due){
        store.save("catalog-sim-source",id,code);
        String task=id+"-TODO";
        store.save("user-task",task,UserTask.create(task,action,type,id,"[模拟] "+name+" · "+action,desc,code,TEAM,TEAM,"P2 中",due,now));
    }
    private MeasurementPoint representative(List<MeasurementPoint> points){
        return points.stream().min(Comparator.comparing((MeasurementPoint p)->p.unit().equals("状态"))
                .thenComparing(MeasurementPoint::code)).orElseThrow();
    }

    private void inspect(Map<String,Asset> assets,Map<String,List<MeasurementPoint>> devices,Instant now,LocalDate today){
        var pending=new HashSet<String>();
        for(var t:store.findAll("inspection-task",InspectionTask.class))
            if(t.status()==InspectionTaskStatus.PLANNED||t.status()==InspectionTaskStatus.IN_PROGRESS)pending.add(t.planId());
        var plans=new HashMap<String,MaintenancePlan>();
        for(var plan:store.findAll("maintenance-plan",MaintenancePlan.class))plans.put(plan.planId(),plan);
        for(var a:assets.values()){
            String id="CSIM-PLAN-"+a.code();
            var plan=plans.get(id);
            if(plan==null){
                var point=representative(devices.get(a.code()));
                var checklist=List.of(new InspectionTemplateItem("VISUAL","外观和连接","目视核查","无松动、破损","—",true),
                        new InspectionTemplateItem("READING",point.name(),"核对模拟读数 "+point.code(),"读数与当班工况相符",point.unit(),true));
                plan=MaintenancePlan.create(id,a.code(),a.name(),point.componentCode(),"[模拟] "+a.name()+" 巡检",
                        "PERIODIC",1,"每日到期，未完成不重复派发",checklist,TEAM,now,now);
            }
            if(!plan.enabled()||pending.contains(id)||plan.nextDueAt().isAfter(now))continue;
            String task="CSIM-IN-"+today+"-"+a.code();
            if(store.find("inspection-task",task,InspectionTask.class).isPresent())continue;
            store.save("inspection-task",task,InspectionTask.create(task,plan,now,TEAM,now));
            store.save("maintenance-plan",id,plan.markGenerated(now));
        }
    }
    private void handover(long shift,LocalDate day,Instant now){
        String id="CSIM-SHIFT-"+shift;
        if(store.find("shift-handover",id,ShiftHandover.class).isPresent())return;
        var risks=store.findAll("alarm",Alarm.class).stream().filter(a->a.alarmNo().startsWith("CSIM-")
                &&a.status()!=AlarmStatus.CLOSED&&a.status()!=AlarmStatus.INVALID&&a.status()!=AlarmStatus.SUPPRESSED)
                .sorted(Comparator.comparing(Alarm::occurredAt).reversed()).limit(20).map(a->a.alarmNo()+" "+a.summary()).toList();
        var pending=store.findAll("work-order",WorkOrder.class).stream().filter(w->w.orderNo().startsWith("CSIM-")
                &&w.status()!=WorkOrderStatus.CLOSED&&w.status()!=WorkOrderStatus.CANCELLED)
                .sorted(Comparator.comparing(WorkOrder::updatedAt).reversed()).limit(20).map(w->w.orderNo()+" "+w.title()+" "+w.status().label()).toList();
        String first="00–12 时班",second="12–24 时班";
        store.save("shift-handover",id,ShiftHandover.create(id,day,shift%2==0?second:first,shift%2==0?first:second,
                "模拟交班岗","模拟接班岗","[模拟] 班次开始时未结事项（各取最新20条）",risks,pending,List.of(),"待人工核对签收",now));
    }
    private void dictionary(Instant now){
        for(int i=0;i<4;i++){
            var s=CatalogSignals.scenario(i*30L);
            String type=s.point().split("-")[1], id="CSIM-FM-"+type;
            if(store.find("failure-mode",id,FailureMode.class).isPresent())continue;
            store.save("failure-mode",id,FailureMode.create(id,id,type,s.point().substring(11,s.point().lastIndexOf('-')),
                    "[模拟] "+s.symptom(),"设备运行异常风险","待人工核实",5,3,3,"模拟上限 "+s.limit()+s.unit(),
                    "核对工况、测点及趋势，按规程安排检查；评分仅用于演练",TEAM,now));
        }
    }
}
