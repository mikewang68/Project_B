package com.bdemo.iam.sso;

import com.bdemo.iam.common.R;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/auth/sso/session")
public class SsoSessionController {
  private final SsoServiceIdentity services;
  private final SsoAuthorizationService authorization;
  @org.springframework.beans.factory.annotation.Autowired private com.bdemo.iam.auth.AuthService auth;
  @org.springframework.beans.factory.annotation.Autowired private com.bdemo.iam.security.LoginUserLoader users;
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private com.bdemo.iam.scope.ScopeContextService scopeContexts;
  @org.springframework.beans.factory.annotation.Autowired private SsoLogoutCoordinator logout;
  public SsoSessionController(SsoServiceIdentity services, SsoAuthorizationService authorization) {
    this.services = services; this.authorization = authorization;
  }
  public record Check(String subject, String sessionId, String audience) {}
  @PostMapping("/introspect")
  public R<Map<String, Object>> introspect(@RequestBody Check request,
      @RequestHeader(value = "X-SSO-Service-Token", required = false) String credential) {
    if (request.audience() == null || !services.authorize(request.audience().trim().toLowerCase(), credential))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "服务身份未获授权");
    try { return R.ok(authorization.current(request.subject(), request.sessionId(), request.audience())); }
    catch (SsoTicketService.SsoTicketException denied) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "会话或授权已失效");
    }
  }
  /**
   * 服务间范围选择：供已接入边缘桥/后端会话的业务系统（如 PSMS 内嵌项目/区域切换器）在当前中央会话下
   * 为本受众选择一个或多个获准区域。无需持有用户密码或 IAM Bearer Token。
   */
  public record SelectScope(String subject, String sessionId, String audience, java.util.List<com.bproject.iam.context.ScopeTriple> scopes) {}
  @PostMapping("/selection")
  public R<Map<String, Object>> selectScope(@RequestBody SelectScope request,
      @RequestHeader(value = "X-SSO-Service-Token", required = false) String credential) {
    if (request.audience() == null || !services.authorize(request.audience().trim().toLowerCase(), credential))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "服务身份未获授权");
    if (request.subject() == null || request.sessionId() == null)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少 subject 或 sessionId");
    if (scopeContexts == null || !scopeContexts.enabled())
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "范围上下文未启用");
    try {
      var user = users.load(request.subject());
      if (user == null) throw new SsoTicketService.SsoTicketException("用户不可用");
      scopeContexts.selectForSession(user, request.sessionId(), request.audience(), request.scopes());
      return R.ok(authorization.current(request.subject(), request.sessionId(), request.audience()));
    } catch (SsoTicketService.SsoTicketException denied) {
      String reason = denied.getMessage() == null ? "" : denied.getMessage();
      boolean nativeGate = reason.startsWith("NATIVE_SCOPE_");
      throw new ResponseStatusException(
          nativeGate ? HttpStatus.FORBIDDEN : HttpStatus.UNAUTHORIZED,
          nativeGate ? reason : "会话或授权已失效");
    } catch (com.bdemo.iam.common.BizException denied) {
      throw new ResponseStatusException(
          org.springframework.http.HttpStatusCode.valueOf(denied.getHttpStatus()), denied.getMessage());
    }
  }
  @PostMapping("/logout")
  public R<Map<String,Object>> logout(@RequestBody Check request,
      @RequestHeader(value="X-SSO-Service-Token",required=false)String credential,
      jakarta.servlet.http.HttpServletRequest http){
    if(request.audience()==null||!services.authorize(request.audience().trim().toLowerCase(),credential))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,"服务身份未获授权");
    try{authorization.current(request.subject(),request.sessionId(),request.audience());}
    catch(SsoTicketService.SsoTicketException inactive){return R.ok(Map.of("active",false));}
    var user=users.load(request.subject());
    if(user==null)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    var revoked=auth.logout(user,request.sessionId(),http.getRemoteAddr());
    return R.ok(logout.logoutAll(user,request.sessionId(),revoked,http).toBody());
  }
}
