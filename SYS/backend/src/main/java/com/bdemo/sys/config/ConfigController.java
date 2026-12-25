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
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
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
        if (JwtAuthFilter.currentUser() == null) {
            if (ssoSessions == null || serviceToken == null || serviceToken.isBlank()) {
                throw BizException.unauthorized("需要有效会话或内部服务令牌");
            }
            ssoSessions.authorizeService(serviceToken);
        }
        // 保持原有调用方（如 SCS monitor.* 拉取）行为 100% 不变；业务子系统专用隔离视图请调 /configs/business-params
        return R.ok(configService.effectiveBundle(projectId, regionId, subsystemCode));
    }

    /** 面向五大业务子系统的参数拉取专口：按归属前缀与公共前缀裁剪，绝不外泄平台安全与会话策略。 */
    @GetMapping("/business-params")
    public R<Map<String, Object>> businessParams(
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestParam(required = false) String subsystemCode,
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {
        if (JwtAuthFilter.currentUser() == null) {
            if (ssoSessions == null || serviceToken == null || serviceToken.isBlank()) {
                throw BizException.unauthorized("需要有效会话或内部服务令牌");
            }
            ssoSessions.authorizeService(serviceToken);
        }
        return R.ok(configService.subsystemEffectiveBundle(projectId, regionId, subsystemCode));
    }

    /** 供 IAM 实时联动读取安全与会话策略（支持内部服务令牌或已登录用户）。 */
    @GetMapping("/security-policy")
    public R<Map<String, String>> securityPolicy(
            @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {
        if (JwtAuthFilter.currentUser() == null) {
            if (ssoSessions == null || serviceToken == null || serviceToken.isBlank()) {
                throw BizException.unauthorized("需要有效会话或内部服务令牌");
            }
            ssoSessions.authorizeService(serviceToken);
        }
        return R.ok(configService.securityPolicy());
    }

    @PostMapping
    @RequirePerm("sys:config:list:edit")
    public R<SysConfigItem> create(@RequestBody ConfigService.CreateConfigRequest request,
                                   HttpServletRequest http) {
        SysConfigItem created = configService.createConfig(request);
        logService.record(JwtAuthFilter.currentUser(), "operation", "config", "add",
                created.getKey(), "新增动态系统配置「" + created.getLabel() + "」(" + created.getScopeKind() + ")",
                http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
        bridgeConfigAudit("add", created.getKey(), "新增参数「" + created.getLabel() + "」=" + created.getValue() + " (" + created.getScopeKind() + ")", http);
        return R.ok(created);
    }

    /** 项目与区域目录下拉框数据：由后端持受信服务身份代查 IAM，避免 SSO Cookie 在 SYS 域名下 401/404。 */
    private void bridgeConfigAudit(String action, String key, String summary, HttpServletRequest http) {
        if (taskEventBridge == null) return;
        try {
            LoginUser u = JwtAuthFilter.currentUser();
            taskEventBridge.recordSysConfigAudit(action, key, summary,
                u == null ? null : u.getUserId(), u == null ? "system" : u.getUsername());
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
        bridgeConfigAudit("override", saved.getKey(), "保存参数「" + saved.getLabel() + "」分层覆盖值=" + saved.getValue() + " (" + saved.getScopeKind() + "/" + (saved.getSubsystemCode() != null ? saved.getSubsystemCode() : saved.getProjectId()) + ")", http);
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
        bridgeConfigAudit("edit", saved.getKey(), "修改配置「" + saved.getLabel() + "」值为「" + value + "」(" + saved.getScopeKind() + ")", http);
        return R.ok(saved);
    }

    @DeleteMapping("/{id}")
    @RequirePerm("sys:config:list:edit")
    public R<Void> delete(@PathVariable String id, HttpServletRequest http) {
        // 先查出参数键与作用域再删除，保证审计日志能按参数键检索追溯（满足 ★2.5.2 可追溯性）
        String targetKey = id;
        String detailInfo = "删除配置项 ID=" + id;
        try {
            for (SysConfigItem c : configService.list()) {
                if (c.getId() != null && c.getId().equals(id)) {
                    targetKey = c.getKey();
                    detailInfo = "删除配置「" + c.getLabel() + "」参数键=" + c.getKey() + " 作用域=" + c.getScopeKind();
                    break;
                }
            }
            if (targetKey.equals(id)) {
                // 覆盖行可能不在 list() 中，查询覆盖行元数据（服务内部只读方法）
                Map<String, String> meta = configService.describeConfigRowForAudit(id);
                if (meta != null) {
                    targetKey = meta.getOrDefault("key", id);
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
        bridgeConfigAudit("delete", targetKey, detailInfo, http);
        return R.ok();
    }

    @PutMapping("/group/{group}")
    @RequirePerm("sys:config:list:edit")
    public R<Map<String, Integer>> saveGroup(@PathVariable String group,
                                             @Valid @RequestBody ConfigGroupRequest request,
                                             HttpServletRequest http) {
        int changed = configService.saveGroup(group, request);
        if (changed > 0) {
            logService.record(JwtAuthFilter.currentUser(), "operation", "config", "edit",
                    "系统配置", "保存「" + group + "」配置，更新 " + changed + " 项参数",
                    http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
            StringBuilder keysSb = new StringBuilder();
            for (var e : request.getEntries()) {
                if (e != null && e.getKey() != null) {
                    if (keysSb.length() > 0) keysSb.append(", ");
                    keysSb.append(e.getKey());
                }
            }
            String keyList = keysSb.length() > 160 ? keysSb.substring(0, 160) + "..." : keysSb.toString();
            bridgeConfigAudit("group-save", group, "保存「" + group + "」分组参数，更新 " + changed + " 项：" + keyList, http);
        }
        return R.ok(Map.of("updated", changed));
    }
}
