package com.bproject.safety.module.interlock;

import java.util.List;
import java.util.Locale;

/** 六层安全联锁定义（规格书 5.2）与节点在线监视状态（规格书 5.6）。 */
public final class SixLayerInterlock {
    private SixLayerInterlock() {}

    /** 六层联锁定义：编码、层序号、名称、保护含义。 */
    public record LayerDef(String code, int layerNo, String name, String description) {}

    public static final String L1 = "L1_PRECONDITION";
    public static final String L2 = "L2_POSTURE";
    public static final String L3 = "L3_PROCESS";
    public static final String L4 = "L4_ZONE";
    public static final String L5 = "L5_WIND";
    public static final String L6 = "L6_MAINTENANCE";

    public static final List<LayerDef> LAYERS = List.of(
            new LayerDef(L1, 1, "吊具及工位状态前置联锁", "锁销未锁止、吸力不足、回转未归零时禁止起升"),
            new LayerDef(L2, 2, "姿态异常联锁", "货物摆幅、扭转、挠度超限时自动减速停机"),
            new LayerDef(L3, 3, "工位工序联锁", "上道工序未完成、工位未空闲时禁止下道工序启动"),
            new LayerDef(L4, 4, "区域安全联锁", "设备间距不足、人员入侵时自动减速避让或急停"),
            new LayerDef(L5, 5, "风速联锁", "风速超限时禁止吊载并强制锚定"),
            new LayerDef(L6, 6, "检修联锁", "设备进入检修状态时封锁作业区并禁止远程指令")
    );

    public static LayerDef findLayer(String code) {
        if (code == null) return null;
        String c = code.trim().toUpperCase(Locale.ROOT);
        for (LayerDef d : LAYERS) {
            if (d.code().equals(c) || ("L" + d.layerNo()).equals(c)) return d;
        }
        return null;
    }

    /** 节点监视状态：ACTIVE 正常生效 / TRIPPED 保护动作中 / OFFLINE 节点离线或心跳超时 / FAULT 状态异常 / SHIELDED 联锁被屏蔽。 */
    public static final String ACTIVE = "ACTIVE";
    public static final String TRIPPED = "TRIPPED";
    public static final String OFFLINE = "OFFLINE";
    public static final String FAULT = "FAULT";
    public static final String SHIELDED = "SHIELDED";

    public static String label(String state) {
        if (state == null) return "未知";
        return switch (state) {
            case ACTIVE -> "正常生效";
            case TRIPPED -> "保护动作中";
            case OFFLINE -> "节点离线";
            case FAULT -> "状态异常";
            case SHIELDED -> "联锁被屏蔽";
            default -> state;
        };
    }

    public static boolean isValidState(String state) {
        return ACTIVE.equals(state) || TRIPPED.equals(state) || OFFLINE.equals(state)
                || FAULT.equals(state) || SHIELDED.equals(state);
    }

    /** 解析上报状态（支持中文标签或机器码），无法识别返回 null。 */
    public static String normalizeState(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (isValidState(s.toUpperCase(Locale.ROOT))) return s.toUpperCase(Locale.ROOT);
        for (String key : new String[]{ACTIVE, TRIPPED, OFFLINE, FAULT, SHIELDED}) {
            if (label(key).equals(s)) return key;
        }
        return null;
    }
}
