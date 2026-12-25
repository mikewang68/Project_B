package com.bproject.safety.module.fence.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Backend Demo 阶段的轻量电子围栏模型（非 GIS 正式模型，polygon 沿用前端百分比坐标）。
 * 字段与前端 types/fence.ts 的 FenceRecord 对齐。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DemoFence {

    public String id;
    public String name;
    /** 危险区域 / 设备区域 / 临时围栏 / 预警区域 / 授权区域。 */
    public String kind;
    /** danger / warning / normal / temporary（前端配色口径）。 */
    public String tone;
    public String area;
    /** 风险等级机器 code（RiskLevels：NORMAL/WARNING/SEVERE/URGENT，权威）；中文由 {@link #getRiskLevel()} 派生。 */
    public String riskCode;
    public String version;
    /** 围栏生命周期状态机器 code（FenceStatuses，权威）；中文由 {@link #getStatus()} 派生。 */
    public String statusCode;
    public String effectiveAt;
    public String expiresAt;
    public String teams;
    public String approver;
    public int edgeSynced;
    public int edgeTotal = 4;
    public List<FencePoint> polygon = new ArrayList<>();
    /** 镂空内环列表（如露天堆放区扣除维修间、轮胎起重机区扣除卫生间、散料门吊扣除翻箱室）。为空时不序列化。 */
    public List<List<FencePoint>> holes;
    /** 物理围栏外围逻辑缓冲区距离（百分比/米，默认 5.0），用于形成预警隔离带。 */
    public double bufferDistance = 5.0;
    /** 预计算的外围逻辑缓冲区（隔离带）多边形顶点，供地图渲染预警外圈。 */
    public List<FencePoint> bufferPolygon = new ArrayList<>();
    public List<EdgeNode> nodes = new ArrayList<>();
    /** 关联设备编号（主要用于「设备区域」围栏，任意关联设备运行时自动升级为动态禁区）。 */
    public List<String> linkedDeviceIds = new ArrayList<>();
    /** 运行态派生：当前是否因设备运行而激活为动态禁区（仅「设备区域」有效）。 */
    public Boolean dynamicActive;
    /** 运行态派生：动态激活原因（如「翻箱机 02 运行中」）。 */
    public String activeReason;
    public OffsetDateTime createdAt;
    public OffsetDateTime updatedAt;
    /** 逻辑删除标记（true 为已删除，查询统一过滤）。 */
    public boolean isDeleted = false;
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String projectId;
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String regionId;
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String subsystemCode;

    public com.bproject.iam.context.ScopeTriple scope() {
        if (projectId == null || projectId.isBlank()
                || regionId == null || regionId.isBlank()
                || subsystemCode == null || subsystemCode.isBlank()) {
            return null;
        }
        return new com.bproject.iam.context.ScopeTriple(projectId, regionId, subsystemCode);
    }

    /** 风险等级中文标签（由 riskCode 派生，API 兼容）。 */
    @com.fasterxml.jackson.annotation.JsonProperty("riskLevel")
    public String getRiskLevel() {
        return com.bproject.safety.module.alert.model.RiskLevels.label(riskCode);
    }

    /** 围栏状态中文标签（由 statusCode 派生，API 兼容）。 */
    @com.fasterxml.jackson.annotation.JsonProperty("status")
    public String getStatus() {
        return FenceStatuses.label(statusCode);
    }

    public static List<EdgeNode> pendingNodes() {
        return new ArrayList<>(List.of(
                new EdgeNode("EDGE-01", EdgeNode.PENDING),
                new EdgeNode("EDGE-02", EdgeNode.PENDING),
                new EdgeNode("EDGE-03", EdgeNode.PENDING),
                new EdgeNode("EDGE-04", EdgeNode.PENDING)));
    }

    public static List<EdgeNode> successNodes() {
        return new ArrayList<>(List.of(
                new EdgeNode("EDGE-01", EdgeNode.SUCCESS),
                new EdgeNode("EDGE-02", EdgeNode.SUCCESS),
                new EdgeNode("EDGE-03", EdgeNode.SUCCESS),
                new EdgeNode("EDGE-04", EdgeNode.SUCCESS)));
    }

    /**
     * 整体副本（polygon 的 FencePoint、nodes 的 EdgeNode 均为不可变 record，浅拷贝集合即可）。
     * Repository 的 copy-on-read/write 依赖本方法切断内部对象引用泄漏。
     */
    public DemoFence copy() {
        DemoFence f = new DemoFence();
        f.id = id;
        f.name = name;
        f.kind = kind;
        f.tone = tone;
        f.area = area;
        f.riskCode = riskCode;
        f.version = version;
        f.statusCode = statusCode;
        f.effectiveAt = effectiveAt;
        f.expiresAt = expiresAt;
        f.teams = teams;
        f.approver = approver;
        f.edgeSynced = edgeSynced;
        f.edgeTotal = edgeTotal;
        f.polygon = polygon == null ? new ArrayList<>() : new ArrayList<>(polygon);
        if (holes != null && !holes.isEmpty()) {
            List<List<FencePoint>> copiedHoles = new ArrayList<>(holes.size());
            for (List<FencePoint> hole : holes) {
                if (hole != null) {
                    copiedHoles.add(new ArrayList<>(hole));
                }
            }
            f.holes = copiedHoles;
        } else {
            f.holes = null;
        }
        f.bufferDistance = bufferDistance;
        f.bufferPolygon = bufferPolygon == null ? new ArrayList<>() : new ArrayList<>(bufferPolygon);
        f.nodes = nodes == null ? new ArrayList<>() : new ArrayList<>(nodes);
        f.linkedDeviceIds = linkedDeviceIds == null ? new ArrayList<>() : new ArrayList<>(linkedDeviceIds);
        f.dynamicActive = dynamicActive;
        f.activeReason = activeReason;
        f.createdAt = createdAt;
        f.updatedAt = updatedAt;
        f.isDeleted = isDeleted;
        f.projectId = projectId;
        f.regionId = regionId;
        f.subsystemCode = subsystemCode;
        return f;
    }
}
