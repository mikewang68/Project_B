package com.bproject.ehm.monitoring.application;

import com.bproject.ehm.alarm.domain.model.Alarm;
import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.health.domain.model.HealthAssessment;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.ProjectContext;
import com.bproject.ehm.shared.page.PageQuery;
import com.bproject.ehm.shared.page.PageResult;
import com.bproject.ehm.simulation.FleetSyntheticData;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Service @Profile("server")
public class CockpitSiteHealthService {
    private final OpenGaussJsonStore store;
    private final ObjectMapper mapper;
    private final String projectDefault;
    private final String bindingsFile;

    public CockpitSiteHealthService(OpenGaussJsonStore store, ObjectMapper mapper,
                                    @Value("${ehm.project.default-id:UNASSIGNED}") String projectDefault,
                                    @Value("${ehm.cockpit.site-bindings-file:}") String bindingsFile) {
        this.store=store;
        this.mapper=mapper;
        this.projectDefault=projectDefault;
        this.bindingsFile=bindingsFile;
    }

    public Result list(PageQuery query) {
        var assets=store.findAllWithRegion("asset", Asset.class).stream()
                .filter(v->!v.value().archived())
                .sorted(Comparator.comparing(OpenGaussJsonStore.Regional<Asset>::regionId)
                        .thenComparing(v->v.value().code())).toList();
        int first=(int)Math.min((long)query.page()*query.size(),assets.size());
        var page=assets.subList(first,Math.min(first+query.size(),assets.size()));
        Set<Key> requested=page.stream().map(v->new Key(v.regionId(),v.value().code())).collect(Collectors.toSet());
        Map<Key,HealthAssessment> health=new HashMap<>();
        Map<Key,FleetSyntheticData.Frame> simulation=new HashMap<>();
        Map<Key,int[]> alarmCounts=new HashMap<>();
        Instant now=Instant.now();
        if(!requested.isEmpty()) {
            store.findAllWithRegion(FleetSyntheticData.CURRENT,FleetSyntheticData.Frame.class).forEach(r->{
                var f=r.value();var k=new Key(r.regionId(),f.asset());
                if(requested.contains(k)&&FleetSyntheticData.fresh(f,now))simulation.put(k,f);
            });
            store.findAllWithRegion("health-assessment",HealthAssessment.class).forEach(r->{
                var a=r.value();var k=new Key(r.regionId(),a.assetCode());
                if(requested.contains(k)&&isCurrentKind(a,now))
                    health.merge(k,a,(old,fresh)->fresh.generatedAt().isAfter(old.generatedAt())?fresh:old);
            });
            store.findAllWithRegion("alarm",Alarm.class).forEach(r->{
                var a=r.value();var k=new Key(r.regionId(),a.deviceCode());
                if(requested.contains(k)&&FleetMonitorService.active(a)&&!FleetMonitorService.simulated(a)){
                    var counts=alarmCounts.computeIfAbsent(k,ignored->new int[2]);
                    counts[0]++;
                    if(FleetMonitorService.severe(a))counts[1]++;
                }
            });
        }
        var bindings=readBindings(ProjectContext.require(projectDefault));
        var cards=page.stream().map(v->{
            var a=v.value();var k=new Key(v.regionId(),a.code());var alarms=alarmCounts.getOrDefault(k,new int[2]);
            var result=card(v.regionId(),a,health.get(k),alarms[0],alarms[1],bindings.entries().get(k),now);
            var sim=simulation.get(k);
            if(sim==null||alarms[0]>0||result.score()!=null)return result;
            String band=switch(sim.state()){case "FAULT"->"RISK";case "WARNING"->"WATCH";case "NORMAL"->"GOOD";default->"UNKNOWN";};
            String grade=switch(sim.state()){case "FAULT"->"严重";case "WARNING"->"关注";case "NORMAL"->"健康";default->null;};
            return new Card(result.regionId(),result.code(),result.name(),result.type(),result.area(),result.animationKey(),
                    band,grade,sim.score(),sim.reason(),sim.observedAt(),sim.validUntil(),0,0,true,result.position());
        }).toList();
        return new Result(PageResult.of(cards,query,assets.size()),bindings.status(),now);
    }

    private static boolean isCurrentKind(HealthAssessment a, Instant now){
        String source=Objects.toString(a.method(),"").toUpperCase(Locale.ROOT);
        return !source.isBlank()&&!source.contains("回放")&&!source.contains("模拟")&&!source.contains("SYNTHETIC")
                &&!source.contains("SIMULATION")&&"COMPLETED".equals(a.status())
                &&a.generatedAt()!=null&&!a.generatedAt().isAfter(now);
    }

    static Card card(String region, Asset asset, HealthAssessment a, int alarms, int severe, Placement position, Instant now){
        boolean valid=a!=null&&isCurrentKind(a,now)&&a.validUntil()!=null&&a.validUntil().isAfter(now)
                &&a.healthScore()!=null&&a.healthScore()>=0&&a.healthScore()<=100
                &&Set.of("健康","关注","异常","严重").contains(Objects.toString(a.healthGrade(),""));
        // Persisted alarm facts and assessment grades are deliberately not equipment run/stop signals.
        String grade=valid?a.healthGrade():null;
        String band=severe>0||"严重".equals(grade)||"异常".equals(grade)?"RISK":
                alarms>0||"关注".equals(grade)?"WATCH":"健康".equals(grade)?"GOOD":"UNKNOWN";
        String reason=severe>0?"活动严重/紧急告警":alarms>0?"活动告警与健康评估":
                valid?"有效健康评估":a==null?"无可用评估":"健康评估已过期或不可用";
        return new Card(region,asset.code(),asset.name(),asset.type(),asset.area(),asset.animationKey(),band,
                grade,valid?a.healthScore():null,reason,valid?a.generatedAt():null,valid?a.validUntil():null,
                alarms,severe,"EHMS_DEMO".equals(region)||asset.code().startsWith("SAMPLE-LIVE-")||asset.code().startsWith("MQ-SIM-"),
                position);
    }

    private Bindings readBindings(String project){
        if(bindingsFile.isBlank())return new Bindings("UNCONFIGURED",Map.of());
        try{
            Path path=Path.of(bindingsFile);
            try(var in=Files.newInputStream(path)) {
                byte[] raw=in.readNBytes(2_000_001);
                if(raw.length>2_000_000)throw new IOException("Oversize");
                BindingRow[] rows=mapper.readValue(raw,BindingRow[].class);
                Map<Key,Placement> result=new HashMap<>();
                for(var row:rows){
                    if(row==null||!validId(row.projectId())||!validId(row.regionId())||!validId(row.assetCode())
                            ||!validId(row.sceneId())||row.cadX()==null||row.cadY()==null
                            ||!Double.isFinite(row.cadX())||!Double.isFinite(row.cadY())
                            ||Math.abs(row.cadX())>=1e9||Math.abs(row.cadY())>=1e9
                            ||row.evidence()==null||row.evidence().isBlank()||row.evidence().length()>240)
                        throw new IOException("Invalid placement");
                    if(project.equals(row.projectId())&&result.putIfAbsent(new Key(row.regionId(),row.assetCode()),
                            new Placement(row.sceneId(),row.cadX(),row.cadY()))!=null)
                        throw new IOException("Duplicate placement");
                }
                return new Bindings("CONFIGURED",Map.copyOf(result));
            }
        }catch(IOException|RuntimeException e){return new Bindings("INVALID",Map.of());}
    }

    private static boolean validId(String id){return id!=null&&id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");}
    private record Key(String region,String asset){}
    private record Bindings(String status,Map<Key,Placement> entries){}
    public record BindingRow(String projectId,String regionId,String assetCode,String sceneId,Double cadX,Double cadY,String evidence){}
    public record Placement(String sceneId,double cadX,double cadY){}
    public record Card(String regionId,String code,String name,String type,String area,String animationKey,String band,
                       String grade,Integer score,String reason,Instant assessedAt,Instant validUntil,
                       int alarms,int severeAlarms,boolean simulated,Placement position){}
    public record Result(PageResult<Card> devices,String placementStatus,Instant readAt){}
}
