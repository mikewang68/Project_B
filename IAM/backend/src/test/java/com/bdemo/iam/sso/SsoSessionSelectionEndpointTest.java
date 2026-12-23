package com.bdemo.iam.sso;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.security.LoginUser;
import com.bdemo.iam.security.LoginUserLoader;
import com.bdemo.iam.scope.ScopeContextService;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class SsoSessionSelectionEndpointTest {

  private SsoSessionController controller(SsoServiceIdentity services, SsoAuthorizationService authz,
                                          ScopeContextService contexts, LoginUserLoader users) throws Exception {
    SsoSessionController c = new SsoSessionController(services, authz);
    for (String f : new String[] {"scopeContexts", "users"}) {
      Field field = SsoSessionController.class.getDeclaredField(f);
      field.setAccessible(true);
      field.set(c, f.equals("scopeContexts") ? contexts : users);
    }
    return c;
  }

  @Test
  void rejectsServiceTokenMismatchWith403() throws Exception {
    SsoServiceIdentity services = mock(SsoServiceIdentity.class);
    when(services.authorize("psms", "bad")).thenReturn(false);
    ScopeContextService contexts = mock(ScopeContextService.class);
    SsoSessionController c = controller(services, mock(SsoAuthorizationService.class), contexts, mock(LoginUserLoader.class));
    var ex = assertThrows(ResponseStatusException.class, () -> c.selectScope(
        new SsoSessionController.SelectScope("u1", "s1", "psms", List.of()), "bad"));
    assertEquals(403, ex.getStatusCode().value());
    verifyNoInteractions(contexts);
  }

  @Test
  void delegatesValidCallToScopeContextServiceAndReturnsCurrentAssertion() throws Exception {
    SsoServiceIdentity services = mock(SsoServiceIdentity.class);
    when(services.authorize("psms", "tok-psms")).thenReturn(true);
    ScopeContextService contexts = mock(ScopeContextService.class);
    when(contexts.enabled()).thenReturn(true);
    LoginUserLoader users = mock(LoginUserLoader.class);
    LoginUser u = new LoginUser("u1", "alice", "Alice", false, java.util.Set.of());
    when(users.load("u1")).thenReturn(u);
    SsoAuthorizationService authz = mock(SsoAuthorizationService.class);
    Map<String, Object> assertion = Map.of("active", true, "audience", "psms", "contractVersion", "1.3");
    when(authz.current("u1", "s1", "psms")).thenReturn(assertion);
    SsoSessionController c = controller(services, authz, contexts, users);

    var triple = new com.bproject.iam.context.ScopeTriple("PROJECT_C", "R_C1", "PSMS");
    var res = c.selectScope(new SsoSessionController.SelectScope("u1", "s1", "psms", List.of(triple)), "tok-psms");
    assertEquals(0, res.getCode());
    verify(contexts).selectForSession(u, "s1", "psms", List.of(triple));
    assertEquals("psms", ((Map<?, ?>) res.getData()).get("audience"));
  }

  @Test
  void mapsBusinessForbiddenToHttp403AndInactiveSessionTo401() throws Exception {
    SsoServiceIdentity services = mock(SsoServiceIdentity.class);
    when(services.authorize("psms", "tok-psms")).thenReturn(true);
    ScopeContextService contexts = mock(ScopeContextService.class);
    when(contexts.enabled()).thenReturn(true);
    LoginUserLoader users = mock(LoginUserLoader.class);
    LoginUser u = new LoginUser("u1", "alice", "Alice", false, java.util.Set.of());
    when(users.load("u1")).thenReturn(u);
    SsoSessionController c = controller(services, mock(SsoAuthorizationService.class), contexts, users);

    doThrow(BizException.forbidden("只能为当前服务受众选择业务范围")).when(contexts)
        .selectForSession(eq(u), eq("s1"), eq("psms"), any());
    var e1 = assertThrows(ResponseStatusException.class, () -> c.selectScope(
        new SsoSessionController.SelectScope("u1", "s1", "psms", List.of()), "tok-psms"));
    assertEquals(403, e1.getStatusCode().value());

    doThrow(BizException.unauthorized("会话已失效")).when(contexts)
        .selectForSession(eq(u), eq("s1"), eq("psms"), any());
    var e2 = assertThrows(ResponseStatusException.class, () -> c.selectScope(
        new SsoSessionController.SelectScope("u1", "s1", "psms", List.of()), "tok-psms"));
    assertEquals(401, e2.getStatusCode().value());
  }

  @Test
  void scopeContextServiceSelectForSessionEnforcesAudienceAndPreserveOtherApps() throws Exception {
    var jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    ScopeContextService svc = new ScopeContextService(jdbc, true);
    String userId = "u_scope_test_1";
    LoginUser user = new LoginUser(userId, "alice", "Alice", false, java.util.Set.of());

    // Mock account() query (row map)
    Map<String, Object> account = new java.util.HashMap<>();
    account.put("id", userId); account.put("username", "alice"); account.put("display_name", "Alice");
    account.put("user_code", "U1"); account.put("admin_level", "L2_PROJECT"); account.put("read_only", false);
    account.put("scope_state", "V2_READY"); account.put("project_id", "PROJECT_B"); account.put("region_id", null);
    account.put("subsystem_code", null); account.put("status", "active"); account.put("deleted", 0);
    when(jdbc.queryForList(startsWith("SELECT id,username,display_name"), any(Object[].class))).thenReturn(List.of(account));
    when(jdbc.queryForList(startsWith("SELECT id FROM iam.iam_session"), any(Object[].class))).thenReturn(List.of(Map.of("id", "sid-1")));
    when(jdbc.queryForObject(startsWith("SELECT count(*) FROM iam.iam_project_preset WHERE project_id=?"), eq(Integer.class), any(Object[].class))).thenReturn(1);
    // Two PSMS tuples (SHEN_TIE, WUHAN_TIE) + one WMS tuple (SHEN_TIE)
    java.util.List<com.bproject.iam.context.ScopeTriple> grants = List.of(
        new com.bproject.iam.context.ScopeTriple("PROJECT_B", "SHEN_TIE", "PSMS"),
        new com.bproject.iam.context.ScopeTriple("PROJECT_B", "SHEN_TIE", "WMS"),
        new com.bproject.iam.context.ScopeTriple("PROJECT_B", "WUHAN_TIE", "PSMS"));
    when(jdbc.query(startsWith("SELECT g.project_id,g.region_id,g.subsystem_code FROM iam.iam_project_system_grant"), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class)))
        .thenReturn(grants);

    // Mock role / menu operations & session selection load -> empty prior
    when(jdbc.queryForList(contains("iam_menu_operation mo"), any(Object[].class))).thenReturn(List.of());
    when(jdbc.queryForList(startsWith("SELECT scope_selection_json FROM iam.iam_session"), any(Object[].class)))
        .thenReturn(List.of(Map.of("scope_selection_json", "{\"userId\":\"" + userId + "\",\"sid\":\"sid-1\",\"global\":false,\"scopes\":[{\"projectId\":\"PROJECT_B\",\"regionId\":\"SHEN_TIE\",\"subsystemCode\":\"WMS\"}]}")));

    // 1. PSMS service selecting WMS tuple must be denied
    var wmsTuple = new com.bproject.iam.context.ScopeTriple("PROJECT_B", "SHEN_TIE", "WMS");
    assertThrows(BizException.class, () -> svc.selectForSession(user, "sid-1", "psms", List.of(wmsTuple)));

    // 2. Selecting a non-allowed tuple must be denied
    var foreign = new com.bproject.iam.context.ScopeTriple("PROJECT_B", "XIZANG_TIE", "PSMS");
    assertThrows(BizException.class, () -> svc.selectForSession(user, "sid-1", "psms", List.of(foreign)));

    // 3. Valid PSMS selection saves merged scopes preserving the existing WMS tuple
    final String[] savedJson = new String[1];
    when(jdbc.update(startsWith("UPDATE iam.iam_session SET scope_selection_json"), any(Object[].class)))
        .thenAnswer(inv -> { savedJson[0] = (String) inv.getArgument(1); return 1; });
    var ctx = svc.selectForSession(user, "sid-1", "psms",
        List.of(new com.bproject.iam.context.ScopeTriple("PROJECT_B", "WUHAN_TIE", "PSMS")));
    assertNotNull(savedJson[0]);
    assertTrue(savedJson[0].contains("\"subsystemCode\":\"WMS\""), "other subsystem scope must be preserved");
    assertTrue(savedJson[0].contains("\"subsystemCode\":\"PSMS\""));
  }
}
