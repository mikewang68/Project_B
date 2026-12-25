package com.bdemo.sys.log.task.dto;

import java.util.Map;

/**
 * 单条任务操作日志上报事件（与 sys.sys_task_event_log 列契约对应）。
 */
public class TaskEventItemRequest {
    private String clientEventId;
    private String taskId;
    private String rootTaskId;
    private String traceId;
    private String sessionId;
    private String eventTime;
    private String projectId;
    private String regionId;
    private String subsystemCode;
    private String actionType;
    private String actionCode;
    private String menuKey;
    private Integer stepSeq;
    private String objectType;
    private String objectId;
    private String deviceCode;
    private String locationCode;
    private String targetLocationCode;
    private String cargoInfo;
    private String statusCode;
    private String outcomeSummary;
    private Integer durationMs;
    private Map<String, Object> params;
    private String sourceKind;
    private String actorUserId;
    private String username;
    private String roleCode;

    public String getClientEventId() { return clientEventId; }
    public void setClientEventId(String v) { this.clientEventId = v; }
    public String getTaskId() { return taskId; }
    public void setTaskId(String v) { this.taskId = v; }
    public String getRootTaskId() { return rootTaskId; }
    public void setRootTaskId(String v) { this.rootTaskId = v; }
    public String getTraceId() { return traceId; }
    public void setTraceId(String v) { this.traceId = v; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String v) { this.sessionId = v; }
    public String getEventTime() { return eventTime; }
    public void setEventTime(String v) { this.eventTime = v; }
    public String getProjectId() { return projectId; }
    public void setProjectId(String v) { this.projectId = v; }
    public String getRegionId() { return regionId; }
    public void setRegionId(String v) { this.regionId = v; }
    public String getSubsystemCode() { return subsystemCode; }
    public void setSubsystemCode(String v) { this.subsystemCode = v; }
    public String getActionType() { return actionType; }
    public void setActionType(String v) { this.actionType = v; }
    public String getActionCode() { return actionCode; }
    public void setActionCode(String v) { this.actionCode = v; }
    public String getMenuKey() { return menuKey; }
    public void setMenuKey(String v) { this.menuKey = v; }
    public Integer getStepSeq() { return stepSeq; }
    public void setStepSeq(Integer v) { this.stepSeq = v; }
    public String getObjectType() { return objectType; }
    public void setObjectType(String v) { this.objectType = v; }
    public String getObjectId() { return objectId; }
    public void setObjectId(String v) { this.objectId = v; }
    public String getDeviceCode() { return deviceCode; }
    public void setDeviceCode(String v) { this.deviceCode = v; }
    public String getLocationCode() { return locationCode; }
    public void setLocationCode(String v) { this.locationCode = v; }
    public String getTargetLocationCode() { return targetLocationCode; }
    public void setTargetLocationCode(String v) { this.targetLocationCode = v; }
    public String getCargoInfo() { return cargoInfo; }
    public void setCargoInfo(String v) { this.cargoInfo = v; }
    public String getStatusCode() { return statusCode; }
    public void setStatusCode(String v) { this.statusCode = v; }
    public String getOutcomeSummary() { return outcomeSummary; }
    public void setOutcomeSummary(String v) { this.outcomeSummary = v; }
    public Integer getDurationMs() { return durationMs; }
    public void setDurationMs(Integer v) { this.durationMs = v; }
    public Map<String, Object> getParams() { return params; }
    public void setParams(Map<String, Object> v) { this.params = v; }
    public String getSourceKind() { return sourceKind; }
    public void setSourceKind(String v) { this.sourceKind = v; }
    public String getActorUserId() { return actorUserId; }
    public void setActorUserId(String v) { this.actorUserId = v; }
    public String getUsername() { return username; }
    public void setUsername(String v) { this.username = v; }
    public String getRoleCode() { return roleCode; }
    public void setRoleCode(String v) { this.roleCode = v; }
}
