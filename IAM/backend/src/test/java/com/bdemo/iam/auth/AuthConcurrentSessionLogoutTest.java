package com.bdemo.iam.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import com.bdemo.iam.log.OperationLogger;
import com.bdemo.iam.security.JwtService;
import com.bdemo.iam.security.LoginUser;
import com.bdemo.iam.security.SecurityPolicyService;
import com.bdemo.iam.security.mapper.SessionMapper;
import com.bdemo.iam.user.UserService;
import java.lang.reflect.Field;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

class AuthConcurrentSessionLogoutTest {

  private AuthService buildService(SessionMapper sessions, SecurityPolicyService policyService) throws Exception {
    AuthService svc = new AuthService(
        mock(UserService.class),
        mock(JwtService.class),
        mock(PasswordEncoder.class),
        mock(OperationLogger.class));
    Field sf = AuthService.class.getDeclaredField("sessions");
    sf.setAccessible(true);
    sf.set(svc, sessions);
    Field pf = AuthService.class.getDeclaredField("securityPolicy");
    pf.setAccessible(true);
    pf.set(svc, policyService);
    return svc;
  }

  private LoginUser user(String id, String username) {
    LoginUser u = new LoginUser();
    u.setUserId(id);
    u.setUsername(username);
    return u;
  }

  @Test
  void multiSessionLogoutRevokesOnlyCurrentSession() throws Exception {
    SessionMapper sessions = mock(SessionMapper.class);
    SecurityPolicyService policy = mock(SecurityPolicyService.class);
    when(policy.current()).thenReturn(new SecurityPolicyService.Policy(8, "不限制", 5, 120, false, "SYS_DB"));
    when(sessions.revokeSessionAndReturnIds("sid-b", "u-1")).thenReturn(List.of("sid-b"));

    AuthService svc = buildService(sessions, policy);
    List<String> revoked = svc.logout(user("u-1", "alice"), "sid-b", "127.0.0.1");

    assertEquals(List.of("sid-b"), revoked);
    verify(sessions).revokeSessionAndReturnIds("sid-b", "u-1");
    verify(sessions, never()).revokeUserAndReturnIds(anyString());
  }

  @Test
  void singleSessionPolicyLogoutStillRevokesAllUserSessions() throws Exception {
    SessionMapper sessions = mock(SessionMapper.class);
    SecurityPolicyService policy = mock(SecurityPolicyService.class);
    when(policy.current()).thenReturn(new SecurityPolicyService.Policy(8, "不限制", 5, 120, true, "SYS_DB"));
    when(sessions.revokeUserAndReturnIds("u-1")).thenReturn(List.of("sid-a", "sid-b"));

    AuthService svc = buildService(sessions, policy);
    List<String> revoked = svc.logout(user("u-1", "alice"), "sid-b", "127.0.0.1");

    assertEquals(List.of("sid-a", "sid-b"), revoked);
    verify(sessions).revokeUserAndReturnIds("u-1");
    verify(sessions, never()).revokeSessionAndReturnIds(anyString(), anyString());
  }

  @Test
  void blankSessionIdFallsBackToRevokingAllUserSessions() throws Exception {
    SessionMapper sessions = mock(SessionMapper.class);
    SecurityPolicyService policy = mock(SecurityPolicyService.class);
    when(policy.current()).thenReturn(new SecurityPolicyService.Policy(8, "不限制", 5, 120, false, "SYS_DB"));
    when(sessions.revokeUserAndReturnIds("u-1")).thenReturn(List.of("sid-a", "sid-b"));

    AuthService svc = buildService(sessions, policy);
    List<String> revoked = svc.logout(user("u-1", "alice"), "  ", "127.0.0.1");

    assertEquals(List.of("sid-a", "sid-b"), revoked);
    verify(sessions).revokeUserAndReturnIds("u-1");
    verify(sessions, never()).revokeSessionAndReturnIds(anyString(), anyString());
  }
}
