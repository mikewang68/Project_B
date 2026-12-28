package com.mt.wms.panel;

import java.math.BigDecimal;
import java.util.*;
import static java.math.BigDecimal.ZERO;

/** 仓位建议不持有锁、不产生出入库单。重量统一 kg，散料面板数量统一 t。 */
final class PanelRules {
    static final Set<String> STATES=Set.of("NORMAL","IN","OUT","FULL","HIGH","FAULT","CONFLICT","MISSING","STALE","OCCUPIED","STOP");
    record Bundle(String label, BigDecimal kg) {}
    record Lot(String code, String name, String spec, String batch, BigDecimal available, BigDecimal frozen,
               BigDecimal allocated, List<Bundle> labels) {
        BigDecimal qty(){return available.add(frozen).add(allocated);}
    }
    record Location(long id, String code, int pos, String kind, String area, String crane, boolean isolated,
                    boolean enabled, boolean locked, String material, BigDecimal limitKg, int phase, String scenario,
                    BigDecimal threshold, BigDecimal level, BigDecimal measured, String updated, List<Lot> lots) {
        BigDecimal qty(){return lots.stream().map(Lot::qty).reduce(ZERO,BigDecimal::add);}
        BigDecimal available(){return lots.stream().map(Lot::available).reduce(ZERO,BigDecimal::add);}
        List<Bundle> labels(){return lots.stream().flatMap(x->x.labels.stream()).toList();}
        BigDecimal known(){return labels().stream().map(Bundle::kg).reduce(ZERO,BigDecimal::add);}
        boolean unknown(){return qty().compareTo(BigDecimal.valueOf(labels().size()))!=0 ||
                labels().stream().anyMatch(x->x.kg.signum()<=0);}
        boolean silo(){return "SILO".equals(kind);}
    }
    record Input(String mode,String product,String batch,String quantity,String weight,String trip,
                 String label,String target,boolean pairOnly,long revision) {}
    record Option(String code,String reason,boolean ok, int priority) {}
    record Result(List<Option> options, String source, String target, BigDecimal kg, boolean cross) {}
    static BigDecimal decimal(String value,int scale,String field) {
        if(value==null || !value.matches(scale==0?"[0-9]{1,8}":"[0-9]{1,9}(\\.[0-9]{1,"+scale+"})?"))
            throw new IllegalArgumentException(field+(scale==0?"须为正整数":"须为正数，最多 "+scale+" 位小数"));
        BigDecimal n=new BigDecimal(value);
        if(n.signum()<=0) throw new IllegalArgumentException(field+"必须大于 0");
        return n;
    }
    static void required(String text,String field) {
        if(text==null||text.isBlank()||text.length()>64) throw new IllegalArgumentException("请填写"+field+"（最多 64 字符）");
    }
    static Result run(List<Location> all, Input in, Map<String,String> goods) {
        return run(all,in,goods,Map.of());
    }
    static Result run(List<Location> all, Input in, Map<String,String> goods, Map<String,String> issues) {
        required(in.mode,"操作");
        if("MOVE".equals(in.mode)) return move(all,in,issues);
        boolean bulk=Set.of("IN","OUT").contains(in.mode);
        if(!bulk && !"STEEL".equals(in.mode)) throw new IllegalArgumentException("无效的试算类型");
        required(in.product,"物料");
        String productName=goods.get(in.product);
        if(productName==null || bulk!=Set.of("ASH","CEM").contains(in.product))
            throw new IllegalArgumentException("物料与作业类型不匹配");
        if("OUT".equals(in.mode)) required(in.trip,"车辆趟次");
        if(!bulk) required(in.batch,"批次");
        BigDecimal quantity=decimal(in.quantity,bulk?3:0,bulk?"计划吨数":"捆数");
        BigDecimal kg=bulk?quantity.movePointRight(3):decimal(in.weight,3,"总实重");
        List<Option> options=new ArrayList<>();
        for(Location p:all) {
            if(p.silo()!=bulk) continue;
            String issue=issues.get(p.code);
            if(issue==null) issue=bulk?siloReason(p,in,kg):steelReason(p,productName,in.product,kg);
            boolean empty=p.qty().signum()==0;
            int rank=bulk?(empty?0:1):(empty?1:0);
            String reason=bulk?("OUT".equals(in.mode)?"单仓可满足整车需求":empty?"空仓优先":"同料种，容量充足"):
                    empty?"空位，承载充足":"同型号同规格，集中堆放";
            options.add(new Option(p.code,issue==null?reason:issue,issue==null,issue==null?rank:9));
        }
        options.sort(Comparator.comparingInt(Option::priority));
        return new Result(options,null,null,kg,false);
    }
    static String siloReason(Location p, Input in, BigDecimal kg) {
        if(p.phase!=1) return "二期预留，未启用";
        if(!p.enabled || "STOP".equals(p.scenario)) return "筒仓停用";
        boolean out="OUT".equals(in.mode);
        if(out && in.pairOnly && p.pos!=39 && p.pos!=40) return "不在双仓演示范围";
        String issue=switch(Objects.toString(p.scenario,"MISSING")) {
            case "NORMAL","FULL","HIGH" -> null;
            case "FAULT" -> "设备故障";
            case "IN" -> out?"顶部进料中，禁止发料":"已有入仓任务";
            case "OUT" -> out?"已有装车任务":"底部发料中，禁止进料";
            case "CONFLICT" -> "进出料状态冲突";
            case "STALE" -> "读数已过期";
            case "OCCUPIED" -> "其他任务占用";
            default -> "缺少有效读数";
        };
        if(issue!=null)return issue;
        if(p.level==null||p.measured==null) return "缺少有效读数";
        if(!out) {
            if("FULL".equals(p.scenario)||p.qty().movePointRight(3).compareTo(p.limitKg)>=0) return "已满仓";
            if(p.level.compareTo(p.threshold)>=0) return "已达高料位预警线";
        }
        if(p.lots.stream().anyMatch(x->!in.product.equals(x.code)))return "料种不符";
        if(out) return p.available().movePointRight(3).compareTo(kg)<0?"单仓可发量不足":null;
        return p.limitKg.subtract(p.qty().movePointRight(3)).compareTo(kg)<0?"剩余容量不足":null;
    }
    static String steelReason(Location p,String material,String product,BigDecimal kg) {
        if(!"STEEL_STORAGE".equals(p.kind)) return switch(p.kind) {
            case "TRAFFIC"->"汽车通道不可堆放"; case "TRANSFER"->"转接区仅用于交接"; default->"禁放区";
        };
        if(!p.enabled)return "货位停用";
        if(p.isolated)return "整跨隔离";
        if(p.locked)return "货位锁定";
        if(p.lots.stream().anyMatch(x->x.frozen.signum()>0))return "存在冻结库存";
        if(p.material!=null&&!p.material.equals(material))return "仅允许"+p.material;
        if(p.lots.stream().anyMatch(x->!x.code.equals(product))) return "已有货物规格不符";
        if(p.unknown())return "现有货物实重待核";
        if(p.limitKg.signum()<=0 || p.limitKg.subtract(p.known()).compareTo(kg)<0)return "承载余量不足";
        return null;
    }
    static Result move(List<Location> all,Input in) {
        return move(all,in,Map.of());
    }
    static Result move(List<Location> all,Input in,Map<String,String> issues) {
        required(in.label,"单捆标签"); required(in.target,"目标货位");
        Location to=all.stream().filter(p->!p.silo()&&p.code.equals(in.target)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("未找到目标货位"));
        for(Location from:all)for(Lot l:from.lots)for(Bundle b:l.labels) {
            if(!b.label.equalsIgnoreCase(in.label.strip()))continue;
            String issue;
            if(from.id==to.id) issue="目标与当前货位相同";
            else if(issues.containsKey(from.code)) issue=issues.get(from.code);
            else if(issues.containsKey(to.code)) issue=issues.get(to.code);
            else if(!from.enabled||from.isolated||from.locked) issue="源货位已停用、锁定或隔离";
            else if(l.frozen.signum()>0||l.allocated.signum()>0||l.available.compareTo(BigDecimal.ONE)<0)
                issue="源批次存在冻结或已分配库存，需核对标签";
            else if(b.kg.signum()<=0||from.unknown())issue="源货位实重待核";
            else issue=steelReason(to,l.name,l.code,b.kg);
            boolean cross=!from.area.equals(to.area);
            return new Result(List.of(new Option(to.code,issue!=null?issue:cross?"仓储校验通过，跨间转运待现场确认":"同跨移库预检通过",issue==null,0)),from.code,to.code,b.kg,cross);
        }
        throw new IllegalArgumentException("当前仓库及货主下未找到在库标签");
    }
}
