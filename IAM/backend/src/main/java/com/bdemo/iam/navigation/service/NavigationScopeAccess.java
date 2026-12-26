package com.bdemo.iam.navigation.service;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.security.JwtAuthFilter;
import com.bdemo.iam.security.LoginUser;
import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.UserContext;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 导航配置（系统访问地址 + 导航菜单维护）的统一分层作用域判定。
 *
 * <ul>
 *   <li>{@code L1_SUPER} / 非只读平台超管：返回 {@code null} 表示拥有全部子系统的读写权；</li>
 *   <li>{@code L3_SUBSYSTEM}（非只读且授权有效）：仅拥有自身 {@code subsystemCode} 的读写权；</li>
 *   <li>{@code L2_PROJECT}（非只读且授权有效）：仅拥有本项目获 L1 许可（{@code iam_project_system_grant.l1_allowed=TRUE}）子系统的读写权；</li>
 *   <li>{@code L1_READONLY} / {@code L4_OPERATOR} / 失效范围（{@code DENY}）/ 无权限账号：拒绝写操作，且拒绝系统访问地址管理。</li>
 * </ul>
 */
public final class NavigationScopeAccess {
  private NavigationScopeAccess() {}

  public static boolean isActiveScopedNavManager(UserContext context) {
    return context != null
        && !context.readOnly()
        && context.scopeMode() != ScopeSql.Mode.DENY
        && Set.of("L2_PROJECT", "L3_SUBSYSTEM").contains(context.adminLevel());
  }

  public static boolean canManageAny(LoginUser user) {
    if (user == null || user.isReadOnly()) {
      return false;
    }
    if (user.isSuperAdmin()) {
      return true;
    }
    return isActiveScopedNavManager(user.getUserContext());
  }

  /**
   * 校验调用方具备导航配置写权限，并返回当前用户。
   */
  public static LoginUser requireWriter(String deniedMessage) {
    LoginUser user = JwtAuthFilter.currentUser();
    if (!canManageAny(user)) {
      throw new BizException(403, 40301, deniedMessage);
    }
    return user;
  }

  /**
   * 校验调用方具备导航菜单读取权限（平台菜单树只读/读写权限，或有效的 L2/L3 管理员）。
   */
  public static LoginUser requireMenuReader() {
    LoginUser user = JwtAuthFilter.currentUser();
    if (user == null) {
      throw BizException.unauthorized("未登录或登录已过期");
    }
    if (user.hasPermission("iam:menu:tree:view") || canManageAny(user)) {
      return user;
    }
    throw new BizException(403, 40301, "没有导航菜单查看权限");
  }

  /**
   * 返回当前用户允许管理的子系统集合；返回 {@code null} 表示全局不限（平台全权管理员 / 全局只读读取）。
   */
  public static Set<String> manageableApps(LoginUser user, JdbcTemplate db, boolean forRead) {
    if (user == null) {
      return Set.of();
    }
    if (user.isSuperAdmin()) {
      return null;
    }
    if (forRead && user.hasPermission("iam:menu:tree:view")
        && (user.getUserContext() == null
            || Set.of("L1_SUPER", "L1_READONLY").contains(user.getUserContext().adminLevel()))) {
      return null;
    }
    UserContext ctx = user.getUserContext();
    if (!isActiveScopedNavManager(ctx)) {
      return Set.of();
    }
    if ("L3_SUBSYSTEM".equals(ctx.adminLevel())) {
      String sub = ctx.subsystemCode();
      if (sub == null || sub.isBlank()) {
        return Set.of();
      }
      return Set.of(sub.trim().toUpperCase(Locale.ROOT));
    }
    // L2_PROJECT：管理本项目已获 L1 许可的子系统集合
    Set<String> apps = new LinkedHashSet<>();
    if (db != null && ctx.projectId() != null && !ctx.projectId().isBlank()) {
      try {
        List<String> granted = db.queryForList(
            "SELECT DISTINCT subsystem_code FROM iam.iam_project_system_grant"
                + " WHERE project_id=? AND l1_allowed=TRUE",
            String.class,
            ctx.projectId());
        if (granted != null) {
          for (String s : granted) {
            if (s != null && !s.isBlank()) {
              apps.add(s.trim().toUpperCase(Locale.ROOT));
            }
          }
        }
      } catch (Exception ignored) {
        // 测试桩或未启用项目授权表时回退 allowedScopes
      }
    }
    if (apps.isEmpty() && ctx.allowedScopes() != null) {
      ctx.allowedScopes().forEach(s -> {
        if (s != null && s.subsystemCode() != null && !s.subsystemCode().isBlank()) {
          apps.add(s.subsystemCode().trim().toUpperCase(Locale.ROOT));
        }
      });
    }
    return Collections.unmodifiableSet(apps);
  }

  /**
   * 校验当前用户是否有权写入指定子系统的导航配置（访问地址或菜单结构）。
   */
  public static LoginUser requireAppWriter(String appCode, JdbcTemplate db, String deniedMessage) {
    LoginUser user = requireWriter(deniedMessage);
    String normalized = appCode == null ? "" : appCode.trim().toUpperCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      throw BizException.badRequest("所属系统编码不能为空");
    }
    Set<String> allowed = manageableApps(user, db, false);
    if (allowed != null && !allowed.contains(normalized)) {
      throw new BizException(403, 40301, "无权配置其他系统的导航信息：" + normalized);
    }
    return user;
  }
}
