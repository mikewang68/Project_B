package com.bproject.safety.controller;

import com.bproject.safety.support.demo.DemoUserProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 当前服务端认证主体。固定演示用户仅限显式关闭安全的 dev/demo/test profile。
 * 本地开发用 dev profile：不启用认证和 IAM，返回带全部 SCS 权限的本地开发用户，
 * 前端无需登录即可进入全部页面；server profile 仍按 IAM 鉴权，不走上图分支。
 * 成功响应严格按接口清单直接返回业务对象，不做 {code,data} 包装。
 */
@RestController
@RequestMapping("/api/v1/auth")
@EnableConfigurationProperties(DemoUserProperties.class)
@Tag(name = "Auth", description = "演示用户")
public class AuthController {
    /**
     * 本地开发（dev profile）未启用安全时的完整 SCS 操作权限。
     * 本地没有 IAM，不能只返回空权限集，否则前端路由守卫会把所有页面拦到 /forbidden。
     */
    private static final java.util.Set<String> LOCAL_DEV_PERMISSIONS = java.util.Set.of(
            "safety:home:map:view", "safety:home:map:edit",
            "safety:person:map:view", "safety:person:config:edit", "safety:person:detail:execute",
            "safety:fence:list:view", "safety:fence:edit", "safety:fence:publish",
            "safety:module:collision:view", "safety:module:collision:execute",
            "safety:module:ai:view", "safety:module:ai:edit", "safety:module:ai:assign",
            "safety:module:ai:model:view", "safety:module:ai:model:edit", "safety:module:ai:model:execute",
            "safety:module:alert:view", "safety:module:alert:handle", "safety:module:alert:approve", "safety:module:alert:export",
            "safety:module:rule:view", "safety:module:rule:edit", "safety:module:rule:approve", "safety:module:rule:execute",
            "safety:module:stat:view", "safety:module:stat:export",
            "safety:module:ops:view", "safety:module:ops:execute", "safety:module:ops:export",
            "safety:screen:view", "safety:mobile:view", "safety:mobile:execute",
            "safety:event:view", "safety:work:view", "safety:sys:view");

    private final DemoUserProperties user;
    @org.springframework.beans.factory.annotation.Value("${app.security.enabled:true}")
    private boolean securityEnabled;
    @org.springframework.beans.factory.annotation.Value("${app.demo.simulator-enabled:false}")
    private boolean simulatorEnabled;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment environment;

    public AuthController(DemoUserProperties user) {
        this.user = user;
    }

    @Operation(summary = "当前登录用户与班次")
    @GetMapping("/me")
    public CurrentUser me(jakarta.servlet.http.HttpServletRequest request) {
        Object sub=request.getAttribute(com.bproject.safety.config.SecurityInterceptor.ATTR_USER_SUB);
        if(!(sub instanceof String subject)||subject.isBlank()) {
            if (!securityEnabled && environment.acceptsProfiles(org.springframework.core.env.Profiles.of("dev")))
                return new CurrentUser(user.id(),user.name(),user.role(),user.team(),user.shift(),user.online(),"",LOCAL_DEV_PERMISSIONS,false,"",null,null,false,null,null,null,null,simulatorEnabled);
            if (!securityEnabled && environment.acceptsProfiles(org.springframework.core.env.Profiles.of("demo", "test")))
                return new CurrentUser(user.id(),user.name(),user.role(),user.team(),user.shift(),user.online(),"",java.util.Set.of(),false,"",null,null,false,null,null,null,null,simulatorEnabled);
            throw new com.bproject.safety.common.error.ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED,"UNAUTHORIZED","请先登录统一入口");
        }
        String name=subject,role="USER";
        if(request.getAttribute("SCS_ACTOR") instanceof com.bproject.safety.config.ScsLocalPolicy.Actor actor){
            name=actor.username();role=actor.readOnly()?"READONLY":actor.roles().contains("ADMIN")?"ADMIN":"OPERATOR";
        }
        var session=request.getSession(false);String csrf=session==null?"":java.util.Objects.toString(session.getAttribute("SCS_CSRF"),"");
        var actor=request.getAttribute("SCS_ACTOR") instanceof com.bproject.safety.config.ScsLocalPolicy.Actor a?a:null;
        var context=com.bproject.safety.config.ScsCentralScope.current();
        java.util.List<ScopeSummary> allowedScopes = context == null ? null
                : context.allowedScopes().stream()
                        .map(s -> new ScopeSummary(s.projectId(), s.regionId(), s.subsystemCode()))
                        .toList();
        return new CurrentUser(subject,name,role,"","",true,csrf,actor==null?java.util.Set.of():actor.permissions(),actor!=null&&actor.readOnly(),java.util.Objects.toString(request.getAttribute("SCS_AUTHORIZATION_VERSION"),""),
            context==null?null:context.menuOperations(),context==null?null:context.adminLevel(),context!=null&&actor!=null&&com.bproject.safety.common.realtime.ScopedLiveEventPolicy.mayConnect(actor),
            context==null?null:context.projectId(),context==null?null:context.regionId(),context==null?null:context.scopeMode().name(),allowedScopes,simulatorEnabled);
    }

    public record ScopeSummary(String projectId, String regionId, String subsystemCode) {
    }

    /** 与 docs/backend-demo-api-inventory.json 中 /auth/me 的 response 字段一致，并增量透出 V2.2 项目/区域范围与 simulatorEnabled。 */
    public record CurrentUser(String id, String name, String role, String team, String shift, boolean online, String csrfToken,java.util.Set<String> permissions,boolean readOnly,String authorizationVersion,java.util.Map<String,java.util.Set<String>> menuOperations,String centralAdminLevel,boolean scopedRealtime,String activeProjectId,String activeRegionId,String scopeMode,java.util.List<ScopeSummary> allowedScopes,Boolean simulatorEnabled) {
        public CurrentUser(String id, String name, String role, String team, String shift, boolean online, String csrfToken,java.util.Set<String> permissions,boolean readOnly,String authorizationVersion,java.util.Map<String,java.util.Set<String>> menuOperations,String centralAdminLevel,boolean scopedRealtime,String activeProjectId,String activeRegionId,String scopeMode,java.util.List<ScopeSummary> allowedScopes) {
            this(id, name, role, team, shift, online, csrfToken, permissions, readOnly, authorizationVersion, menuOperations, centralAdminLevel, scopedRealtime, activeProjectId, activeRegionId, scopeMode, allowedScopes, null);
        }
        public CurrentUser(String id, String name, String role, String team, String shift, boolean online, String csrfToken,java.util.Set<String> permissions,boolean readOnly,String authorizationVersion,java.util.Map<String,java.util.Set<String>> menuOperations,String centralAdminLevel,boolean scopedRealtime) {
            this(id, name, role, team, shift, online, csrfToken, permissions, readOnly, authorizationVersion, menuOperations, centralAdminLevel, scopedRealtime, null, null, null, null, null);
        }
    }
}
