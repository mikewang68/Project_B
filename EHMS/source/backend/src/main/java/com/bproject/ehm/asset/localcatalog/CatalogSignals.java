package com.bproject.ehm.asset.localcatalog;

import com.bproject.ehm.asset.domain.model.MeasurementPoint;

/** Deterministic demonstration signals; no field decisions. */
final class CatalogSignals {
    // One sustained excursion per half hour, shared by the live frame and history.
    record Scenario(String point, String unit, double limit, String symptom) {}
    static Scenario scenario(long minute) {
        long window=minute/30;
        long round=window/4;
        return switch(Math.floorMod(window,4)){
            case 0 -> new Scenario("CAT-P06-%02d-BEARING-VIB".formatted(1+round%44),"mm/s",4.5,"风机轴承振动偏高");
            case 1 -> new Scenario("CAT-S14-%02d-HOIST-MTR-TEMP".formatted(1+round%3),"℃",75,"门机起升电机温度偏高");
            case 2 -> new Scenario("CAT-P02-%02d-FILTER-DP".formatted(1+round%40),"Pa",1400,"除尘过滤段压差偏高");
            default -> new Scenario("CAT-S15-%02d-HOIST-MTR-TEMP".formatted(1+round%9),"℃",75,"桥机起升电机温度偏高");
        };
    }
    private CatalogSignals() {}
    private static final java.util.Set<String> UNITS=java.util.Set.of("状态","%","℃","A","V","mm/s",
            "Pa","kPa","MPa","mg/m³","m³/h","m³/min","r/min","km/h","kg","t","°","mm","m","m/s");
    static boolean supports(String unit){return unit!=null&&UNITS.contains(unit);}

    static double value(MeasurementPoint point, long minute) {
        String code=point.code(), device=point.assetCode();
        long t=minute+Math.floorMod(device.hashCode()*101L, 1440);
        double cycle=Math.floorMod(t, 60)/60.0;
        boolean running=cycle<0.8;
        double wave=Math.sin(t*Math.PI/30), lift=Math.sin(cycle*Math.PI/0.8);
        double load=running ? 0.7+0.18*wave : 0;
        double drift=Math.sin(t*Math.PI/720);
        double noise=Math.sin(minute*1.71+code.hashCode());
        double level=50+42*Math.sin(t*Math.PI/360);
        double mass=28000*Math.min(1,cycle/0.73);
        double value=switch (point.unit()) {
            case "状态" -> {
                boolean on;
                if (code.endsWith("-HIGH")) on=level>88;
                else if (code.endsWith("-LOW")) on=level<12;
                else if (code.endsWith("-FULL")) on=cycle>=0.73 && running;
                else if (code.endsWith("-CLOSED")||code.endsWith("-BRAKE")) on=!running;
                else if (code.endsWith("-STABLE")) on=cycle>0.2 && cycle<0.7;
                else if (code.endsWith("-BACKUP")) on=true;
                else if (code.endsWith("-RUN")||code.endsWith("-OPEN")||code.endsWith("-IN")
                        ||code.endsWith("-AXLE")||code.contains("-LOCK")) on=running;
                else on=false; // No random fault or safety signals.
                yield on?1:0;
            }
            case "%" -> code.endsWith("-LEVEL")?level:code.endsWith("-POS")?100*load:55+12*drift;
            case "℃" -> 25+3*drift+(code.contains("-SILO-")?0:code.endsWith("-TIN")?5:
                    code.endsWith("-TOUT")?12:18+5*wave)+noise*0.6;
            case "A" -> (code.contains("-HOIST-")?86:14)*load*(1+0.03*noise);
            case "V" -> running?220+2*noise:0;
            case "mm/s" -> load*(2.1+0.35*noise);
            case "Pa" -> code.endsWith("-NEG")||code.contains("-VENT-")?-190*load:
                    code.endsWith("-DP")?load*(910+65*noise):load*(2700+90*noise);
            case "kPa" -> code.endsWith("-DP")?load*(8+noise):480+30*wave;
            case "MPa" -> code.contains("-HYD-")?12*load:code.contains("-OIL-")?0.32+0.02*wave:0.72+0.04*wave;
            case "mg/m³" -> load*(5+noise);
            case "m³/h" -> load*(10500+300*noise);
            case "m³/min" -> load*(19+noise);
            case "r/min" -> running?76+2*wave:0;
            case "km/h" -> running?4+wave:0;
            case "kg" -> code.contains("-METER-")?mass:running?32500+Math.rint(3*noise):0;
            case "t" -> running?16+3*wave:0;
            case "°" -> code.endsWith("-ANGLE")&&running?75*lift:0.08+0.02*drift;
            case "mm" -> code.endsWith("-STROKE")?running?650*lift:0:code.endsWith("-GAP")?4+noise*0.1:7*load;
            case "m" -> running?lift*(code.endsWith("-HEIGHT")?9:code.contains("-LOADER-")?2:20):0;
            case "m/s" -> code.endsWith("-WIND")?3+drift+noise:load*0.65;
            default -> throw new IllegalArgumentException("Unsupported simulation unit: "+point.unit());
        };
        if(code.endsWith("-BEARING-VIB")||code.endsWith("-HOIST-MTR-TEMP")||code.endsWith("-FILTER-DP")){
            var event=scenario(minute);
            if(code.equals(event.point())&&point.unit().equals(event.unit()))value=event.limit()*(1.12+0.04*noise);
        }
        return Math.round(value*100.0)/100.0;
    }
}
