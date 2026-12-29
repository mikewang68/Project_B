package com.bdemo.sys.ai;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.common.R;
import com.bdemo.sys.common.WebUtils;
import com.bdemo.sys.log.LogService;
import com.bdemo.sys.log.task.TaskEventLogService;
import com.bdemo.sys.security.JwtAuthFilter;
import com.bdemo.sys.security.LoginUser;
import com.bdemo.sys.security.RequirePerm;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 前端管理口：动态管理 AI 模型与加密 API 密钥。
 * 同时映射 /ai-runtime/config（推荐主路径）与 /ai-credentials（兼容别名）。
 * 安全底线：
 * - GET 永不返回明文 apiKey；
 * - PUT / DELETE / POST test 仅允许 L1 平台超级管理员（严禁只读账号与非 L1 写入）；
 * - 审计日志与任务哈希链严禁记录密钥明文，仅记作用域、变更字段名、脱敏尾号与版本号。
 */
@RestController
@RequestMapping({"/ai-runtime/config", "/ai-credentials"})
public class AiCredentialController {

    private final AiCredentialService service;
    private final LogService logService;
    @Autowired(required = false)
    private TaskEventLogService taskEventBridge;

    public AiCredentialController(AiCredentialService service, LogService logService) {
        this.service = service;
        this.logService = logService;
    }

    @GetMapping
    @RequirePerm("sys:config:list:view")
    public R<Map<String, Object>> getConfig(
            @RequestParam(required = false, defaultValue = "GLOBAL") String scopeKind,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestParam(required = false) String subsystemCode,
            HttpServletResponse response) {
        setNoStore(response);
        return R.ok(service.getAdminView(scopeKind, projectId, regionId, subsystemCode));
    }

    @PutMapping
    @RequirePerm("sys:config:list:edit")
    public R<Map<String, Object>> saveConfig(
            @RequestBody AiCredentialService.SaveRequest request,
            HttpServletRequest http,
            HttpServletResponse response) {
        setNoStore(response);
        LoginUser user = requireL1SuperWritable();
        AiCredentialService.SaveOutcome outcome = service.saveConfig(request, user.getUsername());
        String scopeDesc = formatScopeDesc(outcome.scopeKind(), outcome.projectId(), outcome.regionId(), outcome.subsystemCode());
        String maskedDesc = outcome.apiKeyMasked().isEmpty() ? "未配置" : outcome.apiKeyMasked();
        String summary = "更新 AI 运行时加密配置(" + scopeDesc + ")，字段="
                + String.join(",", outcome.changedFields())
                + "，密钥尾号=" + maskedDesc
                + "，版本=v" + outcome.version();
        logService.record(user, "operation", "config", "edit",
                "ai.runtime.credential", summary,
                http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
        bridgeAudit("ai-cred-edit", "ai.runtime.credential", summary, user, outcome.projectId(), outcome.regionId());
        return R.ok(outcome.adminView());
    }

    @DeleteMapping
    @RequirePerm("sys:config:list:edit")
    public R<Map<String, Object>> deleteOverride(
            @RequestParam String scopeKind,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) String regionId,
            @RequestParam(required = false) String subsystemCode,
            HttpServletRequest http,
            HttpServletResponse response) {
        setNoStore(response);
        LoginUser user = requireL1SuperWritable();
        AiCredentialService.DeleteOutcome outcome = service.deleteScopedOverride(
                scopeKind, projectId, regionId, subsystemCode, user.getUsername());
        String scopeDesc = formatScopeDesc(outcome.scopeKind(), outcome.projectId(), outcome.regionId(), outcome.subsystemCode());
        String summary = "撤销 AI 运行时分层覆盖(" + scopeDesc + ")，恢复继承全局配置，版本=v" + outcome.version();
        logService.record(user, "operation", "config", "delete",
                "ai.runtime.credential", summary,
                http.getMethod(), http.getRequestURI(), WebUtils.clientIp(http), "success");
        bridgeAudit("ai-cred-delete", "ai.runtime.credential", summary, user, outcome.projectId(), outcome.regionId());
        return R.ok(Map.of("deleted", true, "version", outcome.version()));
    }

    @PostMapping("/test")
    @RequirePerm("sys:config:list:edit")
    public R<Map<String, Object>> testConnectivity(
            @RequestBody(required = false) AiCredentialService.TestRequest request,
            HttpServletResponse response) {
        setNoStore(response);
        requireL1SuperWritable();
        return R.ok(service.testConnectivity(request));
    }

    private LoginUser requireL1SuperWritable() {
        LoginUser user = JwtAuthFilter.currentUser();
        if (user == null) {
            throw BizException.unauthorized("未登录或会话已过期");
        }
        if (user.isReadOnly()) {
            throw BizException.forbidden("只读账号禁止修改 AI 密钥配置");
        }
        var ctx = user.getUserContext();
        boolean isL1Super = user.isSuperAdmin() || (ctx != null && "L1_SUPER".equals(ctx.adminLevel()) && !ctx.readOnly());
        if (!isL1Super) {
            throw BizException.forbidden("AI 密钥与模型配置仅允许 L1 平台管理员修改");
        }
        return user;
    }

    private void bridgeAudit(String action, String key, String summary, LoginUser user, String projectId, String regionId) {
        if (taskEventBridge == null) return;
        try {
            taskEventBridge.recordSysConfigAudit(
                    action, key, summary,
                    user == null ? null : user.getUserId(),
                    user == null ? "system" : user.getUsername(),
                    projectId, regionId);
        } catch (Exception ignored) {
        }
    }

    private static String formatScopeDesc(String scopeKind, String p, String r, String s) {
        StringBuilder sb = new StringBuilder(scopeKind);
        if (p != null) sb.append("/").append(p);
        if (r != null) sb.append("/").append(r);
        if (s != null) sb.append("/").append(s);
        return sb.toString();
    }

    private static void setNoStore(HttpServletResponse response) {
        if (response != null) {
            response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate");
            response.setHeader("Pragma", "no-cache");
        }
    }
}
