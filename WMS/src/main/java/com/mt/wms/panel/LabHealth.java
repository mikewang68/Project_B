package com.mt.wms.panel;

import org.springframework.context.annotation.Profile;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.*;
import static com.mt.wms.panel.PanelRules.Location;

/** 仅 LAB-01。模拟源、事件账和人工复核均随本机进程结束而清空。 */
@Service
@Profile("panel & dev & !prod & !server & !joint")
@ConditionalOnProperty(name="wms.panel.local",havingValue="true")
class LabHealth {
    record Asset(String code,String group,String name,String direction) {}
    record Event(String eventId,String assetCode,String faultId,int version,String type,
                 Instant occurredAt,String evidence) {}
    record Receipt(Event event,String result,Instant acceptedAt) {}
    record Sample(boolean online,boolean fault,boolean maintenance,boolean occupied,
                  String source,Instant sampledAt,Instant validUntil,String quality) {
        boolean unknown(Instant now){
            return !online || !"GOOD".equals(quality) || !"LAB-EHMS".equals(source)
                || sampledAt.isAfter(now) || !validUntil.isAfter(now);
        }
        String restriction(Instant now){
            if(unknown(now)) return "状态未知";
            if(maintenance) return "检修中";
            if(fault) return "故障";
            return occupied?"占用":"";
        }
    }
    record Status(Asset asset,Sample sample,List<Event> active,String restriction) {}
    record Board(List<Status> devices,List<Receipt> recent) {}
    private final Map<String,Asset> assets=new LinkedHashMap<>();
    private final Map<String,Receipt> journal=new LinkedHashMap<>();
    private final Map<String,Event> latest=new LinkedHashMap<>();
    private final Map<String,String> signals=new HashMap<>();

    LabHealth(){
        for(int i=1;i<=40;i++){
            String id=String.format(Locale.ROOT,"SILO-%02d",i);
            assets.put(id,new Asset(id,id,"仓体","ALL"));
            assets.put(id+"-IN",new Asset(id+"-IN",id,"进料阀","IN"));
            assets.put(id+"-OUT",new Asset(id+"-OUT",id,"出料阀","OUT"));
        }
        for(int i=1;i<=13;i++){
            String n=String.format(Locale.ROOT,"%02d",i);
            assets.put("QC-"+n,new Asset("QC-"+n,"SP-"+n,"桥吊","ALL"));
        }
    }

    // EX07 本机模拟查询。恢复通知只改变模拟设备读数，不能自动解除仓储限制。
    private Sample query(Asset a,List<Event> active,Instant now){
        String signal=signals.getOrDefault(a.code,"NORMAL");
        boolean stale="STALE".equals(signal);
        Instant time=stale?now.minusSeconds(90):now;
        return new Sample(!"OFFLINE".equals(signal),active.stream().anyMatch(e->e.type.equals("FAULT")),
            active.stream().anyMatch(e->e.type.equals("MAINTENANCE")),"OCCUPIED".equals(signal),
            "LAB-EHMS",time,time.plusSeconds(30),stale?"STALE":"GOOD");
    }
    private Status status(Asset a,Instant now){
        var active=latest.values().stream().filter(e->e.assetCode.equals(a.code)&&!e.type.equals("RECHECK")).toList();
        Sample sample=query(a,active,now);
        String reason=sample.restriction(now);
        if(reason.isEmpty()&&!active.isEmpty()) reason="待复核";
        return new Status(a,sample,active,reason);
    }
    synchronized Board board(){
        Instant now=Instant.now();
        var recent=new ArrayList<>(journal.values().stream().skip(Math.max(0,journal.size()-10)).toList());
        Collections.reverse(recent);
        return new Board(assets.values().stream().map(a->status(a,now)).toList(),recent);
    }
    synchronized Map<String,String> exclusions(List<Location> places,String mode){
        Map<String,String> blocked=new HashMap<>();
        for(Status s:board().devices){
            Asset a=s.asset;
            if(!s.restriction.isEmpty() && (a.direction.equals("ALL")||a.direction.equals(mode)))
                blocked.merge(a.group,"EHMS "+a.name+" "+a.code+" "+s.restriction,(x,y)->x+"、"+y);
        }
        Map<String,String> result=new HashMap<>();
        for(Location p:places){
            String group=p.silo()?p.code():p.area();
            if(!p.silo() && (p.crane()==null || !assets.containsKey(p.crane()) || !group.equals(assets.get(p.crane()).group)))
                result.put(p.code(),"EHMS 桥吊映射待核");
            else if(blocked.containsKey(group)) result.put(p.code(),blocked.get(group));
        }
        return result;
    }
    private static boolean id(String s){return s!=null && s.matches("[A-Za-z0-9_:.\\-]{1,80}");}
    synchronized Receipt accept(Event e,boolean recheck){
        Instant now=Instant.now();
        if(!id(e.eventId)||!id(e.assetCode)||!assets.containsKey(e.assetCode)||!id(e.faultId)
            ||e.type==null||recheck!=e.type.equals("RECHECK")||e.occurredAt==null||e.occurredAt.isAfter(now.plusSeconds(5))
            ||e.evidence==null||e.evidence.isBlank()||e.evidence.length()>240)
            throw new IllegalArgumentException("请核对模拟资产、事件编号、发生时间和证据");
        Receipt old=journal.get(e.eventId);
        if(old!=null){
            if(!old.event.equals(e)) throw new IllegalArgumentException("事件编号冲突");
            return old;
        }
        if(journal.size()>=10000) throw new IllegalArgumentException("模拟记录已满，请重启本机实验环境");
        Event prev=latest.get(e.faultId);
        String result;
        if(Set.of("NORMAL","OFFLINE","OCCUPIED","STALE").contains(e.type)){
            if(e.version!=1||!e.faultId.equals(e.eventId)) throw new IllegalArgumentException("模拟采样参数错误");
            signals.put(e.assetCode,e.type);
            result="已更新采样";
        } else {
            if(prev==null ? e.version!=1||!e.type.equals("FAULT") :
               !prev.assetCode.equals(e.assetCode)||prev.version+1!=e.version||e.occurredAt.isBefore(prev.occurredAt))
                throw new IllegalArgumentException("故障关联、事件顺序或版本错误");
            String expected=prev==null?"FAULT":switch(prev.type){
                case "FAULT" -> "MAINTENANCE";
                case "MAINTENANCE" -> "RECOVERED";
                case "RECOVERED" -> "RECHECK";
                default -> "";
            };
            if(!expected.equals(e.type)||expected.isEmpty()) throw new IllegalArgumentException("故障状态不允许该操作");
            if(recheck){
                var s=status(assets.get(e.assetCode),now);
                if(!s.sample.restriction(now).isEmpty())
                    throw new IllegalArgumentException("EX07 仍有异常或占用，暂不能解除限制");
            }
            latest.put(e.faultId,e);
            result=switch(e.type){
                case "FAULT" -> "已接收";
                case "MAINTENANCE" -> "检修中";
                case "RECOVERED" -> "待仓储复核";
                default -> "本故障复核通过";
            };
        }
        Receipt receipt=new Receipt(e,result,now);
        journal.put(e.eventId,receipt);
        return receipt;
    }
}
