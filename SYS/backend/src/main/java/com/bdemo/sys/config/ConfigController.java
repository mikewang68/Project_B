package com.bdemo.sys.config;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.common.R;
import com.bdemo.sys.common.WebUtils;
import com.bdemo.sys.config.domain.SysConfigItem;
import com.bdemo.sys.config.dto.ConfigGroupRequest;
import com.bdemo.sys.log.LogService;
import com.bdemo.sys.security.JwtAuthFilter;
import com.bdemo.sys.security.LoginUser;
import com.bdemo.sys.security.RequirePerm;
import com.bdemo.sys.security.SysSsoSessions;
import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/configs")
public class ConfigController {

    private final ConfigService configService;
    private final LogService logService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bdemo.sys.log.task.TaskEventLogService taskEventBridge;
    @Autowired(required = false)
    private SysSsoSessions ssoSessions;

    public ConfigController(ConfigService configService, LogService logService) {
        this.configService = configService;
        this.logService = logService;
    }

    @GetMapping
    @RequirePerm("sys:config:list:view")
    public R<List<SysConfigItem>> list() {
        return R.ok(configService.list());
    }

    /** 按 GLOBAL → PROJECT → REGION_SYSTEM 合并返回生效配置（支持已登录用户或内部服务令牌）。 */
    @GetMapping("/effective")
    public R<Map<String, Object>> effective(
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestParam(required = false) String subsystemCode,
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {
        authorizeConfigRead(serviceToken, projectId, regionId, subsystemCode, false);
        // 保持原有调用方（如 SCS monitor.* 拉取）行为 100% 不变；业务子系统专用隔离视图请调 /configs/business-params
        return R.ok(configService.effectiveBundle(projectId, regionId, subsystemCode));
    }

    /** 面向五大业务子系统的参数拉取专口：按归属前缀与公共前缀裁剪，绝不外泄平台安全与会话策略；支持可选 sinceVersion 轻量增量判断。 */
    @GetMapping("/business-params")
    public R<Map<String, Object>> businessParams(
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestParam(required = false) String subsystemCode,
            @RequestParam(required = false) Long sinceVersion,
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {
        authorizeConfigRead(serviceToken, projectId, regionId, subsystemCode, false);
        Map<String, Object> bundle = sinceVersion == null
                ? configService.subsystemEffectiveBundle(projectId, regionId, subsystemCode)
                : configService.subsystemEffectiveBundle(projectId, regionId, subsystemCode, sinceVersion);
        return R.ok(bundle);
    }

    /** 供 IAM 实时联动读取安全与会话策略（支持内部服务令牌或全局授权用户）。 */
    @GetMapping("/security-policy")
    public R<Map<String, String>> securityPolicy(
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {
        authorizeConfigRead(serviceToken, null, null, null, true);
        return R.ok(configService.securityPolicy());
    }

    private void authorizeConfigRead(String serviceToken, String projectId, String regionId,
                                     String subsystemCode, boolean requireGlobal) {
        LoginUser current = JwtAuthFilter.currentUser();
        if (current == null) {
            if (ssoSessions == null || serviceToken == null || serviceToken.isBlank()) {
                throw BizException.unauthorized("需要有效会话或内部服务令牌");
            }
            ssoSessions.authorizeService(serviceToken);
            return;
        }
        if (!current.isSuperAdmin() && !current.hasPermission("sys:config:list:view")) {
            throw BizException.forbidden("无系统配置查看权限（需要 sys:config:list:view）");
        }
        var ctx = current.getUserContext();
        boolean isGlobalUser = current.isSuperAdmin() || current.isGlobalRead() || (ctx != null && ctx.global());
        if (requireGlobal && !isGlobalUser) {
            throw BizException.forbidden("仅全局管理员或内部服务可读取全局安全策略");
        }
        if (ctx != null && !isGlobalUser) {
            if (ctx.scopeMode() == ScopeSql.Mode.DENY) {
                throw BizException.forbidden("当前账号无有效数据作用域");
            }
            Set<String> allowedProjects = new LinkedHashSet<>();
            if (ctx.projectId() != null && !ctx.projectId().isBlank()) allowedProjects.add(ctx.projectId().trim());
            if (ctx.activeScope() != null) {
                for (ScopeTriple st : ctx.activeScope()) {
                    if (st != null && st.projectId() != null && !st.projectId().isBlank()) allowedProjects.add(st.projectId().trim());
                }
            }
            if (projectId != null && !projectId.isBlank() && !allowedProjects.isEmpty()
                    && !allowedProjects.contains(projectId.trim())) {
                throw BizException.forbidden("无权读取其他项目的配置参数");
            }
            if (regionId != null && !regionId.isBlank() && ctx.regionId() != null && !ctx.regionId().isBlank()
                    && !ctx.regionId().equals(regionId.trim())) {
                throw BizException.forbidden("无权读取其他区域的配置参数");
            }
            if (subsystemCode != null && !subsystemCode.isBlank()
                    && ctx.subsystemCode() != null && !ctx.subsystemCode().isBlank()
                    && !"SYS".equalsIgnoreCase(ctx.subsystemCode())
                    && !ctx.subsystemCode().equalsIgnoreCase(subsystemCode.trim())) {
                throw BizException.forbidden("无权读取其他子系统的配置参数");
            }
        }
    }

    @PostMapping
    @RequirePerm("sys:config:list:edit")
    public R<SysConfigItem> create(@RequestBody ConfigService.CreateConfigRequest request,
                                   HttpServletRequest http) {
        SysConfigItem created = configService.createConfig(request);
        logService.record(JwtAuthFilter.currentUser(), "operation", "config", "add",
                created.getKey(), "新增动态系统配置「" + created.getLabel() + "」(" + created.getScopeKind() + ")",
                http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
        bridgeConfigAudit("add", created.getKey(), "新增参数「" + created.getLabel() + "」=" + created.getValue() + " (" + created.getScopeKind() + ")",
                created.getProjectId(), created.getRegionId(), http);
        return R.ok(created);
    }

    /** 将配置变更桥接写入任务事件日志（含项目/区域上下文）。 */
    private void bridgeConfigAudit(String action, String key, String summary,
                                   String projectId, String regionId, HttpServletRequest http) {
        if (taskEventBridge == null) return;
        try {
            LoginUser u = JwtAuthFilter.currentUser();
            taskEventBridge.recordSysConfigAudit(action, key, summary,
                u == null ? null : u.getUserId(), u == null ? "system" : u.getUsername(),
                projectId, regionId);
        } catch (Exception ignored) { }
    }

    @GetMapping("/project-directory")
    @RequirePerm("sys:config:list:view")
    public R<Object> projectDirectory() {
        if (ssoSessions == null) throw BizException.unauthorized("服务未配置");
        return R.ok(ssoSessions.projectDirectory(null));
    }

    @PutMapping("/override")
    @RequirePerm("sys:config:list:edit")
    public R<SysConfigItem> upsertOverride(@RequestBody ConfigService.ScopedOverrideRequest request,
                                           HttpServletRequest http) {
        SysConfigItem saved = configService.upsertOverride(request);
        logService.record(JwtAuthFilter.currentUser(), "operation", "config", "edit",
                saved.getKey(), "保存分层配置覆盖「" + saved.getKey() + "」(" + saved.getScopeKind()
                        + "/" + saved.getProjectId() + ")",
                http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
        bridgeConfigAudit("override", saved.getKey(), "保存参数「" + saved.getLabel() + "」分层覆盖值=" + saved.getValue() + " (" + saved.getScopeKind() + "/" + (saved.getSubsystemCode() != null ? saved.getSubsystemCode() : saved.getProjectId()) + ")",
                saved.getProjectId(), saved.getRegionId(), http);
        return R.ok(saved);
    }

    @PutMapping("/item/{id}")
    @RequirePerm("sys:config:list:edit")
    public R<SysConfigItem> updateItem(@PathVariable String id, @RequestBody Map<String, Object> body,
                                       HttpServletRequest http) {
        String value = body == null || body.get("value") == null ? null : String.valueOf(body.get("value"));
        SysConfigItem saved = configService.updateItemValueById(id, value);
        logService.record(JwtAuthFilter.currentUser(), "operation", "config", "edit",
                saved.getKey(), "修改配置「" + saved.getLabel() + "」值为「" + value + "」(" + saved.getScopeKind() + ")",
                http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
        bridgeConfigAudit("edit", saved.getKey(), "修改配置「" + saved.getLabel() + "」值为「" + value + "」(" + saved.getScopeKind() + ")",
                saved.getProjectId(), saved.getRegionId(), http);
        return R.ok(saved);
    }

    @DeleteMapping("/{id}")
    @RequirePerm("sys:config:list:edit")
    public R<Void> delete(@PathVariable String id, HttpServletRequest http) {
        // 先查出参数键与作用域再删除，保证审计日志能按参数键检索追溯（满足 ★2.5.2 可追溯性）
        String targetKey = id;
        String detailInfo = "删除配置项 ID=" + id;
        String targetProject = null;
        String targetRegion = null;
        try {
            for (SysConfigItem c : configService.list()) {
                if (c.getId() != null && c.getId().equals(id)) {
                    targetKey = c.getKey();
                    targetProject = c.getProjectId();
                    targetRegion = c.getRegionId();
                    detailInfo = "删除配置「" + c.getLabel() + "」参数键=" + c.getKey() + " 作用域=" + c.getScopeKind();
                    break;
                }
            }
            if (targetKey.equals(id)) {
                // 覆盖行可能不在 list() 中，查询覆盖行元数据（服务内部只读方法）
                Map<String, String> meta = configService.describeConfigRowForAudit(id);
                if (meta != null) {
                    targetKey = meta.getOrDefault("key", id);
                    targetProject = meta.get("projectId");
                    targetRegion = meta.get("regionId");
                    detailInfo = "删除配置/覆盖项「" + meta.getOrDefault("label", targetKey) + "」参数键=" + targetKey
                            + " 作用域=" + meta.getOrDefault("scopeKind", "");
                }
            }
        } catch (Exception ignored) {
            // 审计增强信息失败不影响正常删除流程，但保留 ID
        }
        configService.deleteConfig(id);
        logService.record(JwtAuthFilter.currentUser(), "operation", "config", "delete",
                targetKey, detailInfo,
                http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
        bridgeConfigAudit("delete", targetKey, detailInfo, targetProject, targetRegion, http);
        return R.ok();
    }

    @PutMapping("/group/{group}")
    @RequirePerm("sys:config:list:edit")
    public R<Map<String, Integer>> saveGroup(@PathVariable String group,
                                             @Valid @RequestBody ConfigGroupRequest request,
                                             HttpServletRequest http) {
        Map<String, String> beforeValues = new LinkedHashMap<>();
        try {
            List<SysConfigItem> existing = configService.list();
            if (existing != null) {
                for (SysConfigItem item : existing) {
                    if (item.getKey() != null && group.equals(item.getGroup())
                            && (item.getScopeKind() == null || "GLOBAL".equals(item.getScopeKind()) || "LEGACY".equals(item.getScopeKind()))) {
                        beforeValues.put(item.getKey(), item.getValue() == null ? "" : item.getValue());
                    }
                }
            }
        } catch (Exception ignored) { }

        int changed = configService.saveGroup(group, request);
        if (changed > 0) {
            logService.record(JwtAuthFilter.currentUser(), "operation", "config", "edit",
                    "系统配置", "保存「" + group + "」配置，更新 " + changed + " 项参数",
                    http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
            StringBuilder keysSb = new StringBuilder();
            if (request.getEntries() != null) {
                for (var e : request.getEntries()) {
                    if (e == null || e.getKey() == null) continue;
                    String newVal = e.getValue() == null ? "" : e.getValue();
                    if (!beforeValues.isEmpty() && newVal.equals(beforeValues.get(e.getKey()))) {
                        continue; // 仅记录值实际发生变化的键
                    }
                    if (keysSb.length() > 0) keysSb.append(", ");
                    keysSb.append(e.getKey());
                }
            }
            String keyList = keysSb.length() > 160 ? keysSb.substring(0, 160) + "..." : keysSb.toString();
            bridgeConfigAudit("group-save", group, "保存「" + group + "」分组参数，更新 " + changed + " 项：" + keyList,
                    null, null, http);
        }
        return R.ok(Map.of("updated", changed));
    }
}
