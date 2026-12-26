package com.bdemo.iam.scope;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.UserContext;
import java.util.Set;

/** IAM is a management service audience, independent of the manager's business tuple. */
public final class ScopeManagementAccess {
  public static final String MENU = "IAM:scope-management";
  public static final String ROUTE = "/system/scope-management";
  public static final String ADDRESSES_MENU = "IAM:addresses";
  public static final String ADDRESSES_ROUTE = "/system/addresses";
  public static final String NAV_MENUS_MENU = "IAM:navigation-menus";
  public static final String NAV_MENUS_ROUTE = "/system/navigation-menus";

  private ScopeManagementAccess() {}

  public static boolean allowed(UserContext context, String audience) {
    return context != null && context.mayManage() && "IAM".equalsIgnoreCase(audience);
  }

  public static boolean navigationConfigAllowed(UserContext context) {
    return context != null
        && !context.readOnly()
        && context.scopeMode() != ScopeSql.Mode.DENY
        && Set.of("L2_PROJECT", "L3_SUBSYSTEM").contains(context.adminLevel());
  }

  public static boolean menu(UserContext context, String app, String key, String route) {
    if (!allowed(context, app)) {
      return false;
    }
    if (MENU.equals(key) && ROUTE.equals(route)) {
      return true;
    }
    if (!navigationConfigAllowed(context)) {
      return false;
    }
    return (ADDRESSES_MENU.equals(key) && ADDRESSES_ROUTE.equals(route))
        || (NAV_MENUS_MENU.equals(key) && NAV_MENUS_ROUTE.equals(route));
  }
}
