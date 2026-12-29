package com.bdemo.sys.log.task;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.common.R;
import com.bdemo.sys.common.WebUtils;
import com.bdemo.sys.log.LogService;
import com.bdemo.sys.log.task.dto.TaskEventBatchRequest;
import com.bdemo.sys.security.JwtAuthFilter;
import com.bdemo.sys.security.LoginUser;
import com.bdemo.sys.security.RequirePerm;
import com.bdemo.sys.security.SysSsoSessions;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * TaskID 任务操作日志汇聚接口（挂载在 /logs/** 前缀下，天然符合 ContextActionInterceptor 菜单白名单映射 SYS:logs）。
 *
 * - POST /logs/task-events：供各业务后端持 X-SSO-Service-Token 批量上报（也支持已登录用户写本系统日志）；
 * - GET  /logs/task-events/tasks：查询任务索引列表（登录用户按 UserContext 范围裁剪，或机器 Token 供 DTS 网关代拉）；
 * - GET  /logs/task-events/tasks/{taskId}/timeline：按 TaskID 拉取升序全流程步骤（回放数据源）；
 * - GET  /logs/task-events/tasks/{taskId}/export：按 TaskID 导出 UTF-8 BOM CSV（供 Excel 打开与审计留档）。
 */
@RestController
@RequestMapping("/logs/task-events")
public class TaskEventLogController {

    private final TaskEventLogService taskEventLogService;
    private final LogService logService;

    @Autowired(required = false)
    private SysSsoSessions ssoSessions;

    public TaskEventLogController(TaskEventLogService taskEventLogService, LogService logService) {
        this.taskEventLogService = taskEventLogService;
        this.logService = logService;
    }

    @PostMapping
    public R<Map<String, Object>> ingest(
            @RequestBody TaskEventBatchRequest body,
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken,
            HttpServletRequest http) {
        LoginUser current = JwtAuthFilter.currentUser();
        String boundSub = null;
        if (current == null) {
            if (ssoSessions == null || serviceToken == null || serviceToken.isBlank()) {
                throw BizException.unauthorized("上报任务日志需要登录会话或服务令牌");
            }
            ssoSessions.authorizeService(serviceToken);
            return R.ok(taskEventLogService.ingestBatch(body, null));
        }
        if (current.isReadOnly()) {
            throw BizException.forbidden("只读账号无权上报任务日志");
        }
        if (!current.isSuperAdmin()
                && !current.hasPermission("sys:log:list:add")
                && !current.hasPermission("sys:log:list:edit")) {
            throw BizException.forbidden("无任务日志写入权限");
        }
        if (current.getUserContext() != null && current.getUserContext().subsystemCode() != null
                && !current.getUserContext().subsystemCode().isBlank()
                && !current.getUserContext().global()
                && !"SYS".equalsIgnoreCase(current.getUserContext().subsystemCode())) {
            boundSub = current.getUserContext().subsystemCode();
        }
        Map<String, Object> result = taskEventLogService.ingestBatch(body, boundSub, current);
        return R.ok(result);
    }

    @GetMapping("/tasks")
    public R<List<Map<String, Object>>> tasks(
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestParam(required = false) String subsystemCode,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {
        authorizeReadAccess(serviceToken);
        return R.ok(taskEventLogService.queryTasks(projectId, regionId, subsystemCode, keyword, limit));
    }

    /** 只读明细查询（支持 tasklessOnly=true 及按 objectId/deviceCode 检索 taskId=null 的独立维保与告警审计记录）。 */
    @GetMapping("/events")
    public R<List<Map<String, Object>>> events(
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestParam(required = false) String subsystemCode,
            @RequestParam(required = false) String taskId,
            @RequestParam(required = false) String objectId,
            @RequestParam(required = false) String deviceCode,
            @RequestParam(required = false) String actionType,
            @RequestParam(defaultValue = "false") boolean tasklessOnly,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {
        authorizeReadAccess(serviceToken);
        return R.ok(taskEventLogService.queryEvents(
                projectId, regionId, subsystemCode, taskId, objectId, deviceCode, actionType, tasklessOnly, limit));
    }

    @GetMapping("/tasks/{taskId}/timeline")
    public R<List<Map<String, Object>>> timeline(
            @PathVariable String taskId,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestParam(required = false) String subsystemCode,
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {
        authorizeReadAccess(serviceToken);
        return R.ok(taskEventLogService.queryTimeline(taskId, projectId, regionId, subsystemCode));
    }

    @GetMapping("/tasks/{taskId}/export")
    public ResponseEntity<byte[]> exportTaskCsv(
            @PathVariable String taskId,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken,
            HttpServletRequest http) {
        authorizeExportAccess(serviceToken);
        List<Map<String, Object>> timeline = taskEventLogService.queryTimeline(taskId, projectId, regionId, null);
        StringBuilder sb = new StringBuilder("﻿");
        sb.append("序号,任务ID,时间,子系统,类型,动作码,设备编号,位置,目标位置,载荷信息,状态,耗时(ms),操作人,摘要,来源\n");
        int seq = 1;
        for (Map<String, Object> m : timeline) {
            String[] cells = {
                String.valueOf(seq++),
                str(m.get("taskId")), str(m.get("eventTime")), str(m.get("subsystemCode")),
                str(m.get("actionType")), str(m.get("actionCode")), str(m.get("deviceCode")),
                str(m.get("locationCode")), str(m.get("targetLocationCode")), str(m.get("cargoInfo")),
                str(m.get("statusCode")), str(m.get("durationMs")), str(m.get("username")),
                str(m.get("outcomeSummary")), str(m.get("sourceKind")),
            };
            for (int i = 0; i < cells.length; i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(escapeCsv(cells[i])).append('"');
            }
            sb.append("\r\n");
        }
        logService.record(JwtAuthFilter.currentUser(), "operation", "log", "export",
                taskId, "导出 TaskID 轨迹 CSV（" + timeline.size() + " 步）",
                http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
        String filename = URLEncoder.encode("Task轨迹_" + taskId + "_" + LocalDate.now() + ".csv", StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + filename)
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void authorizeReadAccess(String serviceToken) {
        LoginUser current = JwtAuthFilter.currentUser();
        if (current != null) {
            if (!current.hasPermission("sys:log:list:view") && !current.isSuperAdmin()) {
                throw BizException.forbidden("无任务日志查看权限（需要 sys:log:list:view）");
            }
            return;
        }
        if (ssoSessions == null || serviceToken == null || serviceToken.isBlank()) {
            throw BizException.unauthorized("需要有效会话或内部服务令牌");
        }
        ssoSessions.authorizeService(serviceToken);
    }

    private void authorizeExportAccess(String serviceToken) {
        LoginUser current = JwtAuthFilter.currentUser();
        if (current != null) {
            if (!current.hasPermission("sys:log:list:export") && !current.isSuperAdmin()) {
                throw BizException.forbidden("无任务日志导出权限（需要 sys:log:list:export）");
            }
            return;
        }
        if (ssoSessions == null || serviceToken == null || serviceToken.isBlank()) {
            throw BizException.unauthorized("需要有效会话或内部服务令牌");
        }
        ssoSessions.authorizeService(serviceToken);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String escapeCsv(String s) {
        if (s == null) return "";
        String cleaned = s.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ');
        String trimmed = cleaned.stripLeading();
        if (!trimmed.isEmpty()) {
            char c = trimmed.charAt(0);
            if (c == '=' || c == '+' || c == '-' || c == '@' || c == '\t') {
                cleaned = "'" + cleaned;
            }
        }
        return cleaned.replace("\"", "\"\"");
    }
}
