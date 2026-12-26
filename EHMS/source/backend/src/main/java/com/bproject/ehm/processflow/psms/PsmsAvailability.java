package com.bproject.ehm.processflow.psms;

import com.bproject.ehm.asset.domain.model.*;
import com.bproject.ehm.maintenance.domain.model.*;
import com.bproject.ehm.maintenance.application.WorkOrderRepairService.Repair;
import com.bproject.ehm.caseflow.domain.model.MaintenanceCase;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.processflow.ports.ProcessPeerPorts.Fact;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.time.Instant;
import java.util.*;
import static com.bproject.ehm.processflow.psms.PsmsContract.*;

@Service @Profile("server")
@ConditionalOnProperty(name="ehm.psms.enabled",havingValue="true")
public class PsmsAvailability {
    private final OpenGaussJsonStore store;
    private final Environment env;
    private static final List<String> FIELDS=List.of("online","fault","occupied","maintenance");
    public PsmsAvailability(OpenGaussJsonStore store,Environment env){this.store=store;this.env=env;}

    Asset asset(String code,String part){
        var a=store.find("asset",id(code),Asset.class).filter(v->!v.archived()&&code.equals(v.code())).orElseThrow(PsmsAvailability::missing);
        if(part!=null)store.find("component",id(part),Component.class)
                .filter(c->!c.archived()&&code.equals(c.assetCode())&&part.equals(c.code())).orElseThrow(PsmsAvailability::missing);
        return a;
    }
    static ResponseStatusException missing(){return new ResponseStatusException(HttpStatus.NOT_FOUND,"记录不存在或已归档");}

    // No wire command for state overrides. Only an approved EHMS source adapter may supply facts.
    public record Observation(String assetCode,String componentCode,String field,Fact<Boolean> fact){}
    private String key(String code,String part,String field){
        return code+"/"+(part==null?"":part)+"/"+field;
    }
    private boolean trusted(String field,Fact<Boolean> f){
        return !f.simulated()&&f.source().equals(env.getProperty("ehm.psms.sources."+field));
    }
    @Transactional
    public void observe(Observation next){
        var f=next.fact();
        if(!FIELDS.contains(next.field())||!trusted(next.field(),f)||f.sourceTime()==null)
            throw new IllegalArgumentException();
        id(f.evidenceRef());
        var code=next.assetCode();
        store.lockAggregate("asset",id(code));
        asset(code,next.componentCode());
        String key=key(code,next.componentCode(),next.field());
        var old=store.find("psms-observation",key,Observation.class);
        if(old.isPresent()){
            var prior=old.get().fact();
            if(f.sourceTime().isBefore(prior.sourceTime())||prior.equals(f))return;
            if(f.sourceTime().equals(prior.sourceTime())){
                f=new Fact<>(null,com.bproject.ehm.processflow.ports.ProcessPeerPorts.Quality.CONFLICT,
                        f.source(),f.sourceTime(),f.validUntil(),f.evidenceRef(),false);
                next=new Observation(code,next.componentCode(),next.field(),f);
            }
        }
        store.save("psms-observation",key,next);
    }
    private Signal signal(String code,String part,String field,Instant now){
        // Asset-wide occupancy and maintenance restrictions also apply to its components.
        String scope=Set.of("occupied","maintenance").contains(field)?null:part;
        var obs=store.find("psms-observation",key(code,scope,field),Observation.class).orElse(null);
        if(obs==null)return new Signal(null,"UNKNOWN","NO_AUTHORITY_RECORD",null,null,null,null);
        var f=obs.fact();
        String reason=!trusted(field,f)?"SOURCE_NOT_APPROVED":f.sourceTime()==null||f.sourceTime().isAfter(now)?"INVALID_TIME":
                f.validUntil()==null?"NO_EXPIRY":!f.validUntil().isAfter(now)?"EXPIRED":
                !f.isCurrent(now)?"QUALITY_"+f.quality():null;
        return new Signal(reason==null?f.value():null,reason==null?"VALID":"EXPIRED".equals(reason)?"STALE":"UNKNOWN",
                reason,f.source(),f.sourceTime(),f.validUntil(),f.evidenceRef());
    }

    private boolean restricts(WorkOrder order){
        if(Set.of(WorkOrderStatus.APPROVED,WorkOrderStatus.IN_PROGRESS,WorkOrderStatus.ON_HOLD,
                WorkOrderStatus.WAITING_VERIFY).contains(order.status()))return true;
        if(order.status()!=WorkOrderStatus.CLOSED)return false;
        var repair=store.find("work-order-repair",order.orderNo(),Repair.class);
        if(repair.isPresent())return !"AVAILABLE".equals(repair.get().recoveryDecision());
        return store.find("maintenance-case",order.source(),MaintenanceCase.class)
                .filter(c->order.orderNo().equals(c.workOrderNo()))
                .map(c->c.evidence().stream().filter(e->"RECOVERY_DECISION".equals(e.type()))
                        .reduce((a,b)->b).map(e->!"AVAILABLE".equals(e.title())).orElse(true)).orElse(false);
    }

    public Availability read(String area,String code,String part,Instant now){
        asset(code,part);
        var signals=new LinkedHashMap<String,Signal>();
        for(String field:FIELDS)signals.put(field,signal(code,part,field,now));
        // A committed fault is a block, not a clearance signal when its case closes.
        var fault=store.findByIdPrefix("psms-asset-fault",code+"/",Fault.class).stream()
                .map(f->store.find("maintenance-case",f.faultId(),MaintenanceCase.class).orElseThrow(PsmsAvailability::missing))
                .filter(c->code.equals(c.deviceCode())&&c.closedAt()==null)
                .max(Comparator.comparing(MaintenanceCase::createdAt));
        if(fault.isPresent()){
            var c=fault.get();
            signals.put("fault",new Signal(true,"RESTRICTED","OPEN_CONFIRMED_FAULT","EHMS",
                    c.createdAt(),null,c.alarmNo()));
        }
        var restrictions=store.findAll("work-order",WorkOrder.class).stream()
                .filter(o->code.equals(o.deviceCode())&&restricts(o))
                .sorted(Comparator.comparing(WorkOrder::updatedAt).reversed()).toList();
        if(!restrictions.isEmpty()){
            var w=restrictions.get(0);
            signals.put("maintenance",new Signal(true,"RESTRICTED","ORDER_RESTRICTION","EHMS",
                    w.updatedAt(),null,w.orderNo()));
        }
        var facts=signals.values();
        boolean valid=facts.stream().allMatch(s->"VALID".equals(s.quality()));
        String quality=fault.isPresent()||!restrictions.isEmpty()?"RESTRICTED":valid?"VALID":
                facts.stream().anyMatch(s->"STALE".equals(s.quality()))?"STALE":"UNKNOWN";
        return new Availability(code,area,part,signals.get("online").value(),signals.get("fault").value(),
                signals.get("occupied").value(),signals.get("maintenance").value(),"EHMS",
                valid?facts.stream().map(Signal::collectedAt).min(Instant::compareTo).orElseThrow():null,
                valid?facts.stream().map(Signal::validUntil).min(Instant::compareTo).orElseThrow():null,
                quality,fault.isPresent()?fault.get().alarmNo():signals.get("maintenance").evidenceRef(),
                signals,restrictions.stream().map(WorkOrder::orderNo).toList(),true);
    }
}
