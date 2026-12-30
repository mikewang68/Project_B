package com.bproject.safety.module.projection.overview;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * 安全态势首页只读投影 DTO（聚合自 Alert / AiEvent 权威源，不建独立业务库）。
 * 人员定位来源由 positionSource 单独标识，reportedAt 仅来自定位上报。
 * 风险状态（risk/state）为 LIVE RISK OVERLAY，由未关闭高风险 Alert 实时覆盖。
 */
public final class OverviewDtos {

    private OverviewDtos() {
    }

    public record OverviewSummary(
            int onDuty,
            int deviceOnline,
            int deviceTotal,
            long activeAlerts,
            long processingAlerts,
            long urgentAlerts,
            long severeAlerts,
            long pendingAi,
            int riskyDevices,
            boolean onDutyDemo,
            boolean deviceDemo,
            boolean riskyDevicesDemo) {
    }

    public record MapPoint(double x, double y) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MapPerson(String id, String name, String team, String status, int battery,
                            String area, String risk, String state, double x, double y, boolean liveOverlay,
                            String positioningQuality, String braceletStatus, String lastUpdated,
                            String reportedAt, String positionSource,
                            String zoneStatus, String zoneStatusLabel, String zoneFence,
                            Integer zoneRecoverInSeconds, Boolean zoneReviewRequired,
                            String zoneLastReviewBy, String zoneLastReviewAt) {
    }

    /** 设备地图标点；lengthM 为东西向（X 轴）尺寸（米），widthM 为南北向（Y 轴）尺寸（米），当前按设备类型取默认值。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MapEquipment(String id, String name, String type, String state, double x, double y,
                               boolean liveOverlay, Double lengthM, Double widthM, String status) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MapFence(String id, String name, String tone, String area, List<MapPoint> polygon,
                           String kind, String status, double bufferDistance,
                           Boolean dynamicActive, String activeReason, List<String> linkedDeviceIds,
                           List<List<MapPoint>> holes) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MapCollisionPair(String id, String fromId, String toId, Double distance, Double relSpeed,
                                   String direction, String risk, String state, boolean radarDown,
                                   String alertId, boolean live,
                                   Double lateralOffset, Double verticalClearance, Double hookHeight,
                                   Double vehicleHeight, Boolean collinear, Double ttcSeconds,
                                   String mitigationCode, String mitigationLabel) {
    }

    /** baseDemo=true 表示人员/设备/围栏坐标为 Demo 底图；liveOverlay=true 表示风险覆盖来自真实 Alert；simulatorEnabled 表示是否允许演示模拟控制。 */
    public record OverviewMap(boolean baseDemo, boolean liveOverlay,
                              List<MapPerson> people, List<MapEquipment> equipment, List<MapFence> fences,
                              List<MapCollisionPair> collisionPairs,
                              boolean simulatorEnabled) {
        public OverviewMap(boolean baseDemo, boolean liveOverlay,
                           List<MapPerson> people, List<MapEquipment> equipment, List<MapFence> fences,
                           List<MapCollisionPair> collisionPairs) {
            this(baseDemo, liveOverlay, people, equipment, fences, collisionPairs, false);
        }
    }

    /** time 为时分秒文字，at 为带日期的规范时间。 */
    public record FeedTimeline(String time, String title, String detail, java.time.OffsetDateTime at) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FeedItem(String id, String title, String level, String summary, String time,
                           String area, String objectName, String status, List<FeedTimeline> timeline) {
    }

    public record OverviewFeed(List<FeedItem> list) {
    }

    public record OverviewTrend(boolean demo, List<TrendPoint> points) {
    }

    public record TrendPoint(String label, int total, int high) {
    }

    public record OverviewDistribution(List<DistributionItem> items) {
    }

    public record DistributionItem(String type, int count) {
    }
}
