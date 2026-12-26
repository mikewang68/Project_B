package com.bproject.ehm.processflow.psms;

import com.bproject.ehm.alarm.domain.model.*;
import com.bproject.ehm.caseflow.domain.model.*;
import com.bproject.ehm.maintenance.domain.model.*;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.processflow.ports.ProcessCheckRepository.Stored;
import com.bproject.ehm.shared.error.DomainConflictException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;
import static com.bproject.ehm.processflow.psms.PsmsContract.*;
import static com.bproject.ehm.processflow.psms.PsmsAvailability.missing;

@Service @Profile("server")
@ConditionalOnProperty(name="ehm.psms.enabled",havingValue="true")
public class PsmsExchange {
    private final OpenGaussJsonStore db;
    private final PsmsAvailability availability;
    private final Environment env;
    static final String OUT="psms-outbox";
    record Event(Object command,String operator,Instant createdAt){}
    record Conflict(String key,Object rejected,String operator,Instant at){}
    static class Collision extends DomainConflictException {
        Collision(){super("同号异文，已保留原记录和冲突凭据");}
    }
    public PsmsExchange(OpenGaussJsonStore db,PsmsAvailability availability,Environment env){
        this.db=db;this.availability=availability;this.env=env;
    }

    private void same(String key,Object a,Object b,String actor){
        if(a.equals(b))return;
        db.save("psms-conflict",UUID.randomUUID().toString(),new Conflict(key,b,actor,Instant.now()));
        throw new Collision();
    }
    private Actual actual(String eventId){
        return db.find("psms-actual",id(eventId),Actual.class).orElseThrow(PsmsAvailability::missing);
    }
    @Transactional(noRollbackFor=Collision.class)
    public Receipt performance(Performance p,String actor){
        id(p.eventId());id(p.taskId());id(p.evidenceRef());
        if((p.assetCode()==null)==(p.siloCode()==null)||p.node()==null||p.startedAt()==null||p.endedAt()==null
                ||p.startedAt().isAfter(p.endedAt())||p.endedAt().isAfter(Instant.now())
                ||p.quantity()==null||p.quantity().signum()<0||p.quantity().precision()>20||Math.abs((long)p.quantity().scale())>6
                ||p.unit()==null||!p.unit().matches("[\\p{L}0-9³%/]{1,16}"))throw new IllegalArgumentException();
        var normalized=p.withNormalizedQuantity();
        db.lockAggregate("asset",id(p.device()));
        var old=db.find("psms-actual",p.eventId(),Actual.class);
        if(old.isPresent()){
            same("PSMS:"+p.eventId(),old.get().performance().withNormalizedQuantity(),normalized,actor);
            return old.get().receipt();
        }
        var a=availability.asset(p.device(),null);
        if(p.siloCode()!=null&&!Set.of("SILO","筒仓","粉煤灰筒仓","水泥筒仓","粉料筒仓").contains(a.type()))
            throw new IllegalArgumentException();
        var receipt=new Receipt("R-"+UUID.randomUUID(),p.eventId(),p.taskId(),Instant.now(),"RECEIVED");
        db.saveVersioned("psms-actual",p.eventId(),new Actual(normalized,receipt),0);
        db.save("psms-actor","PSMS:"+p.eventId(),new Event(normalized,actor,receipt.receivedAt()));
        return receipt;
    }
    private Message emit(Message event,Object command,String actor){
        db.saveVersioned(OUT,event.eventId(),event,0);
        db.save("psms-actor","EHMS:"+event.eventId(),new Event(command,actor,Instant.now()));
        if(event.taskId()!=null)db.save("psms-task-event",event.taskId()+"/"+event.eventId(),event);
        return event;
    }
    @Transactional(noRollbackFor=Collision.class)
    public Message review(Review r,String actor){
        id(r.eventId());id(r.performanceEventId());
        if(r.checkId()==null||!r.checkId().matches("(STEEL|POWDER):[a-f0-9]{64}:[A-Za-z0-9._-]{8,80}"))
            throw new IllegalArgumentException();
        String key="R-"+r.eventId();
        db.lockAggregate("psms-actual",r.performanceEventId());
        var old=db.find("psms-review",key,Review.class);
        if(old.isPresent()){
            same(key,old.get(),r,actor);return db.find(OUT,key,Message.class).orElseThrow();
        }
        var actual=actual(r.performanceEventId());
        var p=actual.performance();
        var check=db.find("process-check-result",r.checkId(),Stored.class).orElseThrow(PsmsAvailability::missing).result();
        if(!p.taskId().equals(check.taskRef())||!p.device().equals(check.assetCode())||p.node()!=check.node()
                ||!r.areaCode().equals(check.regionId())||check.recordedAt().isBefore(p.endedAt()))
            throw new DomainConflictException("任务、设备、工序、区域或核查时间不匹配");
        Instant until=check.evidence().isEmpty()||check.evidence().stream().anyMatch(e->e.validUntil()==null)
                ?null:check.evidence().stream().map(e->e.validUntil()).min(Instant::compareTo).orElse(null);
        long seconds=env.getProperty("ehm.psms.review-seconds",Long.class,0L);
        if(seconds<=0)until=null;
        else if(until!=null&&until.isAfter(check.recordedAt().plusSeconds(seconds)))until=check.recordedAt().plusSeconds(seconds);
        boolean usable=until!=null&&until.isAfter(Instant.now())&&check.evidence().stream().allMatch(e->
                "GOOD".equals(e.quality())&&e.sourceTimestamp()!=null&&!e.sourceTimestamp().isAfter(check.recordedAt()))
                &&check.reasonCodes().stream().allMatch(x->x.name().equals("EXTERNAL_TASK_NOT_VERIFIED"));
        db.saveVersioned("psms-review",key,r,0);
        return emit(new Message("EHMS","review",key,r.areaCode(),p.taskId(),p.eventId(),actual.receipt().receiptId(),
                p.node().name(),p.device(),null,null,null,"MATCHED",null,
                usable?check.status().name():"PENDING_REVIEW",check.recordedAt(),until,List.of(check.id(),p.evidenceRef()),true),r,actor);
    }

    @Transactional(noRollbackFor=Collision.class)
    public Message registerFault(Fault fault,String actor){
        String key="F-"+id(fault.faultId());
        db.lockAggregate("alarm",fault.faultId());
        var old=db.find("psms-fault",key,Fault.class);
        if(old.isPresent()){
            same(key,old.get(),fault,actor);return db.find(OUT,key,Message.class).orElseThrow();
        }
        Alarm alarm=db.find("alarm",fault.faultId(),Alarm.class).orElseThrow(PsmsAvailability::missing);
        MaintenanceCase c=db.find("maintenance-case",fault.faultId(),MaintenanceCase.class).orElseThrow(PsmsAvailability::missing);
        if(!alarm.deviceCode().equals(c.deviceCode())||!alarm.alarmNo().equals(c.alarmNo())
                ||Set.of(AlarmStatus.INVALID,AlarmStatus.SUPPRESSED,AlarmStatus.CLOSED).contains(alarm.status())
                ||c.evidence().isEmpty()||c.diagnoses().isEmpty())
            throw new DomainConflictException("需要同设备未关闭的有效告警、处置档案、证据及人工诊断");
        availability.asset(c.deviceCode(),null);
        var a=fault.performanceEventId()==null?null:actual(fault.performanceEventId());
        var p=a==null?null:a.performance();
        if(p!=null&&(!p.device().equals(c.deviceCode())||alarm.occurredAt().isBefore(p.startedAt())
                ||alarm.occurredAt().isAfter(p.endedAt())))throw new DomainConflictException("实绩设备或工序时间与故障不匹配");
        var order=linked(c);
        var refs=new ArrayList<String>();
        refs.add(c.alarmNo());refs.add(c.diagnoses().get(c.diagnoses().size()-1).diagnosisId());
        String part=db.find("component",Objects.toString(c.component(),""),com.bproject.ehm.asset.domain.model.Component.class)
                .filter(v->c.deviceCode().equals(v.assetCode())).map(v->v.code()).orElse(null);
        db.saveVersioned("psms-fault",key,fault,0);
        db.save("psms-asset-fault",alarm.deviceCode()+"/"+key,fault);
        return emit(new Message("EHMS","faultNotice",key,fault.areaCode(),p==null?null:p.taskId(),
                fault.performanceEventId(),a==null?null:a.receipt().receiptId(),p==null?null:p.node().name(),
                alarm.deviceCode(),part,alarm.alarmNo(),alarm.level(),p==null?"UNMATCHED":"MATCHED",
                order==null?null:order.orderNo(),null,alarm.occurredAt(),null,refs,true),fault,actor);
    }
    private WorkOrder linked(MaintenanceCase c){
        if(c.workOrderNo()==null)return null;
        return db.find("work-order",c.workOrderNo(),WorkOrder.class)
                .filter(w->w.deviceCode().equals(c.deviceCode())&&w.source().equals(c.alarmNo()))
                .orElseThrow(()->new DomainConflictException("故障与维修单关联不一致"));
    }

    public List<Recheck> recheck(String taskId,String faultId){
        if((taskId==null)==(faultId==null))throw new IllegalArgumentException();
        var list=taskId==null?List.of(db.find(OUT,"F-"+id(faultId),Message.class).orElseThrow(PsmsAvailability::missing))
                :db.findByIdPrefix("psms-task-event",id(taskId)+"/F-",Message.class);
        if(list.isEmpty())throw missing();
        return list.stream().map(this::evidence).toList();
    }

    private Recheck evidence(Message event){
        var c=db.find("maintenance-case",event.faultId(),MaintenanceCase.class)
                .filter(v->v.deviceCode().equals(event.assetCode())).orElseThrow(PsmsAvailability::missing);
        var w=linked(c);
        var auth=c.evidence().stream().filter(e->"RECOVERY_DECISION".equals(e.type())&&w!=null
                &&w.orderNo().equals(e.sourceRef())).reduce((a,b)->b).orElse(null);
        var tests=c.retests().stream().map(t->new TestResult(t.retestId(),t.pointCode(),t.testedAt(),t.passed())).toList();
        var scope=c.executionRecords().stream().map(ExecutionRecord::recordId).toList();
        // The lifetime may only be set by a signed deployment agreement, never by the caller.
        long seconds=env.getProperty("ehm.psms.retest-seconds",Long.class,0L);
        var last=tests.stream().map(TestResult::testedAt).max(Instant::compareTo).orElse(null);
        Instant until=null;
        if(seconds>0&&last!=null&&!scope.isEmpty()){
            Instant start=c.executionRecords().get(c.executionRecords().size()-1).executedAt();
            var latest=new HashMap<String,TestResult>();
            for(var t:tests)if(!t.testedAt().isBefore(start))latest.put(t.pointCode(),t);
            if(!latest.isEmpty()&&latest.values().stream().allMatch(TestResult::passed))
                until=latest.values().stream().map(TestResult::testedAt).min(Instant::compareTo).orElseThrow().plusSeconds(seconds);
        }
        boolean signed=auth!=null&&w.status()==WorkOrderStatus.CLOSED&&c.status()==CaseStatus.CLOSED
                &&last!=null&&!last.isAfter(auth.capturedAt())&&!auth.capturedAt().isAfter(Instant.now())
                &&"AVAILABLE".equals(auth.title())&&c.evidence().stream().anyMatch(e->"RETEST_PLAN".equals(e.type()));
        String quality=!signed||until==null?"UNKNOWN":until.isAfter(Instant.now())?"VALID":"STALE";
        return new Recheck(event,c.workOrderNo(),w==null?null:w.status().name(),scope,tests,
                auth==null?"PENDING_REVIEW":auth.title(),auth==null?null:auth.capturedAt(),
                auth==null?null:c.alarmNo()+":RECOVERY_DECISION",until,quality,true);
    }
}
