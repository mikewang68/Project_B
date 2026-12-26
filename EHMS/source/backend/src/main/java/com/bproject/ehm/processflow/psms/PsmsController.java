package com.bproject.ehm.processflow.psms;

import com.bproject.ehm.platform.audit.adapter.in.web.IamAuditIdentityFilter;
import com.bproject.ehm.platform.security.*;
import com.bproject.iam.context.ScopeSql;
import com.fasterxml.jackson.databind.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.time.Instant;
import static com.bproject.ehm.processflow.psms.PsmsContract.*;

@RestController @Profile("server") @RequestMapping("/api/ehm/v1/psms")
@ConditionalOnProperty(name="ehm.psms.enabled",havingValue="true")
public class PsmsController {
    private final Environment env;
    private final PsmsExchange exchange;
    private final PsmsAvailability status;
    private final PsmsDelivery delivery;
    private final ObjectMapper strict;
    public PsmsController(Environment env,PsmsExchange exchange,PsmsAvailability status,PsmsDelivery delivery,ObjectMapper mapper){
        this.env=env;this.exchange=exchange;this.status=status;this.delivery=delivery;
        strict=mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
    }
    private <T> T read(JsonNode json,Class<T> clazz){
        if(json==null||!json.isObject())throw new IllegalArgumentException();
        json.fields().forEachRemaining(e->{
            boolean type=switch(e.getKey()){
                case "quantity" -> e.getValue().isNumber();
                case "value","simulated" -> e.getValue().isBoolean();
                default -> e.getValue().isTextual();
            };
            if(!e.getValue().isNull()&&!type)
                throw new IllegalArgumentException();
        });
        try{return strict.treeToValue(json,clazz);}
        catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalArgumentException();}
    }
    private static void require(boolean ok){
        if(!ok)throw new ResponseStatusException(HttpStatus.FORBIDDEN,"未授权的服务主体、操作或区域");
    }
    private String scope(HttpServletRequest req,String area,String operation,boolean peer){
        var actor=IamAuditIdentityFilter.actor(req);
        if(actor==null)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"需要认证");
        String project=env.getProperty("ehm.psms.project","");
        require(!project.isBlank()&&project.equals(ProjectContext.require(env.getProperty("ehm.project.default-id","UNASSIGNED")))
                &&id(area).equals(env.getProperty("ehm.psms.region")));
        for(String selected:new String[]{req.getHeader("X-Project-Id"),req.getParameter("projectId")})
            require(selected==null||project.equals(selected));
        if(actor instanceof LocalUser user){
            require(env.acceptsProfiles(Profiles.of("simulation-local"))&&"SIM_EHM".equals(project)
                    &&"UNASSIGNED".equals(area)&&("GET".equals(req.getMethod())||user.admin()));
        }else{
            var c=EhmCentralScope.current();
            var rule=EhmFeatureRoutes.resolve(req.getMethod(),"/api/ehm/v1/psms/"+operation);
            require(actor instanceof EhmSsoSessions.Actor a&&c!=null&&c.equals(a.context())&&a.projects().contains(project)
                    &&rule!=null&&rule.permits(c)&&rule.nativeAllowed(a)
                    &&c.scopeMode()==ScopeSql.Mode.SCOPED&&c.activeScope().size()==1
                    &&project.equals(c.activeScope().get(0).projectId())&&area.equals(c.activeScope().get(0).regionId())
                    &&"EHMS".equals(c.activeScope().get(0).subsystemCode())
                    &&peer==a.subject().equals(env.getProperty("ehm.psms.subject")));
        }
        return actor.getName();
    }
    @ModelAttribute
    public void noCache(HttpServletResponse response){response.setHeader("Cache-Control","no-store");}

    @GetMapping("/availability")
    public Availability availability(@RequestParam String areaCode,@RequestParam String assetCode,
            @RequestParam(required=false) String componentCode,HttpServletRequest request){
        scope(request,areaCode,"availability",true);
        return status.read(areaCode,assetCode,componentCode,Instant.now());
    }
    // Internal trusted-source ingest, never a PSMS operation. No configured source = deny.
    @PostMapping("/observations")
    public org.springframework.http.ResponseEntity<Void> observation(@RequestBody JsonNode body,HttpServletRequest request){
        var r=read(body,Reading.class);
        String subject=scope(request,r.areaCode(),"observations",false);
        if(!java.util.List.of("online","occupied","maintenance","fault").contains(id(r.field()))
                ||r.quality()==null||r.collectedAt()==null||r.collectedAt().isAfter(Instant.now())
                ||!Boolean.FALSE.equals(r.simulated())
                ||(r.componentCode()!=null&&java.util.Set.of("occupied","maintenance").contains(r.field())))
            throw new IllegalArgumentException();
        require(subject.equals(env.getProperty("ehm.psms.publishers."+r.field()))
                &&id(r.source()).equals(env.getProperty("ehm.psms.sources."+r.field())));
        var fact=new com.bproject.ehm.processflow.ports.ProcessPeerPorts.Fact<>(r.value(),r.quality(),r.source(),
                r.collectedAt(),r.validUntil(),r.evidenceRef(),false);
        status.observe(new PsmsAvailability.Observation(r.assetCode(),r.componentCode(),r.field(),fact));
        return org.springframework.http.ResponseEntity.noContent().build();
    }
    @PostMapping("/performance")
    public Receipt performance(@RequestBody JsonNode body,HttpServletRequest request){
        var p=read(body,Performance.class);
        return exchange.performance(p,scope(request,p.areaCode(),"performance",true));
    }
    @GetMapping("/recheck")
    public java.util.List<Recheck> recheck(@RequestParam String areaCode,@RequestParam(required=false) String taskId,
            @RequestParam(required=false) String faultId,HttpServletRequest request){
        scope(request,areaCode,"recheck",true);
        return exchange.recheck(taskId,faultId);
    }
    @PostMapping("/reviews")
    public Message review(@RequestBody JsonNode body,HttpServletRequest request){
        var r=read(body,Review.class);
        return exchange.review(r,scope(request,r.areaCode(),"reviews",false));
    }
    @PostMapping("/faults")
    public Message fault(@RequestBody JsonNode body,HttpServletRequest request){
        var f=read(body,Fault.class);
        return exchange.registerFault(f,scope(request,f.areaCode(),"faults",false));
    }
    @PostMapping("/deliver")
    public Delivery deliver(@RequestBody JsonNode body,HttpServletRequest request){
        var s=read(body,Send.class);
        scope(request,s.areaCode(),"deliver",false);
        return delivery.send(s.eventId());
    }
}
