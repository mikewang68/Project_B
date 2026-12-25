package com.bdemo.iam.auth;

import com.bdemo.iam.auth.dto.LoginRequest;
import com.bdemo.iam.auth.dto.LoginResponse;
import com.bdemo.iam.common.BizException;
import com.bdemo.iam.common.R;
import com.bdemo.iam.directory.PersonnelProfileService;
import com.bdemo.iam.log.OperationLogger;
import com.bdemo.iam.security.JwtAuthFilter;
import com.bdemo.iam.security.JwtService;
import com.bdemo.iam.security.LoginUser;
import com.bdemo.iam.security.SecurityPolicyService;
import com.bdemo.iam.sso.SsoLogoutCoordinator;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

/**
 * 安卓移动端 APP 离线局域网标准认证与人员上下文接口（WP3：支撑 PSMS 派单到一线司机闭环）。
 *
 * <p>特点：无外网依赖、无跨域名 Cookie 依赖，支持「用户名或工号 + 密码」登录、令牌刷新、
 * 实时校验账号停用与会话吊销、同步返回人员档案与项目/区域范围。
 */
@RestController
@RequestMapping("/auth/mobile")
public class MobileAuthController {

  private final AuthService authService;
  private final PersonnelProfileService personnelProfiles;
  private final JwtService jwtService;
  private final OperationLogger operationLogger;
  @Autowired(required = false)
  private SecurityPolicyService securityPolicy;
  @Autowired(required = false)
  private SsoLogoutCoordinator logoutCoordinator;

  public MobileAuthController(
      AuthService authService,
      PersonnelProfileService personnelProfiles,
      JwtService jwtService,
      OperationLogger operationLogger) {
    this.authService = authService;
    this.personnelProfiles = personnelProfiles;
    this.jwtService = jwtService;
    this.operationLogger = operationLogger;
  }

  public record MobileLoginRequest(String account, String password, String deviceId) {}

  @PostMapping("/login")
  public R<Map<String, Object>> login(@RequestBody MobileLoginRequest req, HttpServletRequest http) {
    if (req == null || req.account() == null || req.account().isBlank() || req.password() == null) {
      throw BizException.badRequest("请输入账号/工号与密码");
    }
    String resolvedUsername = personnelProfiles.resolveUsernameByAccountOrEmployeeNo(req.account());
    String ip = http == null ? "" : http.getRemoteAddr();
    String ua = http == null ? "ANDROID_MOBILE" : Objects.toString(http.getHeader("User-Agent"), "ANDROID_MOBILE");
    LoginResponse base = authService.login(new LoginRequest(resolvedUsername, req.password()), ip, ua);
    if (base.user() != null && req.deviceId() != null && !req.deviceId().isBlank()) {
      personnelProfiles.bindMobileDevice(base.user().getId(), req.deviceId());
    }
    int expiresMinutes = securityPolicy == null ? 120 : securityPolicy.current().sessionTimeoutMinutes();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("accessToken", base.token());
    out.put("tokenType", "Bearer");
    out.put("expiresInSeconds", expiresMinutes * 60);
    out.put("user", base.user());
    out.put("personnelProfile", base.user() == null ? Map.of() : personnelProfiles.getProfileMap(base.user().getId()));
    out.put("roles", base.roles());
    out.put("permissions", base.permissions());
    out.put("readOnly", base.readOnly());
    out.put("accessMode", base.accessMode());
    out.put("userContext", base.userContext());
    return R.ok(out);
  }

  @PostMapping("/refresh")
  public R<Map<String, Object>> refresh(HttpServletRequest http) {
    LoginUser me = JwtAuthFilter.currentUser();
    if (me == null) {
      throw BizException.unauthorized("移动端令牌已过期或已撤销，请重新登录");
    }
    int expiresMinutes = securityPolicy == null ? 120 : securityPolicy.current().sessionTimeoutMinutes();
    String newToken = jwtService.generateToken(me.getUserId(), me.getUsername(), Duration.ofMinutes(expiresMinutes));
    operationLogger.record(me.getUsername(), me.getUserId(), "login", "auth", "mobile_refresh",
        me.getUsername(), "移动端刷新令牌", "POST", "/auth/mobile/refresh",
        http == null ? "" : http.getRemoteAddr(), "success");
    return R.ok(Map.of(
        "accessToken", newToken,
        "tokenType", "Bearer",
        "expiresInSeconds", expiresMinutes * 60));
  }

  @GetMapping("/profile")
  public R<Map<String, Object>> profile() {
    LoginUser me = JwtAuthFilter.currentUser();
    if (me == null) throw BizException.unauthorized("未登录或登录已过期");
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("personnelProfile", personnelProfiles.getProfileMap(me.getUserId()));
    out.put("permissions", me.getPermissions().stream().sorted().toList());
    out.put("userContext", me.getUserContext());
    return R.ok(out);
  }

  @PostMapping("/logout")
  public R<Map<String, Object>> logout(HttpServletRequest http) {
    LoginUser me = JwtAuthFilter.currentUser();
    String sid = http == null ? "" : SsoLogoutCoordinator.sessionIdOf(http);
    List<String> revoked = authService.logout(me, sid, http == null ? "" : http.getRemoteAddr());
    if (logoutCoordinator != null && revoked != null && !revoked.isEmpty()) {
      try {
        logoutCoordinator.logoutAll(me, sid, revoked, http);
      } catch (Exception ignored) {
        // 下游通知失败保留 outbox 重试，不影响移动端主注销
      }
    }
    return R.ok(Map.of("revokedSessions", revoked == null ? 0 : revoked.size()));
  }
}
