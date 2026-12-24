package com.bdemo.sys.config;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.common.R;
import com.bdemo.sys.common.WebUtils;
import com.bdemo.sys.config.domain.SysConfigItem;
import com.bdemo.sys.config.dto.ConfigGroupRequest;
import com.bdemo.sys.log.LogService;
import com.bdemo.sys.security.JwtAuthFilter;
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
        return R.ok(configService.effectiveBundle(projectId, regionId, subsystemCode));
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
        return R.ok(created);
    }

    /** 项目与区域目录下拉框数据：由后端持受信服务身份代查 IAM，避免 SSO Cookie 在 SYS 域名下 401/404。 */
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
        return R.ok(saved);
    }

    @DeleteMapping("/{id}")
    @RequirePerm("sys:config:list:edit")
    public R<Void> delete(@PathVariable String id, HttpServletRequest http) {
        configService.deleteConfig(id);
        logService.record(JwtAuthFilter.currentUser(), "operation", "config", "delete",
                id, "删除动态/覆盖配置项：" + id,
                http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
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
        }
        return R.ok(Map.of("updated", changed));
    }
}
