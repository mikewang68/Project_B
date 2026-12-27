package com.bproject.safety.controller;

import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.module.platform.IamDirectoryClient;
import com.bproject.safety.module.platform.SysEffectiveConfigClient;
import com.bproject.safety.support.masterdata.DemoMasterData;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 基础字典、SYS 分层生效配置与 IAM 动态项目/区域目录。
 *
 * <p>字典数据统一来自 {@link DemoMasterData}（Demo 主数据唯一权威来源）：
 * areas / teams 为 {@code {code,name}} 结构，assignees 为
 * {@code {id,name,teamCode,teamName,demoUnverified}} 结构。</p>
 */
@RestController
@RequestMapping("/api/v1/meta")
@Tag(name = "Meta", description = "基础字典与动态平台上下文")
public class MetaController {
    private final DemoMasterData masterData;
    private final SysEffectiveConfigClient sysEffectiveConfigClient;
    private final IamDirectoryClient iamDirectoryClient;

    public MetaController(DemoMasterData masterData) {
        this(masterData, null, null);
    }

    @Autowired
    public MetaController(
            DemoMasterData masterData,
            @Autowired(required = false) SysEffectiveConfigClient sysEffectiveConfigClient,
            @Autowired(required = false) IamDirectoryClient iamDirectoryClient) {
        this.masterData = masterData;
        this.sysEffectiveConfigClient = sysEffectiveConfigClient;
        this.iamDirectoryClient = iamDirectoryClient;
    }

    @Operation(summary = "基础字典（区域/班组/责任人）",
            description = "可选参数 keys=areas,teams,assignees，缺省返回全部")
    @GetMapping("/dictionaries")
    public Map<String, Object> dictionaries(
            @Parameter(description = "逗号分隔的字典键，如 areas,teams")
            @RequestParam(name = "keys", required = false) String keys) {

        Map<String, Object> result = new LinkedHashMap<>();
        List<String> wanted = keys == null || keys.isBlank()
                ? List.of("areas", "teams", "assignees")
                : List.of(keys.split(",")).stream().map(String::trim).filter(s -> !s.isEmpty()).toList();

        if (wanted.contains("areas")) {
            result.put("areas", masterData.areas());
        }
        if (wanted.contains("teams")) {
            result.put("teams", masterData.teams());
        }
        if (wanted.contains("assignees")) {
            result.put("assignees", masterData.users());
        }
        return result;
    }

    @Operation(summary = "当前项目/区域生效的 SYS 分层配置",
            description = "非全局用户严格以服务端 UserContext 为准，忽略前端篡改的 projectId/regionId")
    @GetMapping("/effective-config")
    public SysEffectiveConfigClient.EffectiveConfigSnapshot effectiveConfig(
            @RequestParam(name = "projectId", required = false) String projectId,
            @RequestParam(name = "regionId", required = false) String regionId,
            HttpServletRequest request) {
        var ctx = ScsCentralScope.current();
        String effectiveProject = (ctx != null && !ctx.global()) ? ctx.projectId()
                : (projectId != null && !projectId.isBlank() ? projectId : (ctx == null ? null : ctx.projectId()));
        String effectiveRegion = (ctx != null && !ctx.global()) ? ctx.regionId()
                : (regionId != null && !regionId.isBlank() ? regionId : (ctx == null ? null : ctx.regionId()));
        String bearer = extractBearer(request);
        if (sysEffectiveConfigClient == null) {
            return new SysEffectiveConfigClient.EffectiveConfigSnapshot(
                    effectiveProject, effectiveRegion, "SCS", "LOCAL_DEFAULT", Map.of(), "");
        }
        return sysEffectiveConfigClient.resolve(effectiveProject, effectiveRegion, bearer);
    }

    @Operation(summary = "动态项目与区域目录（对接 IAM /directory/projects）")
    @GetMapping("/projects")
    public IamDirectoryClient.ProjectDirectoryResponse projects(HttpServletRequest request) {
        var ctx = ScsCentralScope.current();
        if (iamDirectoryClient == null) {
            return new IamDirectoryClient.ProjectDirectoryResponse(
                    "CONTEXT_FALLBACK",
                    ctx == null ? null : ctx.projectId(),
                    ctx == null ? null : ctx.regionId(),
                    List.of());
        }
        return iamDirectoryClient.listProjects(ctx, extractBearer(request));
    }

    @Operation(summary = "指定项目下的动态区域目录（对接 IAM /directory/projects/{projectId}/regions）")
    @GetMapping("/projects/{projectId}/regions")
    public List<IamDirectoryClient.RegionItem> projectRegions(
            @PathVariable String projectId,
            HttpServletRequest request) {
        var ctx = ScsCentralScope.current();
        if (iamDirectoryClient == null) {
            return List.of();
        }
        return iamDirectoryClient.listRegions(projectId, ctx, extractBearer(request));
    }

    private static boolean isCookieSsoSession(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        if (request.getAttribute("SCS_ACTOR") != null) {
            return true;
        }
        var session = request.getSession(false);
        return session != null && Boolean.TRUE.equals(session.getAttribute("SCS_SSO_ESTABLISHED"));
    }

    private static String extractBearer(HttpServletRequest request) {
        // Cookie SSO 会话下严禁提取或透传客户端未验签的 Authorization 头至 IAM / SYS，固定使用服务端 Service-Token
        if (request == null || isCookieSsoSession(request)) {
            return null;
        }
        Object sub = request.getAttribute(com.bproject.safety.config.SecurityInterceptor.ATTR_USER_SUB);
        if (sub == null
                || Boolean.TRUE.equals(request.getAttribute("SCS_LEGACY_MACHINE_INGRESS"))
                || "svc-dts".equals(sub)
                || "svc-psms".equals(sub)
                || com.bproject.safety.config.ScsMachineRegistry.current() != null) {
            return null;
        }
        String auth = request.getHeader("Authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = auth.substring(7).trim();
            return token.isEmpty() ? null : token;
        }
        return null;
    }
}
