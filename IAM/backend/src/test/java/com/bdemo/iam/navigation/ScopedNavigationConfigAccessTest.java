package com.bdemo.iam.navigation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.log.OperationLogger;
import com.bdemo.iam.navigation.service.NavigationAddressPublicationService;
import com.bdemo.iam.navigation.service.NavigationAddressPublicationService.Address;
import com.bdemo.iam.navigation.service.NavigationMenuWriteService;
import com.bdemo.iam.navigation.service.NavigationScopeAccess;
import com.bdemo.iam.scope.ScopeManagementAccess;
import com.bdemo.iam.scope.ScopeRouteInterceptor;
import com.bdemo.iam.security.LoginUser;
import com.bdemo.iam.sso.SsoServiceIdentity;
import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class ScopedNavigationConfigAccessTest {

  private JdbcTemplate db;
  private NavigationAddressPublicationService addressService;
  private NavigationMenuWriteService menuWriteService;

  @BeforeEach
  void setUp() {
    db = mock(JdbcTemplate.class);
    addressService = new NavigationAddressPublicationService(
        db, new ObjectMapper(), mock(SsoServiceIdentity.class), mock(OperationLogger.class),
        "bpoc.internal,bproject.de5.net");
    menuWriteService = new NavigationMenuWriteService(db);
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  private LoginUser loginScoped(String level, boolean readonly, ScopeSql.Mode mode,
                                String projectId, String regionId, String subsystem) {
    List<ScopeTriple> scopes = subsystem == null
        ? List.of(new ScopeTriple(projectId, "SHEN_TIE", "WMS"), new ScopeTriple(projectId, "SHEN_TIE", "SCS"))
        : List.of(new ScopeTriple(projectId, regionId, subsystem));
    Set<String> caps = Set.of("L2_PROJECT", "L3_SUBSYSTEM").contains(level)
        ? Set.of("VIEW_MANAGEMENT", "MANAGE_ROLES") : Set.of();
    UserContext ctx = new UserContext(
        2, "uid-" + level, "user-" + level, "uid-" + level, "User " + level,
        level, readonly, "IAM", projectId, regionId, subsystem,
        mode, scopes, scopes, Set.of(), Set.of(), Map.of(), caps,
        "v1", "info", "pz", "info", "pz", Map.of());
    LoginUser user = new LoginUser("uid-" + level, "user-" + level, "User " + level, false, Set.of());
    user.setReadOnly(readonly);
    user.setUserContext(ctx);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(user, null, List.of()));
    return user;
  }

  private boolean intercept(String method, String path) {
    var req = new MockHttpServletRequest(method, "/api/v1/iam" + path);
    req.setContextPath("/api/v1/iam");
    return new ScopeRouteInterceptor().preHandle(req, new MockHttpServletResponse(), new Object());
  }

  private Map<String, Object> appRow(String code, String domain, String ip, int port) {
    return new HashMap<>(Map.of(
        "app_code", code,
        "domain_name", domain,
        "public_scheme", "https",
        "public_port", 443,
        "origin_scheme", "http",
        "origin_ip", ip,
        "origin_port", port,
        "module_path", "/",
        "address_version", 1L));
  }

  @Test
  void l3SubsystemCanManageOnlyOwnAddressesAndRoutes() {
    loginScoped("L3_SUBSYSTEM", false, ScopeSql.Mode.SCOPED, "PROJECT_B", "SHEN_TIE", "WMS");

    assertTrue(intercept("GET", "/navigation/addresses"));
    assertTrue(intercept("POST", "/navigation/addresses/WMS/draft"));
    assertTrue(intercept("GET", "/navigation/menus"));
    assertTrue(intercept("POST", "/navigation/menus"));
    assertThrows(BizException.class, () -> intercept("GET", "/users"));
    assertThrows(BizException.class, () -> intercept("GET", "/roles"));

    var ctx = ((LoginUser) SecurityContextHolder.getContext().getAuthentication().getPrincipal()).getUserContext();
    assertTrue(ScopeManagementAccess.menu(ctx, "IAM", "IAM:addresses", "/system/addresses"));
    assertTrue(ScopeManagementAccess.menu(ctx, "IAM", "IAM:navigation-menus", "/system/navigation-menus"));
    assertFalse(ScopeManagementAccess.menu(ctx, "IAM", "IAM:users", "/system/users"));

    // list() filters strictly to WMS
    when(db.queryForList(contains("FROM iam.iam_navigation_app"))).thenReturn(List.of(
        appRow("WMS", "wms.bpoc.internal", "192.168.101.57", 8009),
        appRow("SCS", "scs.bpoc.internal", "192.168.101.57", 8010)));
    var listed = addressService.list();
    assertEquals(1, listed.size());
    assertEquals("WMS", listed.get(0).get("app_code"));

    // history/draft for own WMS succeeds (including bproject.de5.net suffix!)
    when(db.queryForList(contains("WHERE app_code=? AND valid=1"), eq("WMS")))
        .thenReturn(List.of(appRow("WMS", "wms.bpoc.internal", "192.168.101.57", 8009)));
    when(db.queryForList(contains("WHERE revision_id=?"), anyString()))
        .thenReturn(List.of(Map.of("revision_id", "rev-1", "app_code", "WMS", "state", "DRAFT")));
    assertDoesNotThrow(() -> addressService.draft("WMS", 1L,
        new Address("wms.bproject.de5.net", "https", 443, "http", "192.168.101.58", 18080, "/wms/")));

    // Cross-system SCS draft / history / validate / rollback strictly denied (403)
    assertThrows(BizException.class, () -> addressService.history("SCS"));
    assertThrows(BizException.class, () -> addressService.draft("SCS", 1L,
        new Address("scs.bpoc.internal", "https", 443, "http", "192.168.101.57", 8010, "/")));
    when(db.queryForList(contains("WHERE revision_id=? FOR UPDATE"), eq("rev-scs")))
        .thenReturn(List.of(Map.of("revision_id", "rev-scs")));
    when(db.queryForList(contains("WHERE revision_id=?"), eq("rev-scs")))
        .thenReturn(List.of(Map.of("revision_id", "rev-scs", "app_code", "SCS", "state", "DRAFT", "published_version", 1L)));
    assertThrows(BizException.class, () -> addressService.validate("rev-scs"));
    assertThrows(BizException.class, () -> addressService.rollback("rev-scs"));
  }

  @Test
  void l3BatchActionsAutoGrantsProjectMenuGrantForOwnScope() {
    loginScoped("L3_SUBSYSTEM", false, ScopeSql.Mode.SCOPED, "PROJECT_B", "SHEN_TIE", "WMS");

    when(db.queryForList(contains("FROM iam.iam_navigation_menu WHERE stable_menu_key=? AND valid=1"), eq("WMS:custom")))
        .thenReturn(List.of(Map.of(
            "stable_menu_key", "WMS:custom",
            "navigation_app_code", "WMS",
            "parent_stable_menu_key", "APP:WMS",
            "normalized_level", 2,
            "sibling_sort_order", 10,
            "menu_kind", "PAGE")));
    when(db.queryForObject(contains("FROM iam.iam_operation_perm_dict"), eq(Integer.class), anyString()))
        .thenReturn(1);
    when(db.queryForList(contains("FROM iam.iam_menu_operation"), eq(String.class), eq("WMS:custom")))
        .thenReturn(List.of());
    when(db.queryForList(contains("FROM iam.iam_project_menu_grant"), any(), any(), any(), any(), any()))
        .thenReturn(List.of());

    List<String> saved = menuWriteService.batchActions("WMS:custom", List.of("VIEW", "EDIT"));
    assertEquals(List.of("EDIT", "VIEW"), saved);
    verify(db, times(2)).update(contains("INSERT INTO iam.iam_project_menu_grant"),
        eq("PROJECT_B"), eq("SHEN_TIE"), eq("WMS"), eq("WMS:custom"), anyString(), eq("uid-L3_SUBSYSTEM"));
    verify(db).update(contains("UPDATE iam.iam_project_preset SET authz_version=authz_version+1"), eq("PROJECT_B"));

    // Attempting batchActions on another subsystem (SCS) is denied with 403
    when(db.queryForList(contains("FROM iam.iam_navigation_menu WHERE stable_menu_key=? AND valid=1"), eq("SCS:overview")))
        .thenReturn(List.of(Map.of(
            "stable_menu_key", "SCS:overview",
            "navigation_app_code", "SCS",
            "parent_stable_menu_key", "APP:SCS",
            "normalized_level", 2,
            "sibling_sort_order", 1,
            "menu_kind", "PAGE")));
    assertThrows(BizException.class, () -> menuWriteService.batchActions("SCS:overview", List.of("VIEW")));
  }

  @Test
  void l2ProjectManagesOnlyProjectGrantedAppsAndBlocksUngrantedApps() {
    loginScoped("L2_PROJECT", false, ScopeSql.Mode.SCOPED, "PROJECT_B", null, null);
    when(db.queryForList(contains("FROM iam.iam_project_system_grant"), eq(String.class), eq("PROJECT_B")))
        .thenReturn(List.of("WMS", "SCS"));

    var user = (LoginUser) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
    assertEquals(Set.of("WMS", "SCS"), NavigationScopeAccess.manageableApps(user, db, false));
    assertDoesNotThrow(() -> NavigationScopeAccess.requireAppWriter("WMS", db, "denied"));
    assertDoesNotThrow(() -> NavigationScopeAccess.requireAppWriter("SCS", db, "denied"));
    assertThrows(BizException.class, () -> NavigationScopeAccess.requireAppWriter("TRUST", db, "denied"));
  }

  @Test
  void l4OperatorAndDeniedL3AndReadonlyAreBlockedFromNavigationConfig() {
    loginScoped("L4_OPERATOR", false, ScopeSql.Mode.SCOPED, "PROJECT_B", "SHEN_TIE", "WMS");
    assertThrows(BizException.class, () -> intercept("GET", "/navigation/addresses"));
    assertThrows(BizException.class, () -> intercept("GET", "/navigation/menus"));
    assertThrows(BizException.class, () -> addressService.list());

    loginScoped("L3_SUBSYSTEM", false, ScopeSql.Mode.DENY, "PROJECT_B", "SHEN_TIE", "WMS");
    assertThrows(BizException.class, () -> intercept("GET", "/navigation/addresses"));
    assertThrows(BizException.class, () -> intercept("GET", "/navigation/menus"));
    assertThrows(BizException.class, () -> addressService.list());

    loginScoped("L3_SUBSYSTEM", true, ScopeSql.Mode.SCOPED, "PROJECT_B", "SHEN_TIE", "WMS");
    assertThrows(BizException.class, () -> intercept("GET", "/navigation/addresses"));
    assertThrows(BizException.class, () -> addressService.list());
  }
}
