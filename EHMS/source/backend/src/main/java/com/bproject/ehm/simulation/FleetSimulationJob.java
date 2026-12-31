package com.bproject.ehm.simulation;

import com.bproject.ehm.alarm.domain.model.*;
import com.bproject.ehm.asset.domain.model.*;
import com.bproject.ehm.caseflow.domain.model.*;
import com.bproject.ehm.health.domain.model.*;
import com.bproject.ehm.maintenance.domain.model.*;
import com.bproject.ehm.monitoring.domain.model.DeviceSnapshot;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.ProjectContext;
import com.bproject.ehm.workbench.domain.model.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Server-side schedule; one atomic scoped batch updates the shared business projections. */
@Service @Profile("server")
@ConditionalOnProperty(name="ehm.fleet-simulation.enabled",havingValue="true")
public class FleetSimulationJob {
    public static final String TEAM="模拟运维班", ACTOR="站场运行模拟器";
    static final String PREFIX="FSIM-", CURSOR="fleet-sim-cursor";
    static final int REVISION=2;
    static final List<String> REGIONS=List.of("SHEN_TIE","WUHAN_TIE","XIZANG_TIE");
    private final OpenGaussJsonStore store;
    private final TransactionTemplate transaction;
    private volatile Instant lastCompleted;

    public FleetSimulationJob(OpenGaussJsonStore store,TransactionTemplate transaction){
        this.store=store;this.transaction=transaction;
    }

    record Cursor(long slot,long day,int historyDays,int devices,int points,Instant committedAt,int revision) {}

    @Scheduled(initialDelayString="${ehm.fleet-simulation.initial-delay-ms:45000}",
               fixedDelayString="${ehm.fleet-simulation.scan-delay-ms:60000}")
    public void tick(){tick(Instant.now());}

    void tick(Instant now){
        if(lastCompleted!=null&&lastCompleted.getEpochSecond()/900==now.getEpochSecond()/900)return;
        boolean all=true;
        for(String region:REGIONS){
            try(var project=ProjectContext.bind(SimulationRunScope.PROJECT);var scope=SimulationRunScope.bindFleet(region)){
                var receipt=transaction.execute(status->advance(region,now));
                if(receipt!=null)org.slf4j.LoggerFactory.getLogger(getClass()).info(
                        "EHMS_FLEET_SIM_COMMITTED region={} devices={} points={} historyDays={} slot={}",
                        region,receipt.devices(),receipt.points(),receipt.historyDays(),receipt.slot());
            }catch(Exception e){
                all=false;
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("EHMS_FLEET_SIM_FAILED region={} cause={}",
                        region,e.getClass().getSimpleName());
            }
        }
        if(all)lastCompleted=now;
    }

    Cursor advance(String region,Instant now){
        long slot=now.getEpochSecond()/900, day=FleetSyntheticData.day(now);
        var previous=store.find(CURSOR,"latest",Cursor.class).orElse(null);
        if(previous!=null){
            store.lockAggregate(CURSOR,"latest");
            previous=store.find(CURSOR,"latest",Cursor.class).orElseThrow();
            if(previous.slot()>=slot&&previous.revision()==REVISION)return null;
        }

        var definitions=store.findAll("measurement-point",MeasurementPoint.class).stream()
                .filter(p->!p.archived()).collect(Collectors.groupingBy(MeasurementPoint::assetCode));
        var priorSnapshots=store.findAll("device-snapshot",DeviceSnapshot.class).stream()
                .collect(Collectors.groupingBy(DeviceSnapshot::deviceCode));
        var assets=store.findAll("asset",Asset.class).stream().filter(a->!a.archived()&&FleetSyntheticData.seedable(a.code()))
                .filter(a->priorSnapshots.getOrDefault(a.code(),List.of()).size()<=1)
                // Any active field definition makes the asset ineligible, including after commissioning.
                .filter(a->definitions.getOrDefault(a.code(),List.of()).stream()
                        .noneMatch(p->p.enabled()&&!FleetSyntheticData.simulatedPoint(p)))
                .sorted(Comparator.comparing(Asset::code)).toList();
        if(assets.isEmpty())return null;
        var existingAlarms=store.findAll("alarm",Alarm.class).stream().filter(a->owns(a.alarmNo()))
                .collect(Collectors.groupingBy(Alarm::deviceCode));
        var work=store.findAll("work-order",WorkOrder.class).stream().filter(w->owns(w.orderNo())&&active(w.status()))
                .map(WorkOrder::deviceCode).collect(Collectors.toSet());
        var inspections=store.findAll("inspection-task",InspectionTask.class).stream()
                .filter(x->owns(x.taskNo())&&(x.status()==InspectionTaskStatus.PLANNED||x.status()==InspectionTaskStatus.IN_PROGRESS))
                .map(InspectionTask::planId).collect(Collectors.toSet());
        var plans=store.findAll("maintenance-plan",MaintenancePlan.class).stream().filter(x->owns(x.planId()))
                .collect(Collectors.toMap(MaintenancePlan::planId,Function.identity(),(a,b)->a));
        boolean firstDay=previous==null||day!=previous.day();
        boolean schemaChanged=previous!=null&&previous.revision()!=REVISION;
        int oldHistory=previous==null||schemaChanged?0:previous.historyDays();
        int goal=Math.min(FleetSyntheticData.HISTORY_DAYS,oldHistory+7), count=0;
        var fill=new TreeSet<Long>();
        for(int offset=oldHistory+1;offset<=goal;offset++)fill.add(day-offset);
        if(previous!=null)for(long d=Math.max(previous.day()+1,day-FleetSyntheticData.HISTORY_DAYS);d<day;d++)fill.add(d);
        var frames=new LinkedHashMap<String,FleetSyntheticData.Frame>();
        var present=store.findAll(FleetSyntheticData.CURRENT,FleetSyntheticData.Frame.class).stream()
                .map(FleetSyntheticData.Frame::asset).collect(Collectors.toSet());
        for(var a:assets){
            var points=definitions.getOrDefault(a.code(),List.of()).stream().filter(FleetSyntheticData::simulatedPoint)
                    .sorted(Comparator.comparing(MeasurementPoint::code)).toList();
            count+=points.size();
            var frame=FleetScenario.at(region,a.code(),points,now);
            frames.put(a.code(),frame);
            for(long past:fill){
                var history=new TreeMap<Long,FleetSyntheticData.Frame>();
                for(int h:List.of(2,8,14,20)){
                    var time=LocalDate.ofEpochDay(past).atTime(h,0).atZone(FleetSyntheticData.ZONE).toInstant();
                    history.put(time.getEpochSecond(),FleetScenario.at(region,a.code(),points,time));
                }
                String key=FleetSyntheticData.key(a.code(),past);
                if(store.find(FleetSyntheticData.DAY,key,FleetSyntheticData.Archive.class).filter(x->x.day()==past
                        && x.frames().values().stream().allMatch(f->f.values().keySet().equals(history.firstEntry().getValue().values().keySet()))).isEmpty())
                    store.save(FleetSyntheticData.DAY,key,new FleetSyntheticData.Archive(past,history));
            }
            archiveToday(frame,day,slot);
            store.save(FleetSyntheticData.CURRENT,a.code(),frame);
            snapshot(a,points,frame,now);
            var alarm=upsertAlarm(a,points,frame,day,now,existingAlarms.getOrDefault(a.code(),List.of()));
            if(firstDay||!present.contains(a.code())){
                assessment(a,points,frame,day,now);
                if(alarm!=null&&frame.state().equals("FAULT")&&!work.contains(a.code())){
                    order(a,day,alarm,now);
                    work.add(a.code());
                }
                plan(a,points,now,day,inspections,plans);
            }
        }
        if(firstDay){
            int start=Math.floorMod(day,assets.size());
            for(int i=0;i<assets.size();i++){
                var regular=assets.get((start+i)%assets.size());
                if(!work.contains(regular.code())){order(regular,day,null,now);break;}
            }
            handover(region,day,frameCount(frames),now);
        }
        var result=new Cursor(slot,day,goal,assets.size(),count,now,REVISION);
        store.save(CURSOR,"latest",result);
        return result;
    }

    private void archiveToday(FleetSyntheticData.Frame frame,long day,long slot){
        String key=FleetSyntheticData.key(frame.asset(),day);
        var archive=store.find(FleetSyntheticData.DAY,key,FleetSyntheticData.Archive.class)
                .filter(x->x.day()==day).orElse(null);
        // Fixed hourly slot keys keep the long-term per-device history bounded.
        var archiveFrames=archive==null?new TreeMap<Long,FleetSyntheticData.Frame>():new TreeMap<>(archive.frames());
        archiveFrames.put(slot/4,frame);
        store.save(FleetSyntheticData.DAY,key,new FleetSyntheticData.Archive(day,archiveFrames));
    }

    private void snapshot(Asset a,List<MeasurementPoint> points,FleetSyntheticData.Frame frame,Instant now){
        String condition=frame.state().equals("STOPPED")?"停机":"运行";
        String tone=switch(frame.state()){case "FAULT"->"critical";case "WARNING"->"warn";case "STOPPED"->"offline";default->"good";};
        String risk=switch(frame.state()){case "FAULT"->"异常";case "WARNING"->"关注";case "STOPPED"->"计划停运";default->"健康";};
        store.save("device-snapshot",a.code(),DeviceSnapshot.initial(a.code(),condition,frame.score(),risk,tone,frame.availability(),
                FleetSyntheticData.LABEL,frame.reason(),reading(points,frame,"℃","°C"),reading(points,frame,"mm/s"),
                reading(points,frame,"A"),null,now));
    }

    private Double reading(List<MeasurementPoint> points,FleetSyntheticData.Frame frame,String... units){
        var set=Set.of(units);
        return points.stream().filter(p->set.contains(p.unit())).map(p->frame.values().get(p.code())).filter(Objects::nonNull)
                .findFirst().orElse(null);
    }

    private String upsertAlarm(Asset a,List<MeasurementPoint> points,FleetSyntheticData.Frame frame,long day,Instant now,List<Alarm> prior){
        boolean abnormal=frame.state().equals("FAULT")||frame.state().equals("WARNING");
        String id=PREFIX+"AL-"+day+"-"+a.code();
        for(var old:prior){
            if(!id.equals(old.alarmNo())&&old.status()==AlarmStatus.NEW&&FleetSyntheticData.METHOD.equals(old.triggerMethod())){
                var cleared=old.acknowledge(ACTOR,now).close(ACTOR,"[模拟]上一模拟周期结束，不代表现场复机",now);
                store.save("alarm",old.alarmNo(),cleared);
                store.find("user-task",old.alarmNo()+"-TODO",UserTask.class).filter(t->"OPEN".equals(t.status()))
                        .ifPresent(t->store.save("user-task",t.taskNo(),t.complete("模拟周期结束",now)));
            }
        }
        if(!abnormal)return null;
        var already=prior.stream().filter(p->p.alarmNo().equals(id)).findFirst().orElse(null);
        if(already!=null)return already.status()==AlarmStatus.NEW?id:null;
        var p=points.stream().filter(point->point.code().equals(frame.causePoint())).findFirst().orElse(null);
        boolean fault=frame.state().equals("FAULT");
        String component=p==null?"模拟设备工况":p.componentCode();
        String summary="[模拟] "+frame.reason()+(p==null?"":" · "+p.name()+" "+frame.values().get(p.code())+" "+p.unit());
        store.save("alarm",id,new Alarm(id,a.code(),a.name(),component,fault?"L1 严重":"L2 警告",fault?"critical":"warn",
                summary,AlarmStatus.NEW,"待人工核查",FleetSyntheticData.METHOD,now,null,null,TEAM,List.of(),null));
        store.save("maintenance-case",id,MaintenanceCase.open(id,a.code(),a.name(),component,fault?"L1":"L2",summary,
                List.of(new EvidenceItem("SIMULATION","模拟工况与采样",summary,p==null?a.code():p.code(),now)),now).withVersion(1L));
        task(id+"-TODO","ALARM",id,a.code(),"告警核查",summary,now);
        return id;
    }

    private void assessment(Asset a,List<MeasurementPoint> points,FleetSyntheticData.Frame f,long day,Instant now){
        if(f.score()==null||points.isEmpty())return;
        String key=PREFIX+"H-"+day+"-"+a.code();
        if(store.find("health-assessment",key,HealthAssessment.class).isPresent())return;
        var p=points.stream().filter(x->x.code().equals(f.causePoint())).findFirst().orElse(null);
        List<HealthFactor> factors=p==null?List.of():List.of(new HealthFactor(p.code(),p.metric(),f.values().get(p.code()),p.unit(),null,0,
                100-f.score(),"站场模拟场景，未标定现场阈值"));
        store.save("health-assessment",key,HealthAssessment.completed(key,a.code(),a.name(),f.score(),60,
                FleetSyntheticData.METHOD,"FSIM-1","FSIM-1",f.availability(),factors,
                RulPrediction.unavailable("模拟不预测实物剩余寿命"),List.of("模拟证据，不用于作业许可、联锁、复机或现场诊断"),
                now.minusSeconds(86400),now,LocalDate.ofEpochDay(day+1).atStartOfDay(FleetSyntheticData.ZONE).toInstant()));
    }

    private void order(Asset a,long day,String source,Instant now){
        String id=PREFIX+"WO-"+day+"-"+a.code();
        if(store.find("work-order",id,WorkOrder.class).isPresent())return;
        String reason=source==null?"周期保养":"模拟故障核查";
        String detail="[模拟] 核对 "+a.name()+" 的部件、质量与近期趋势，必要时安排停机检查；待人工审批，不下发控制。";
        store.save("work-order",id,WorkOrder.create(id,a.code(),a.name(),"[模拟] "+reason,source==null?"P2 中":"P1 高",
                TEAM,source==null?"模拟周期计划":source,detail,"模拟生产日",ACTOR,now));
        task(id+"-TODO","WORK_ORDER",id,a.code(),"工单审批",detail,now);
    }

    private void plan(Asset a,List<MeasurementPoint> points,Instant now,long day,Set<String> pending,
                      Map<String,MaintenancePlan> plans){
        if(points.isEmpty())return;
        String id=PREFIX+"PLAN-"+a.code();
        var plan=plans.get(id);
        if(plan==null){
            var p=points.get(0);
            var checklist=List.of(new InspectionTemplateItem("VISUAL","部件巡检","外观及紧固检查","记录异常","—",true),
                    new InspectionTemplateItem("SIM-READ",p.name(),"核查模拟趋势 "+p.code(),"核对当前工况",p.unit(),true));
            plan=MaintenancePlan.create(id,a.code(),a.name(),p.componentCode(),"[模拟] "+a.name()+" 运行巡检","PERIODIC",
                    7,"按7个模拟生产日巡检，结果需人工确认",checklist,TEAM,now,now);
        }
        if(!plan.enabled()||pending.contains(id)||plan.nextDueAt().isAfter(now))return;
        String task=PREFIX+"IN-"+day+"-"+a.code();
        if(store.find("inspection-task",task,InspectionTask.class).isPresent())return;
        store.save("inspection-task",task,InspectionTask.create(task,plan,now,TEAM,now));
        store.save("maintenance-plan",id,plan.markGenerated(now));
    }

    private void task(String id,String type,String source,String asset,String name,String desc,Instant now){
        store.save("user-task",id,UserTask.create(id,name,type,source,"[模拟] "+name,desc,asset,TEAM,TEAM,"P2 中",
                now.plusSeconds(86400),now));
    }

    private void handover(String region,long day,String counts,Instant now){
        String id=PREFIX+"HANDOVER-"+region+"-"+day;
        if(store.find("shift-handover",id,ShiftHandover.class).isPresent())return;
        store.save("shift-handover",id,ShiftHandover.create(id,LocalDate.ofEpochDay(day),"前一模拟生产日","当前模拟生产日",
                "模拟交班岗","模拟接班岗","[模拟] 本区域投运设备工况："+counts,List.of(),List.of(),List.of(),
                "待人工核对，不生成现场签收",now));
    }

    private String frameCount(Map<String,FleetSyntheticData.Frame> frames){
        return frames.values().stream().collect(Collectors.groupingBy(FleetSyntheticData.Frame::state,TreeMap::new,Collectors.counting())).toString();
    }
    private static boolean owns(String id){return id!=null&&id.startsWith(PREFIX);}
    private static boolean active(WorkOrderStatus status){return status!=WorkOrderStatus.CANCELLED&&status!=WorkOrderStatus.CLOSED;}
}
