package com.bdemo.iam.auth;

import com.bdemo.iam.auth.dto.LoginRequest;
import com.bdemo.iam.auth.dto.LoginResponse;
import com.bdemo.iam.common.BizException;
import com.bdemo.iam.log.OperationLogger;
import com.bdemo.iam.role.domain.Role;
import com.bdemo.iam.security.JwtService;
import com.bdemo.iam.security.LoginUser;
import com.bdemo.iam.user.UserService;
import com.bdemo.iam.user.domain.User;
import java.util.List;
import java.util.Map;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

  private final UserService userService;
  private final JwtService jwtService;
  private final PasswordEncoder passwordEncoder;
  private final OperationLogger operationLogger;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private com.bdemo.iam.security.SecurityPolicyService securityPolicy;

  public AuthService(
      UserService userService,
      JwtService jwtService,
      PasswordEncoder passwordEncoder,
      OperationLogger operationLogger) {
    this.userService = userService;
    this.jwtService = jwtService;
    this.passwordEncoder = passwordEncoder;
    this.operationLogger = operationLogger;
  }

  @org.springframework.transaction.annotation.Transactional(noRollbackFor = BizException.class)
  public LoginResponse login(LoginRequest request, String ip, String userAgent) {
    String username = request.username() == null ? "" : request.username().trim();
    if (securityPolicy != null) {
      securityPolicy.assertNotLocked(username);
    }
    Map<String, Object> row = userService.authRow(username);
    if (row == null) {
      if (securityPolicy != null) securityPolicy.recordLoginFailure(username);
      operationLogger.record(
          username,
          null,
          "login",
          "auth",
          "login",
          username,
          "用户名不存在或密码错误",
          "POST",
          "/auth/login",
          ip,
          "fail");
      throw BizException.badRequest("用户名或密码错误");
    }
    String hash = (String) row.get("passwordHash");
    String status = (String) row.get("status");
    String id = (String) row.get("id");
    if (!"active".equals(status)) {
      operationLogger.record(
          username,
          id,
          "login",
          "auth",
          "login",
          username,
          "账号已停用",
          "POST",
          "/auth/login",
          ip,
          "fail");
      throw BizException.badRequest("账号已停用，请联系管理员");
    }
    if (hash == null || !passwordEncoder.matches(request.password(), hash)) {
      boolean lockedNow = securityPolicy != null && securityPolicy.recordLoginFailure(username);
      operationLogger.record(
          username,
          id,
          "login",
          "auth",
          lockedNow ? "LOGIN_LOCKED" : "login",
          username,
          lockedNow ? "连续登录失败触发临时锁定" : "用户名或密码错误",
          "POST",
          "/auth/login",
          ip,
          "fail");
      if (lockedNow) {
        throw BizException.forbidden("连续登录失败次数达到阈值，账号已临时锁定");
      }
      throw BizException.badRequest("用户名或密码错误");
    }

    if (securityPolicy != null) {
      securityPolicy.clearFailures(username);
    }
    User user = userService.get(id);
    List<Role> roles = userService.loadRoles(id);
    LoginUser loginUser = userService.load(id);
    List<String> permissions =
        loginUser == null ? List.of() : loginUser.getPermissions().stream().sorted().toList();
    java.time.Duration tokenTtl = null;
    if (securityPolicy != null) {
      var policy = securityPolicy.current();
      if (policy.singleSession() && sessions != null) {
        sessions.revokeUser(id);
      }
      if (!"DEFAULT".equals(policy.source())) {
        tokenTtl = java.time.Duration.ofMinutes(policy.sessionTimeoutMinutes());
      }
    }
    String token = tokenTtl != null
        ? jwtService.generateToken(id, username, tokenTtl)
        : jwtService.generateToken(id, username);
    userService.touchLastLogin(id);
    operationLogger.record(
        username,
        id,
        "login",
        "auth",
        "login",
        username,
        "登录成功",
        "POST",
        "/auth/login",
        ip,
        "success");
    return new LoginResponse(token, user, roles, permissions, loginUser != null && loginUser.isSuperAdmin(),
        loginUser != null && loginUser.isReadOnly(), loginUser == null ? "SCOPED_USER" : loginUser.getAccessMode(),
        loginUser==null?null:loginUser.getUserContext());
  }

  public LoginResponse current(LoginUser loginUser) {
    if (loginUser == null) {
      throw BizException.unauthorized("未登录或登录已过期");
    }
    User user = userService.currentProfile(loginUser);
    List<Role> roles = userService.loadRoles(loginUser.getUserId());
    List<String> permissions = loginUser.getPermissions().stream().sorted().toList();
    return new LoginResponse(null, user, roles, permissions, loginUser.isSuperAdmin(), loginUser.isReadOnly(), loginUser.getAccessMode(),loginUser.getUserContext());
  }

  @org.springframework.beans.factory.annotation.Autowired
  private com.bdemo.iam.security.mapper.SessionMapper sessions;

  @org.springframework.transaction.annotation.Transactional
  public List<String> logout(LoginUser loginUser, String ip) {
    return logout(loginUser, null, ip);
  }

  /**
   * 退出登录：当系统安全策略 {@code session.single=false}（允许同账号多端并发登录）且存在当前会话 ID 时，
   * 仅撤销当前终端的 {@code sessionId}，不影响同一账号在其他浏览器/设备的在线登录态；
   * 若开启单会话模式（{@code session.single=true}）或未携带 {@code sessionId}，则沿用全端撤销。
   */
  @org.springframework.transaction.annotation.Transactional
  public List<String> logout(LoginUser loginUser, String sessionId, String ip) {
    if (loginUser != null) {
      boolean singleSession = securityPolicy != null && securityPolicy.current().singleSession();
      List<String> revokedSessions;
      if (!singleSession && sessionId != null && !sessionId.isBlank()) {
        revokedSessions = sessions.revokeSessionAndReturnIds(sessionId, loginUser.getUserId());
      } else {
        revokedSessions = sessions.revokeUserAndReturnIds(loginUser.getUserId());
      }
      operationLogger.record(
          loginUser.getUsername(),
          loginUser.getUserId(),
          "login",
          "auth",
          "logout",
          loginUser.getUsername(),
          "退出登录",
          "POST",
          "/auth/logout",
          ip,
          "success");
      return revokedSessions == null ? List.of() : revokedSessions;
    }
    return List.of();
  }
}
