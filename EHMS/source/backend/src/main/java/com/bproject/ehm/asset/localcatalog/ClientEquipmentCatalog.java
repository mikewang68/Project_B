package com.bproject.ehm.asset.localcatalog;

import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;

/**
 * Planning copy of the 18 visible rows of the customer's two equipment-quantity screenshots.
 * This is not the commissioned equipment register, field topology, BOM or telemetry.
 */
final class ClientEquipmentCatalog {
    static final String VERSION = "CLIENT-EQUIPMENT-20261217-V1";
    static final String PROJECT = "SIM_EHM";
    static final String POWDER = "粉料线（待接入）";
    static final String STEEL = "钢材及计量（待接入）";

    record Row(String ref, String name, String type, String area, int quantity, String requirement,
               String sourceNote, List<Part> parts) {
        List<Entry> instances() {
            return IntStream.rangeClosed(1, quantity).mapToObj(i -> instance(i)).toList();
        }

        // Quantity is the currently visible range, not a permanent upper bound on asset identities.
        Entry instance(int i) {
            if (i < 1) throw new IllegalArgumentException("设备序号须大于零");
            return new Entry(this, i, "CAT-" + ref + "-" + String.format(Locale.ROOT, "%02d", i), name + i);
        }
    }
    record Entry(Row row, int sequence, String code, String displayName) {}
    record Part(String suffix, String label, List<Measure> points) {}
    record Measure(String suffix, String label, String unit) {}

    private static Measure m(String suffix, String label, String unit) { return new Measure(suffix, label, unit); }
    private static Part b(String suffix, String label, Measure... points) {
        return new Part(suffix, label, List.of(points));
    }

    private static List<Part> crane(Part liftingAttachment) {
        return List.of(
                b("HOIST-MTR", "起升电机", m("CURRENT", "运行电流", "A"), m("TEMP", "电机温度", "℃")),
                b("HOIST-GBX", "起升减速器", m("VIB", "振动速度", "mm/s"), m("OIL-TEMP", "油温", "℃")),
                b("HOIST-BRK", "起升制动器", m("CLOSED", "制动状态反馈", "状态")),
                b("TRAVEL", "行走机构", m("POSITION", "实际位置", "m"), m("SPEED", "行走速度", "m/s")),
                liftingAttachment);
    }

    private static List<Part> dust() {
        return List.of(b("FILTER", "过滤段", m("DP", "过滤段压差", "Pa")),
                b("FAN", "配套风机监测位置（如有）", m("CURRENT", "电流", "A")),
                b("CLEAN", "清灰气路（如有）", m("PRESS", "清灰供气压力", "kPa")));
    }

    static final List<Row> ROWS = List.of(
            new Row("P01", "筒仓", "筒仓", POWDER, 40, "",
                    "粉料表第1项。料位、表压等是规划例点，容量、高料位联锁及服务拓扑待确认。",
                    List.of(b("SILO", "仓体", m("LEVEL", "料位", "%"), m("TEMP", "仓体温度", "℃")),
                            b("VENT", "排气位置", m("PRESS", "仓内表压", "Pa")))),
            new Row("P02", "仓顶除尘器", "仓顶除尘器", POWDER, 40, "单位功率 7.5 kW",
                    "每个仓顶1台；实际配套映射与供货边界待确认。", dust()),
            new Row("P03", "空气斜槽", "空气斜槽", POWDER, 8, "",
                    "原表备注：仓顶4台＋拆箱4台；位置和供风关系待确认。",
                    List.of(b("PLENUM", "斜槽风室", m("PRESS", "风室表压", "kPa")),
                            b("CHUTE", "输送槽体", m("FLOW", "支路风量", "m³/h")))),
            new Row("P04", "斜槽及提升机入口除尘器", "转运除尘器", POWDER, 16, "单位功率 5.5 kW",
                    "原表备注：每套斜槽3台＋每套提升机入口1台；套数及对应布点待核。", dust()),
            new Row("P05", "提升机", "提升机（高原电机）", POWDER, 4, "高原电机；单位功率 185 kW",
                    "数量列暂录4台；备注“仓顶4台＋拆箱4台”合计8台，存在冲突，待甲方核定。",
                    List.of(b("DRIVE", "主传动", m("CURRENT", "工作电流", "A"), m("VIB", "传动振动", "mm/s")),
                            b("TAIL", "尾轴", m("SPEED", "尾轴转速", "r/min")))),
            new Row("P06", "高压离心风机", "高压离心风机", POWDER, 44, "单位功率 5.5 kW",
                    "服务支路、风量及传感器位置待确认，不自动和斜槽、筒仓一一绑定。",
                    List.of(b("MOTOR", "风机电机", m("CURRENT", "电流", "A"), m("TEMP", "电机温度", "℃")),
                            b("BEARING", "叶轮侧轴承", m("VIB", "轴承振动速度", "mm/s")),
                            b("AIR", "风路", m("PRESS", "出口表压", "Pa")))),
            new Row("P07", "移动翻车机", "移动翻车机", POWDER, 8, "单位功率 30 kW",
                    "原表备注：每套拆箱房；机型及液压/电动方案待确认。",
                    List.of(b("ROTATE", "翻转机构", m("ANGLE", "实际翻转角", "°")),
                            b("CLAMP", "夹紧机构", m("LOCK", "夹紧位置反馈", "状态")),
                            b("HYD", "液压系统（如有）", m("PRESS", "工作压力", "MPa")))),
            new Row("P08", "卸料设备", "卸料设备", POWDER, 8, "钢结构形式；单位功率 3 kW",
                    "3 kW 对应总成或动力件口径、激振机构和料位方案待确认。",
                    List.of(b("HOPPER", "接料斗", m("LEVEL", "料斗料位", "%")),
                            b("VIBRATOR", "激振机构（如有）", m("CURRENT", "工作电流", "A")))),
            new Row("P09", "拆箱系统除尘器", "拆箱除尘器", POWDER, 8, "单位功率 55 kW",
                    "用于拆箱系统；功率和配套总成边界待确认。", dust()),
            new Row("P10", "空压机", "空压机（高原电机）", POWDER, 8, "高原电机；单位功率 55 kW",
                    "拆箱系统旁；额定压力与配置以正式供货资料为准。",
                    List.of(b("AIREND", "压缩主机", m("PRESS", "排气表压", "MPa"), m("TEMP", "排气温度", "℃")),
                            b("MOTOR", "驱动电机", m("CURRENT", "加载电流", "A")))),
            new Row("P11", "库底装车系统", "库底装车系统", POWDER, 40, "单位功率 9 kW",
                    "每个库底装车；设备与筒仓的正式对应关系、计量接口未建立。",
                    List.of(b("VALVE", "底阀", m("CLOSED", "关闭位置实际反馈", "状态")),
                            b("LOADER", "散装机", m("POSITION", "装车头位置", "m")),
                            b("METER", "计量读取位置（如有）", m("MASS", "累计已装量", "kg")))),
            new Row("P12", "集装箱门式起重机", "集装箱门式起重机", POWDER, 3, "单位功率 375 kW",
                    "表中未列已采购型号、跨度或额定载荷。",
                    crane(b("SPREADER", "集装箱吊具", m("LOCK-FL", "前左旋锁反馈", "状态"), m("LOCK-FR", "前右旋锁反馈", "状态"),
                            m("LOCK-RL", "后左旋锁反馈", "状态"), m("LOCK-RR", "后右旋锁反馈", "状态")))),
            new Row("S14", "门式起重机", "门式起重机", STEEL, 3, "额定起重量 40 t；跨度 30 m；380 V 供电",
                    "截图未包含功率表头；未把该列数字写作设备正式功率。",
                    crane(b("HOOK", "吊钩与卷筒", m("LOAD", "起升载荷", "t")))),
            new Row("S15", "磁吸式桥式起重机", "磁吸式桥式起重机", STEEL, 9, "额定起重量 20 t；跨度 28.5 m",
                    "截图设备为磁吸式；载荷定义、吊具与保磁柜参数待供货确认。",
                    crane(b("MAG", "磁吸吊具", m("CURRENT", "磁吸电流", "A"), m("BACKUP", "保磁状态", "状态")))),
            new Row("S16", "C型吊具桥式起重机", "C型吊具桥式起重机", STEEL, 4, "额定起重量 32 t；跨度 28.5 m",
                    "截图设备为C型吊具；整机额定量不等于卷钢净重限制。",
                    crane(b("C-HOOK", "C型吊具", m("LOAD", "起升载荷", "t")))),
            new Row("S17", "桥式起重机", "桥式起重机", STEEL, 2, "额定起重量 50 t；跨度 16.5 m",
                    "是否属于其余13台同一库区、主副钩配置均待确认。",
                    crane(b("HOOK", "吊钩与卷筒", m("LOAD", "起升载荷", "t")))),
            new Row("S18", "汽车衡", "汽车衡", STEEL, 2, "最大秤量 100 t",
                    "是否与粉料线共用及检定口径待确认，不生成额外衡器。",
                    List.of(b("IND", "称重仪表", m("MASS", "称量值", "kg"), m("STABLE", "读数稳定反馈", "状态")))),
            new Row("S19", "轨道衡", "轨道衡", STEEL, 1, "最大秤量 100 t",
                    "静态或动态用途及检定口径待确认。",
                    List.of(b("IND", "称重仪表", m("MASS", "称量值", "kg"), m("STABLE", "读数状态", "状态"))))
    );

    // Extra design locations are separate from the original import so existing point codes never change.
    static List<Part> additions(Row row) {
        var result = new java.util.ArrayList<Part>();
        if (row.ref().equals("P01")) {
            result.add(b("TOP", "仓顶进料口", m("BLOCK", "入口堵料反馈", "状态")));
            result.add(b("HIGH", "独立高位开关", m("HIGH", "高料位实际反馈", "状态")));
            result.add(b("CONE", "锥斗与助流支路", m("AIR", "助流气压", "kPa"), m("BLOCK", "出料堵塞反馈", "状态")));
            result.add(b("WALL", "仓壁与支承", m("TILT", "仓体倾角", "°")));
            result.add(b("LOW", "低位检测", m("LOW", "低料位实际反馈", "状态")));
        }
        if (List.of("P02", "P04", "P09").contains(row.ref())) {
            result.add(b("INLET", "捕集罩与进气管", m("NEG", "入口静压", "Pa")));
            result.add(b("BIN", "灰斗与排灰机构", m("HIGH", "灰斗高位反馈", "状态"), m("RUN", "排灰运行反馈", "状态")));
            result.add(b("OUT", "排气段", m("DUST", "出口粉尘浓度", "mg/m³")));
        }
        if (row.ref().equals("P03")) {
            result.add(b("FABRIC", "透气层", m("DP", "透气层压差", "Pa")));
            result.add(b("FEED", "进料分配阀", m("POS", "阀位反馈", "%")));
            result.add(b("OUT", "下料口", m("BLOCK", "积料反馈", "状态")));
        }
        if (row.ref().equals("P05")) {
            result.add(b("HEAD", "头轮轴承", m("TEMP", "轴承温度", "℃"), m("SPEED", "头轴转速", "r/min")));
            result.add(b("GEAR", "减速箱", m("OIL", "润滑油温", "℃")));
            result.add(b("CHAIN", "板链与料斗", m("OFFSET", "链条跑偏反馈", "状态")));
            result.add(b("BOOT", "底座进料斗", m("HIGH", "底座积料反馈", "状态")));
            result.add(b("OUT", "顶部出料口", m("BLOCK", "卸料堵塞反馈", "状态")));
        }
        if (row.ref().equals("P06")) {
            result.add(b("ROTOR", "叶轮与主轴", m("SPEED", "主轴转速", "r/min")));
            result.add(b("INLET", "进风口", m("FLOW", "入口风量", "m³/h")));
            result.add(b("REAR", "非驱动端轴承", m("TEMP", "轴承温度", "℃"), m("VIB", "轴承振动速度", "mm/s")));
        }
        if (row.ref().equals("P07")) {
            result.add(b("LIFT", "举升油缸", m("STROKE", "油缸行程", "mm")));
            result.add(b("CAR", "行走底盘", m("SPEED", "移动速度", "m/s"), m("BRAKE", "制动反馈", "状态")));
            result.add(b("PUMP", "液压泵站", m("TEMP", "液压油温", "℃"), m("CURRENT", "泵电流", "A")));
            result.add(b("BASE", "支腿与底座", m("LEVEL", "水平偏角", "°")));
        }
        if (row.ref().equals("P08")) {
            result.add(b("GATE", "出口闸阀", m("OPEN", "打开到位反馈", "状态"), m("CLOSED", "关闭到位反馈", "状态")));
            result.add(b("FRAME", "钢结构支承", m("VIB", "支承振动", "mm/s")));
            result.add(b("OUT", "出口溜管", m("BLOCK", "堵料反馈", "状态")));
        }
        if (row.ref().equals("P10")) {
            result.add(b("INTAKE", "进气过滤器", m("DP", "进气压差", "kPa")));
            result.add(b("SEP", "油气分离器", m("DP", "油分压差", "kPa")));
            result.add(b("COOL", "冷却器", m("TIN", "入口温度", "℃"), m("TOUT", "出口温度", "℃")));
            result.add(b("OIL", "润滑回路", m("TEMP", "油温", "℃"), m("PRESS", "供油压力", "MPa")));
            result.add(b("EXIT", "供气出口", m("FLOW", "排气量", "m³/min")));
        }
        if (row.ref().equals("P11")) {
            result.add(b("WINCH", "升降卷扬机构", m("CURRENT", "提升电流", "A"), m("TOP", "上限位反馈", "状态")));
            result.add(b("HEAD", "伸缩装车头", m("FULL", "料满反馈", "状态")));
            result.add(b("VENT", "回气收尘支路", m("PRESS", "支路静压", "Pa")));
            result.add(b("SLEEVE", "伸缩套管", m("SLACK", "松绳反馈", "状态")));
        }
        if (List.of("P12", "S14", "S15", "S16", "S17").contains(row.ref())) {
            result.add(b("TROLLEY", "小车横移机构", m("POS", "小车位置", "m"), m("CURRENT", "横移电流", "A")));
            result.add(b("LEFT", "左侧大车驱动", m("TEMP", "驱动轴承温度", "℃"), m("CURRENT", "左侧电流", "A")));
            result.add(b("RIGHT", "右侧大车驱动", m("TEMP", "驱动轴承温度", "℃"), m("CURRENT", "右侧电流", "A")));
            result.add(b("DRUM", "卷筒与钢丝绳", m("HEIGHT", "实际起升高度", "m"), m("LIMIT", "起升限位反馈", "状态")));
            result.add(b("BOX", "电控柜", m("TEMP", "柜内温度", "℃"), m("FAULT", "变频器故障反馈", "状态")));
            result.add(b("GIRDER", "主梁跨中", m("DEFLECTION", "跨中挠度", "mm")));
        }
        if (List.of("P12", "S14").contains(row.ref())) {
            result.add(b("WIND", "防风监测", m("WIND", "现场风速", "m/s")));
        }
        if (row.ref().equals("S15")) {
            result.add(b("RECT", "整流与保磁柜", m("VOLT", "励磁电压", "V"), m("TEMP", "整流柜温度", "℃")));
            result.add(b("COIL", "电磁铁线圈", m("TEMP", "线圈温度", "℃")));
        }
        if (List.of("S18", "S19").contains(row.ref())) {
            result.add(b("DECK", "承载台面", m("TILT", "台面倾角", "°")));
            result.add(b("CELL", "称重传感器组", m("FAULT", "通道故障反馈", "状态")));
            result.add(b("JBOX", "接线箱", m("HUM", "箱内相对湿度", "%")));
            result.add(b("BASE", "基础与限位", m("GAP", "限位间隙", "mm")));
        }
        if (row.ref().equals("S18")) {
            result.add(b("IR", "车辆定位检测", m("IN", "车辆就位反馈", "状态")));
        }
        if (row.ref().equals("S19")) {
            result.add(b("WHEEL", "车轮检测器", m("SPEED", "过衡速度", "km/h"), m("AXLE", "计轴状态", "状态")));
            result.add(b("RAIL", "引轨与秤轨", m("VIB", "轨道振动", "mm/s")));
        }
        if (row.ref().equals("P09")) {
            for (int i=1;i<=5;i++) result.add(b("CELL"+i, "第"+i+"过滤室", m("DP", "分室压差", "Pa")));
        }
        return List.copyOf(result);
    }

    static List<Entry> instances() { return ROWS.stream().flatMap(r -> r.instances().stream()).toList(); }
    private ClientEquipmentCatalog() {}
}
