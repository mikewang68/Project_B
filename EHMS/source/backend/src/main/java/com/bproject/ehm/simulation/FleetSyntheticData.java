package com.bproject.ehm.simulation;

import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.monitoring.ports.TelemetrySeriesPort.TelemetrySample;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** Explicit synthetic side-channel. No physical registry or physical sample writes. */
@Service @Profile("server")
public class FleetSyntheticData {
    public static final String METHOD = "FLEET_SIMULATION_V1", LABEL = "模拟投运";
    public static final int HISTORY_DAYS = 30;
    public static final String CURRENT = "fleet-sim-current", DAY = "fleet-sim-day";
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final OpenGaussJsonStore store;

    public FleetSyntheticData(OpenGaussJsonStore store){this.store=store;}

    public record Frame(String asset, String state, Integer score, double availability,
                        Instant observedAt, Instant validUntil, String reason,
                        String causePoint, Map<String,Double> values) {}
    public record Archive(long day, Map<Long,Frame> frames) {}

    public Optional<Frame> current(String asset, Instant now){
        return store.find(CURRENT,asset,Frame.class).filter(frame -> fresh(frame,now));
    }

    public Map<String,Frame> current(Set<String> assets,Instant now){
        if(assets.isEmpty())return Map.of();
        var matches=new HashMap<String,Frame>();
        var duplicates=new HashSet<String>();
        for(var row:store.findAllWithRegion(CURRENT,Frame.class)){
            var f=row.value();
            if(assets.contains(f.asset())&&fresh(f,now)&&matches.putIfAbsent(f.asset(),f)!=null)duplicates.add(f.asset());
        }
        duplicates.forEach(matches::remove);
        return matches;
    }

    public static boolean fresh(Frame f,Instant now){
        return f!=null&&f.observedAt()!=null&&f.validUntil()!=null&&!f.observedAt().isAfter(now)&&f.validUntil().isAfter(now);
    }

    public static boolean seedable(String code){
        return code!=null&&code.matches("(CAT|SAMPLE-LIVE|MQ-SIM|SIM)-[A-Z0-9_-]+");
    }

    public static boolean simulatedPoint(MeasurementPoint point){
        if(point.archived()||!seedable(point.assetCode()))return false;
        String protocol=Objects.toString(point.sourceProtocol(),"").toUpperCase(Locale.ROOT);
        String address=Objects.toString(point.sourceAddress(),"").toLowerCase(Locale.ROOT);
        return protocol.contains("SYNTHETIC") || protocol.contains("SIMULAT") || protocol.contains("模拟")
                || address.startsWith("sample://") || address.startsWith("sim://")
                || (!point.enabled() && Set.of("未映射","待确认","UNMAPPED").contains(protocol))
                // These reserved legacy namespaces are existing simulation fixtures. Their
                // PLC-like addresses describe the protocol being emulated, not a real writer.
                || point.assetCode().startsWith("MQ-SIM-")
                || point.assetCode().startsWith("SIM-");
    }

    static String key(String asset,long day){return asset+":"+Math.floorMod(day,HISTORY_DAYS+1);}
    static long day(Instant t){return t.atZone(ZONE).toLocalDate().toEpochDay();}

    public List<TelemetrySample> history(MeasurementPoint p,Instant start,Instant end,int limit){
        if(!simulatedPoint(p)||start==null||end==null||!start.isBefore(end)||limit<1)return List.of();
        long recent=day(end), first=Math.max(day(start),recent-HISTORY_DAYS);
        var rows=new ArrayList<TelemetrySample>();
        for(long d=recent;d>=first&&rows.size()<limit;d--){
            long wanted=d;
            var archive=store.find(DAY,key(p.assetCode(),d),Archive.class).filter(a->a.day()==wanted).orElse(null);
            if(archive==null)continue;
            for(var frame:new TreeMap<>(archive.frames()).descendingMap().values()){
                var timestamp=frame.observedAt();
                Double v=frame.values().get(p.code());
                if(timestamp.isBefore(start)||timestamp.isAfter(end)||v==null)continue;
                rows.add(new TelemetrySample(p.code(),p.assetCode(),p.metric(),p.unit(),v,"SYNTHETIC_GOOD",
                        timestamp,timestamp,"FSIM-"+p.code()+"-"+timestamp.getEpochSecond(),true,null));
                if(rows.size()>=limit)break;
            }
        }
        Collections.reverse(rows);
        return List.copyOf(rows);
    }
}
