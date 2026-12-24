package com.bproject.safety.module.collision.model;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 设备配对实时状态（Backend Demo）：一对设备（如转运车辆↔翻箱机）共享一份距离 / 风险 / 联动状态。
 * 由 Service 单线程语义内修改，不暴露为独立“碰撞告警库”——风险处置仍进入 Alert 主链。
 */
public class PairState {

    public final String currentId;
    public final String relatedId;
    public final String pairId;
    public double distance;
    public double relSpeed;
    public String direction;
    public int radarQuality;
    /** 碰撞风险机器 code（SAFE/WARNING/SEVERE/URGENT）。 */
    public String riskCode;
    /** 感知健康机器 code（NORMAL/UNCERTAIN/RADAR_DOWN）；雷达断数时为 UNCERTAIN。 */
    public String healthCode = SensorHealth.NORMAL;
    public boolean radarDown;
    public boolean deviceStopped;
    public boolean controlFailure;
    public String plcStatus = "待命";
    public int approachIndex;
    public List<DistancePoint> trend = new ArrayList<>();
    public List<CollisionStep> steps = new ArrayList<>();
    public String activeAlertId;
    public OffsetDateTime updatedAt;
    /** 多维防碰撞判定因子（横向偏距、垂直净空、吊具/车高、是否共线、预计碰撞时间、缓解原因）。 */
    public Double lateralOffset;
    public Double verticalClearance;
    public Double hookHeight;
    public Double vehicleHeight;
    public Boolean collinear;
    public Double ttcSeconds;
    public String mitigationCode;
    public String mitigationLabel;

    public PairState(String currentId, String relatedId, double initDistance, List<DistancePoint> initTrend) {
        this(currentId, relatedId, null, initDistance, initTrend);
    }

    public PairState(String currentId, String relatedId, String pairId, double initDistance, List<DistancePoint> initTrend) {
        this.currentId = currentId;
        this.relatedId = relatedId;
        this.pairId = pairId;
        this.distance = initDistance;
        this.relSpeed = 1.2;
        this.direction = "接近";
        this.radarQuality = 97;
        this.riskCode = CollisionRiskLevels.SAFE;
        this.healthCode = SensorHealth.NORMAL;
        this.trend = new ArrayList<>(initTrend);
        this.steps = initialSteps();
    }

    public List<CollisionStep> initialSteps() {
        List<CollisionStep> steps = baseSteps();
        return pairId == null ? steps : new ArrayList<>(steps.subList(0, 2));
    }

    public static List<CollisionStep> baseSteps() {
        return new ArrayList<>(List.of(
                new CollisionStep("detect", "风险检测", "waiting", "综合距离与运动趋势"),
                new CollisionStep("alarm", "声光提醒", "waiting", "现场声光设备待命"),
                new CollisionStep("driver", "司机提醒", "waiting", "车载终端待命"),
                new CollisionStep("slow", "减速建议", "waiting", "等待风险等级触发（作业条件建议）"),
                new CollisionStep("stop", "本体安全保护", "waiting", "本体安全保护由设备侧 PLC 独立执行，平台仅监视"),
                new CollisionStep("plc", "PLC 状态回执", "waiting", "等待设备侧本体安全状态回执")));
    }
}
