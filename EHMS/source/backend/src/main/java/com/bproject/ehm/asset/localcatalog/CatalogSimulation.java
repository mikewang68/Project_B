package com.bproject.ehm.asset.localcatalog;

import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.asset.domain.model.Component;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.monitoring.ports.TelemetrySeriesPort.TelemetrySample;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.ProjectContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

@Service
@Profile("server & simulation-local")
@ConditionalOnProperty(name="ehm.local-equipment-catalog.enabled",havingValue="true")
public class CatalogSimulation {
    // Simulated frames stay separate from field samples and quality records.
    static final String LIVE="catalog-sim-live-v1", HISTORY="catalog-sim-day-v1";
    private static final long STEP=900, DAY=86400, MAX_GAP=7*DAY;
    private static final Set<String> TYPES=new HashSet<>();
    static {
        for(var row:ClientEquipmentCatalog.ROWS) TYPES.add(row.ref());
    }
    record Tick(long at, long generated, String origin, Map<String,Double> values) {}
    record Bucket(long day, Map<Long,Tick> ticks) {}
    record Head(long slot, long minute, int devices, int points, long gapSkipped, Map<String,Tick> frames) {}
    public record Preview(boolean running, int devices, int points, long skippedSlots, Tick frame) {}

    private final OpenGaussJsonStore store;
    private final LocalEquipmentCatalogImporter importer;
    private final TransactionTemplate transaction;
    private volatile Head head;
    private final Path marker=Path.of("catalog-run.enabled");

    public CatalogSimulation(OpenGaussJsonStore store, LocalEquipmentCatalogImporter importer,
                             TransactionTemplate transaction) {
        this.store=store;
        this.importer=importer;
        this.transaction=transaction;
    }

    @Scheduled(initialDelay=3000,fixedDelay=10000)
    public void poll(){
        if(!Files.isRegularFile(marker)){head=null;return;}
        var now=Instant.now();
        if(head!=null && head.minute()==now.getEpochSecond()/60)return;
        try(var scope=ProjectContext.bind(ClientEquipmentCatalog.PROJECT)){
            importer.requirePreview();
            head=transaction.execute(tx->advance(now));
        }catch(Exception e){
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Local catalog simulation paused: {}",e.getClass().getSimpleName());
        }
    }

    private static boolean planned(MeasurementPoint p){
        return !p.enabled()&&!p.archived()&&"未映射".equals(p.sourceProtocol())
                &&"待确认（未接入）".equals(p.sourceAddress())&&p.code().startsWith(p.componentCode()+"-")
                &&p.componentCode().startsWith(p.assetCode()+"-");
    }
    private Map<String,List<MeasurementPoint>> active(){
        Set<String> assets=new HashSet<>(),parts=new HashSet<>();
        for(Asset a:store.findAll("asset", Asset.class)){
            String[] pieces=a.code().split("-");
            if(!a.archived()&&pieces.length==3&&pieces[0].equals("CAT")&&TYPES.contains(pieces[1])
                    &&pieces[2].matches("[0-9]+"))assets.add(a.code());
        }
        for(Component c:store.findAll("component", Component.class)){
            if(!c.archived()&&assets.contains(c.assetCode())&&c.code().startsWith(c.assetCode()+"-"))parts.add(c.code());
        }
        var result=new TreeMap<String,List<MeasurementPoint>>();
        for(MeasurementPoint p:store.findAll("measurement-point",MeasurementPoint.class)){
            if(planned(p)&&assets.contains(p.assetCode())&&parts.contains(p.componentCode())
                    &&CatalogSignals.supports(p.unit()))result.computeIfAbsent(p.assetCode(),k->new ArrayList<>()).add(p);
        }
        return result;
    }

    private Tick frame(List<MeasurementPoint> points,long at,long generated,String origin){
        var values=new TreeMap<String,Double>();
        for(var p:points)values.put(p.code(),CatalogSignals.value(p,at/60));
        return new Tick(at,generated,origin,values);
    }
    private static String key(String asset,long day){return asset+":"+Math.floorMod(day,91);}
    private Bucket bucket(String asset,long day){
        return store.find(HISTORY,key(asset,day),Bucket.class).filter(b->b.day()==day)
                .orElseGet(()->new Bucket(day,new TreeMap<>()));
    }

    // One transaction advances the cursor only after all devices have been persisted.
    Head advance(Instant now){
        if(!ClientEquipmentCatalog.PROJECT.equals(ProjectContext.require("UNASSIGNED")))throw new IllegalStateException();
        if(store.find("local-catalog-design","REFERENCE-V2",LocalEquipmentCatalogImporter.Receipt.class).isEmpty())return null;
        long epoch=now.getEpochSecond(),slot=epoch/STEP*STEP;
        var prior=store.find(LIVE,"latest",Head.class).orElse(null);
        if(prior!=null&&prior.minute()>=epoch/60)return prior;
        var devices=active();
        long next=prior==null?slot-DAY+STEP:prior.slot()+STEP;
        long start=Math.max(next,slot-MAX_GAP+STEP);
        var latest=new TreeMap<String,Tick>();
        for(var device:devices.entrySet()){
            String asset=device.getKey();
            var points=device.getValue();
            for(long at=start;at<=slot;){
                long day=at/DAY;
                var b=bucket(asset,day);
                while(at<=slot&&at/DAY==day){
                    String origin=epoch-at<60?"LIVE":prior==null?"INITIAL":"BACKFILL";
                    b.ticks().putIfAbsent(at,frame(points,at,epoch,origin));
                    at+=STEP;
                }
                store.save(HISTORY,key(asset,day),b);
            }
            latest.put(asset,frame(points,epoch/60*60,epoch,"LIVE"));
        }
        int count=devices.values().stream().mapToInt(List::size).sum();
        new CatalogOperations(store).advance(devices,latest,now).ifPresent(code->{
            // A first run or resume may trigger between quarter-hour archive slots.
            Tick sample=latest.get(code);
            if(sample.at()!=slot){
                long day=sample.at()/DAY;
                var block=bucket(code,day);
                block.ticks().putIfAbsent(sample.at(),sample);
                store.save(HISTORY,key(code,day),block);
            }
        });
        return store.save(LIVE,"latest",new Head(slot,epoch/60,devices.size(),count,
                (prior==null?0:prior.gapSkipped())+(start-next)/STEP,latest));
    }

    public boolean permitsRetest(String source,MeasurementPoint point){
        if(source==null||!source.startsWith("CSIM-")||!planned(point))return false;
        var frame=preview(point.assetCode()).frame();
        return frame!=null&&frame.values().containsKey(point.code())
                &&store.find("catalog-sim-source",source,String.class).filter(point.assetCode()::equals).isPresent();
    }
    private boolean inPreview(){
        return ClientEquipmentCatalog.PROJECT.equals(ProjectContext.require(ClientEquipmentCatalog.PROJECT))
                && Files.isRegularFile(marker);
    }
    public Map<String,Tick> board(){
        var h=head;
        if(!inPreview()||h==null||Math.abs(Instant.now().getEpochSecond()/60-h.minute())>2)return Map.of();
        return h.frames();
    }
    public Preview preview(String code){
        var h=head;
        if(!inPreview()||h==null)return new Preview(false,0,0,0,null);
        var tick=h.frames().get(code);
        boolean fresh=Instant.now().getEpochSecond()/60-h.minute()<=2;
        return new Preview(fresh,h.devices(),h.points(),h.gapSkipped(),fresh?tick:null);
    }
    public List<TelemetrySample> history(String code,Instant from,Instant to,int limit){
        if(!inPreview())return List.of();
        return readHistory(code,from,to,limit);
    }
    List<TelemetrySample> readHistory(String code,Instant from,Instant to,int limit){
        var p=store.find("measurement-point",code,MeasurementPoint.class).filter(CatalogSimulation::planned).orElse(null);
        if(p==null||store.find("asset",p.assetCode(),Asset.class).filter(a->!a.archived()).isEmpty()
                ||store.find("component",p.componentCode(),Component.class)
                        .filter(c->!c.archived()&&c.assetCode().equals(p.assetCode())).isEmpty())return List.of();
        var results=new ArrayList<TelemetrySample>();
        for(long day=to.getEpochSecond()/DAY;day>=from.getEpochSecond()/DAY&&results.size()<limit;day--){
            var block=bucket(p.assetCode(),day);
            for(var t:new TreeMap<>(block.ticks()).descendingMap().values()){
                var time=Instant.ofEpochSecond(t.at());
                if(time.isBefore(from)||time.isAfter(to)||!t.values().containsKey(code))continue;
                results.add(new TelemetrySample(code,p.assetCode(),p.metric(),p.unit(),t.values().get(code),
                        "SYNTHETIC_GOOD",time,Instant.ofEpochSecond(t.generated()),
                        "CATALOG-"+t.origin()+"-"+code+"-"+t.at(),true,null));
                if(results.size()==limit)break;
            }
        }
        Collections.reverse(results);
        return results;
    }
}
