package com.bdemo.iam.security;

import static org.junit.jupiter.api.Assertions.*;

import com.bdemo.iam.security.mapper.SessionMapper;
import java.lang.reflect.InvocationHandler;
import java.util.List;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.Test;

/** 验证 SessionMapper 不再依赖 UPDATE...RETURNING（openGauss 驱动兼容）且默认方法两步原子撤销语义正确。 */
class SessionMapperOpenGaussCompatTest {

  @Test
  void noMapperMethodUsesUpdateReturningAnnotation() throws Exception {
    for (var m : SessionMapper.class.getDeclaredMethods()) {
      Update upd = m.getAnnotation(Update.class);
      if (upd != null) {
        for (String s : upd.value()) {
          assertFalse(s.toUpperCase().contains("RETURNING"), "UPDATE must not use RETURNING on " + m.getName());
        }
      }
    }
  }

  @Test
  void defaultMethodSelectsLocksThenRevokesAndReturnsExactIds() throws Throwable {
    SessionMapper proxy = (SessionMapper) java.lang.reflect.Proxy.newProxyInstance(
        SessionMapper.class.getClassLoader(),
        new Class<?>[]{SessionMapper.class},
        (p, method, args) -> {
          if (method.isDefault()) {
            return InvocationHandler.invokeDefault(p, method, args);
          }
          if ("selectActiveIdsForRevoke".equals(method.getName())) return List.of("s1", "s2");
          if ("revokeAllActiveForUser".equals(method.getName())) return 2;
          return null;
        });
    List<String> ids = proxy.revokeUserAndReturnIds("u-1");
    assertEquals(List.of("s1", "s2"), ids);
  }

  @Test
  void defaultMethodSkipsUpdateWhenNothingToRevoke() throws Throwable {
    final boolean[] updated = {false};
    SessionMapper proxy = (SessionMapper) java.lang.reflect.Proxy.newProxyInstance(
        SessionMapper.class.getClassLoader(),
        new Class<?>[]{SessionMapper.class},
        (p, method, args) -> {
          if (method.isDefault()) {
            return InvocationHandler.invokeDefault(p, method, args);
          }
          if ("selectActiveIdsForRevoke".equals(method.getName())) return List.of();
          if ("revokeAllActiveForUser".equals(method.getName())) { updated[0] = true; return 0; }
          return null;
        });
    assertTrue(proxy.revokeUserAndReturnIds("u-none").isEmpty());
    assertFalse(updated[0], "must not run UPDATE when no active sessions exist");
  }

  @Test
  void singleSessionRevokeSelectsLocksThenRevokesOnlyMatchingSession() throws Throwable {
    final boolean[] updated = {false};
    SessionMapper proxy = (SessionMapper) java.lang.reflect.Proxy.newProxyInstance(
        SessionMapper.class.getClassLoader(),
        new Class<?>[]{SessionMapper.class},
        (p, method, args) -> {
          if (method.isDefault()) {
            return InvocationHandler.invokeDefault(p, method, args);
          }
          if ("selectActiveSessionForRevoke".equals(method.getName())) {
            return "sid-b".equals(args[0]) && "u-1".equals(args[1]) ? List.of("sid-b") : List.of();
          }
          if ("revokeSingleSession".equals(method.getName())) {
            updated[0] = true;
            return 1;
          }
          return null;
        });
    assertEquals(List.of("sid-b"), proxy.revokeSessionAndReturnIds("sid-b", "u-1"));
    assertTrue(updated[0]);

    updated[0] = false;
    assertTrue(proxy.revokeSessionAndReturnIds("sid-other", "u-1").isEmpty());
    assertFalse(updated[0], "must not run UPDATE when session does not belong to user or is already revoked");
  }
}
