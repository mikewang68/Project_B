package com.bproject.ehm.asset.localcatalog;

import com.bproject.ehm.asset.domain.model.DeviceDossier.PlanningReference;

/** Published engineering examples. No setpoints, serial numbers or commissioning assertions. */
final class EquipmentReferences {
    private EquipmentReferences() {}
    static PlanningReference forRow(ClientEquipmentCatalog.Row r) {
        String requirement = r.requirement().isBlank() ? "清单未注明规格" : r.requirement();
        return switch (r.ref()) {
            case "P01" -> new PlanningReference(r.ref(), "河南实荣", "焊接钢板仓 · 中盐粉煤灰工程构型",
                    "粉料储存 / 仓顶进料至锥斗出料", requirement, "案例单仓直径 6.6 m、高 24 m，焊接钢板结构",
                    "对比连续料位和高位开关，巡检仓壁焊缝、排气口和锥斗结拱", "非标案例。容量和仓号映射待定；料位不是结算库存。",
                    "https://www.sronsilo.com.cn/references/cnsic-inner-mongolia-fly-ash-silo-project-phase-ii.html");
            case "P02" -> new PlanningReference(r.ref(), "武汉森源蓝天", "CMC-96",
                    "仓顶排气除尘", requirement, "96 袋，过滤面积 72 m²，处理风量 3460–8650 m³/h",
                    "结合压差与脉冲气压核查糊袋、破袋和清灰阀泄漏", "风机是否独立供货、7.5 kW 配套待核。",
                    "https://www.whsylt.com/products_detail/23.html");
            case "P03" -> new PlanningReference(r.ref(), "河南实荣", "XZ315",
                    "仓顶及拆箱区 / 粉料气力输送", requirement, "槽宽 315 mm；水泥、倾角 6° 时样本能力 120 t/h",
                    "比较支路风量和风室压力，检查透气层受潮、破损与出口积料", "不能将水泥工况套用于粉煤灰，实际倾角待测。",
                    "https://www.sronsilo.com.cn/silo-systems/material-handling-system/feeding-system/air-chute.html");
            case "P04" -> new PlanningReference(r.ref(), "洛阳中德", "DMC80",
                    "转运点 / 斜槽与提升机入口", requirement, "80 袋，过滤面积 60 m²，处理风量 2880–7200 m³/h，配套 5.5 kW",
                    "分支检查罩口负压、滤袋和脉冲阀，复核灰斗排灰", "吸尘点与提升机服务关系待核。",
                    "https://www.lyzdzg.cn/p278.html");
            case "P05" -> new PlanningReference(r.ref(), "河南浩明", "NE200 板链斗式提升机",
                    "卸料室至仓顶 / 垂直提升", requirement, "210 m³/h，斗速约 0.5 m/s，斗容 84.6 L，斗距 500 mm",
                    "对比头尾轴速度，排查链条松弛、料斗干涉、轴承过热及底座积料", "参考板链构型，未验证 185 kW 高原传动配置。",
                    "https://www.hnhmjx.cn/3.html");
            case "P06" -> new PlanningReference(r.ref(), "河南鸿基", "9-19 No.4.5A",
                    "斜槽供风支路", requirement, "2900 r/min，5.5 kW；样本风量 1174–2504 m³/h，对应全压 4603–4112 Pa",
                    "同转速下核对压量曲线、叶轮积灰、轴承温升与振动", "高原空气密度需修正；全压不同于出口表压。",
                    "https://www.zkgufengji.com/productDetail-11.html");
            case "P07" -> new PlanningReference(r.ref(), "山东新普锐", "PRE-MCL-30SS",
                    "拆箱房 / 集装箱移动与翻转", requirement, "20 ft 箱，最大箱重 30 t，举升角 ±90°，动力 18.5 kW",
                    "核对夹紧实际反馈、角度与液压变化，检查行走制动和油路泄漏", "样本动力低于清单 30 kW；不是铁路整车翻车机。",
                    "https://sdprss.com/products/jizhuangxiangfanzhuanji/shuangtongdaoyidongshijizhuangxiangfanzhuanji.html");
            case "P08" -> new PlanningReference(r.ref(), "钢结构非标总成 / 新乡高服部件参考", "接料斗 + YZS-30-4 激振器（选配）",
                    "卸料室 / 接料及下料", requirement, "参考激振电机单台 1.5 kW、激振力 30 kN；整斗几何尺寸待定",
                    "核查斗壁磨损、焊缝、架桥积料、支承松动和出口闸阀", "YZS 仅为部件型号，不能由 3 kW 反推数量。",
                    "https://www.gfzddj.com/djsw/142.html");
            case "P09" -> new PlanningReference(r.ref(), "江苏鹏飞", "PPCS96-5",
                    "半封闭拆箱房 / 粉尘捕集", requirement, "5 室，风量 33400 m³/h，总过滤面积 465 m²，净面积 372 m²",
                    "结合各分室压差检查清灰次序、滤袋和灰斗积灰", "55 kW 风机与分室配置需复核。",
                    "https://www.js-pengfei.com/shop/supply/71418303.html");
            case "P10" -> new PlanningReference(r.ref(), "开山", "LG55-8GA",
                    "拆箱区 / 清灰及气动供气", requirement, "喷油螺杆机，0.8 MPa、10.50 m³/min、55 kW",
                    "加载时检查排温、油分压差及冷却器温差，排查进气堵塞", "地面样本，实际高原排气量和电机降额待核。",
                    "https://www.kaishan-group.com/cnproducts/16-Kaishan-LG-Series-Screw-Air-Compressor.html");
            case "P11" -> new PlanningReference(r.ref(), "青岛松灵", "SZJ 系列伸缩式干灰散装机",
                    "筒仓出料 / 罐车装料口", requirement, "伸缩装车头、升降机构、排气收尘及料位检测构型",
                    "核对装车头行程、卷扬同步、料满检测和底阀关闭反馈", "核心机型参考；整套 9 kW 分配及计量接口待核。",
                    "https://www.cnpowder.com.cn/show/ns25235/product_170409.html");
            case "P12" -> new PlanningReference(r.ref(), "卫华集团", "GJM40.5t-30m",
                    "铁路粉料卸车 / 集装箱吊运至翻箱工位", requirement, "铁路专用线案例：40.5 t、跨度 30 m，单悬臂轨道式门机",
                    "逐角核查四个旋锁，检查起升制动、左右走行同步和防风装置", "案例规格不是采购载荷，箱型及吊具下净载待核。",
                    "https://www.cranewh.com/detail/5058.html");
            case "S14" -> new PlanningReference(r.ref(), "河南卫华", "MG 双梁吊钩门机 · 40 t / 30 m 配型",
                    "钢材铁路卸车 / 库外转接区", requirement, "双梁门架、卷扬小车、吊钩组及两侧轨道走行机构",
                    "核查起升载荷、钢丝绳排绳、左右大车偏斜、防风和制动反馈", "吨位、跨度及电源来自清单，工作级别和起升高度待核。",
                    "https://www.craneweihua.com/findproduct/26");
            case "S15" -> new PlanningReference(r.ref(), "河南卫华", "QC 电磁挂梁桥机 · 20 t 配型",
                    "钢材库内 / 成捆螺纹钢吊运", requirement, "电磁挂梁，平行轴起升、小车集中驱动、大车两侧独立驱动",
                    "核对励磁电流、电压、线圈温升、备用电源及保磁反馈", "磁体数量和挂梁自重待核，电流不能单独证明吸持可靠。",
                    "https://www.craneweihua.com/findproduct/22");
            case "S16" -> new PlanningReference(r.ref(), "河南卫华 QD 平台 / 卧卷吊具构型", "QD 双梁桥机 + C 型钩 · 32 t 配型",
                    "钢材库内 / 卷钢搬运", requirement, "双梁小车式，卧卷 C 型吊具；几何适配按内径、卷宽与重心核算",
                    "检查钩口开度、磨损、保护垫及焊缝；核对起升载荷与制动", "机械钩不假设开合反馈；32 t 不是净卷重许可。",
                    "https://www.craneweihua.com/findproduct/10/");
            case "S17" -> new PlanningReference(r.ref(), "河南卫华", "QD 双梁吊钩桥机 · 50 t 配型",
                    "钢材储装区 / 重件吊运", requirement, "室内双梁吊钩平台，样本提供 A5、A6 工作级别选项",
                    "核查卷筒、绳槽、吊钩防脱及两侧驱动，检查制动器磨损", "主副钩配置及库跨分配待确认。",
                    "https://www.craneweihua.com/findproduct/10/");
            case "S18" -> new PlanningReference(r.ref(), "加斯特", "SCS-100T 数字汽车衡",
                    "公路过磅 / 汽车称重工位", requirement, "样本台面 3 × 18 m，分度值 20 kg，准确度等级 III",
                    "核对零点、偏载、各传感通道、台面限位与基础沉降", "台面和通道数待确认；以正式检定为准。",
                    "https://www.qdjust.com/car/14.html");
            case "S19" -> new PlanningReference(r.ref(), "山东金钟", "ZGU-100-DG 自动轨道衡",
                    "铁路过衡 / 车轮识别及称量", requirement, "单台面无基坑，轨长 3.6 m，轨距 1.435 m，100 t，准确度等级 1",
                    "校核车轮触发、方向、过衡速度及称量通道，检查引轨和秤轨接缝", "动态样本，现场计量方式待定；不签发铁路放行。",
                    "https://www.jinzhong.com.cn/Upload/Images/ChanPinXiangQing/%E8%87%AA%E5%8A%A8%E8%BD%A8%E9%81%93%E8%A1%A1.pdf");
            default -> throw new IllegalArgumentException("Missing equipment reference: " + r.ref());
        };
    }
}
