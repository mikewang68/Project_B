package com.bproject.ehm.simulation;

import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import java.time.*;
import java.util.*;

/** Deterministic, per-asset commissioning scenario. Values are examples, not engineering limits. */
final class FleetScenario {
    private FleetScenario(){}
    static FleetSyntheticData.Frame at(String region,String code,List<MeasurementPoint> points,Instant time){
        long day=FleetSyntheticData.day(time);
        long seed=Integer.toUnsignedLong((region+"|"+code).hashCode());
        long swing=mix(seed), spread=mix(swing+day*9129319L);
        int q=Math.floorMod(spread,100);
        String state=q<6?"STOPPED":q<12?"FAULT":q<27?"WARNING":"NORMAL";
        var cause=points.stream().filter(p->!discrete(p)).sorted(Comparator.comparingInt(FleetScenario::rank)
                .thenComparing(MeasurementPoint::code)).toList();
        MeasurementPoint main=cause.isEmpty()?null:cause.get(Math.floorMod(spread/109,Math.min(4,cause.size())));
        var values=new LinkedHashMap<String,Double>();
        for(var p:points)values.put(p.code(),sample(p,time,seed,state,main==p));
        int variation=Math.floorMod(spread/13,11);
        Integer score=switch(state){case "STOPPED"->null;case "FAULT"->42+variation/2;case "WARNING"->70+variation%10;default->87+variation;};
        if(points.isEmpty())score=null;
        String reason=switch(state){
            case "STOPPED"->"模拟计划停运，未用停运数据评估健康";
            case "FAULT"->"模拟故障：代表测点出现持续异常";
            case "WARNING"->"模拟预警：代表测点偏离当班参考值";
            default->"模拟运行，代表测点处于示例范围";
        };
        if(main==null&&!state.equals("STOPPED"))reason+="；暂无可用于数值诊断的测点";
        return new FleetSyntheticData.Frame(code,state,score,points.isEmpty()?0.0:100.0,time,time.plusSeconds(2700),
                reason,main==null?null:main.code(),Map.copyOf(values));
    }

    static double sample(MeasurementPoint p,Instant at,long seed,String state,boolean cause){
        String unit=Objects.toString(p.unit(),"").toLowerCase(Locale.ROOT);
        String key=(p.metric()+" "+p.name()+" "+p.code()).toUpperCase(Locale.ROOT);
        boolean off=state.equals("STOPPED"), fault=state.equals("FAULT");
        double phase=(at.getEpochSecond()/900.0 + (seed%263))*.19;
        double wobble=Math.sin(phase+Math.floorMod(p.code().hashCode(),13));
        double work=off?0:.63+.15*wobble;
        boolean high=key.contains("HIGH")||key.contains("高料位");
        boolean run=key.contains("RUN")||key.contains("运行")||key.contains("转动");
        boolean brake=key.contains("BRAKE")||key.contains("制动")||key.contains("CLOSED")||key.contains("关到位");
        double value=switch(unit){
            case "状态","bool","boolean" -> run ? (off?0:1) : brake ? (off?1:0) : high ? (fault&&cause?1:0) : 0;
            case "%","%rh" -> key.contains("LEVEL")||key.contains("料位")?52+27*wobble:48+18*wobble;
            case "℃","°c","c" -> 24+21*work+3*wobble;
            case "mm/s","mm/s rms" -> (1.2+.3*wobble)*work;
            case "a" -> (key.contains("HOIST")?100:24)*work;
            case "v" -> off?0:220+1.5*wobble;
            case "pa" -> (key.contains("NEG")||key.contains("VENT")||key.contains("负压")?-250:1300)*work;
            case "kpa" -> (key.contains("DP")?15:65)*work;
            case "mpa" -> key.contains("HYD")?14*work:.68+.055*wobble;
            case "mg/m³","mg/m3" -> 4*work;
            case "m³/h","m3/h" -> 14500*work;
            case "m³/min","m3/min" -> 10*work;
            case "r/min","rpm" -> 120*work;
            case "kg" -> 34000*work;
            case "t" -> 28*work;
            case "km/h" -> 6*work;
            case "m/s" -> key.contains("WIND")?3+wobble:work;
            case "m" -> 9*work;
            case "mm" -> key.contains("GAP")?4+wobble*.2:650*work;
            case "°","deg" -> 70*work;
            case "h" -> Math.max(0,FleetSyntheticData.day(at)-20000)*9.0 + seed%500;
            default -> 12*work;
        };
        if(cause&&!off&&!discrete(p)&&!state.equals("NORMAL"))
            value+=Math.max(1,Math.abs(value))*(fault?.85:.35);
        return Math.round(value*100.0)/100.0;
    }

    private static boolean discrete(MeasurementPoint p){
        return Set.of("状态","bool","boolean").contains(Objects.toString(p.unit(),"").toLowerCase(Locale.ROOT));
    }

    private static int rank(MeasurementPoint p){
        return switch(Objects.toString(p.unit(),"").toLowerCase(Locale.ROOT)){
            case "mm/s","pa","℃","°c","mpa" -> 0;
            case "a","%","kg","t" -> 1;
            default -> 2;
        };
    }

    private static long mix(long z){
        z=(z^(z>>>33))*0xff51afd7ed558ccdL;
        z=(z^(z>>>33))*0xc4ceb9fe1a85ec53L;
        return z^(z>>>33);
    }
}
