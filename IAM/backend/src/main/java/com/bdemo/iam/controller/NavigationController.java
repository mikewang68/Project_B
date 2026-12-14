package com.bdemo.iam.controller;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.common.R;
import com.bdemo.iam.navigation.dto.NavigationData;
import com.bdemo.iam.navigation.dto.PageLeafNode;
import com.bdemo.iam.navigation.dto.SystemNode;
import com.bdemo.iam.navigation.service.NavigationProjectionService;
import com.bdemo.iam.security.JwtAuthFilter;
import com.bdemo.iam.security.LoginUser;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 阶段 2-B IAM 两级动态授权导航树 API 控制器。
 *
 * 挂载路径：/api/v1/iam/navigation/tree (由 server.servlet.context-path /api/v1/iam + /navigation/tree 组合而成)
 * V2.2 扩展：新增 /navigation/self-menu，供 IAM/SYS 及各子系统前端消费本系统数据库驱动动态侧栏。
 */
@RestController
@RequestMapping("/navigation")
public class NavigationController {

  private final NavigationProjectionService projectionService;
  @Autowired(required = false)
  private JdbcTemplate db;

  public NavigationController(NavigationProjectionService projectionService) {
    this.projectionService = projectionService;
  }

  @GetMapping("/tree")
  public R<NavigationData> tree(
      @RequestParam(required = false) String appCode,
      @RequestParam(required = false, defaultValue = "false") Boolean includeDiagnostics) {
    return R.ok(projectionService.projectNavigationTree(appCode, includeDiagnostics));
  }

  /** 返回当前认证用户在指定子系统内被授权的数据库驱动动态侧栏菜单。 */
  @GetMapping("/self-menu")
  public R<Map<String, Object>> selfMenu(@RequestParam String appCode) {
    LoginUser user = JwtAuthFilter.currentUser();
    if (user == null) {
      throw new BizException(401, 40101, "未登录或登录已过期");
    }
    String normalized = appCode == null ? "" : appCode.trim().toUpperCase(Locale.ROOT);
    if (!normalized.matches("[A-Za-z0-9_-]{1,32}")) {
      throw BizException.badRequest("无效的子系统编码");
    }
    List<PageLeafNode> items = new ArrayList<>();
    String displayName = normalized;

    // 平台级 L1（含 GLOBAL 工作区）在管理 IAM/SYS 本身时直接按库中有效导航菜单与 RBAC 裁剪返回完整动态侧栏
    boolean platformCommonApp = ("IAM".equals(normalized) || "SYS".equals(normalized))
        && (user.isSuperAdmin() || user.isReadOnly());
    if (platformCommonApp && db != null) {
      try {
        var appRows = db.queryForList(
            "SELECT display_name FROM iam.iam_navigation_app WHERE app_code=? AND valid=1",
            normalized);
        if (!appRows.isEmpty() && appRows.get(0).get("display_name") != null) {
          displayName = String.valueOf(appRows.get(0).get("display_name"));
        }
        var menuRows = db.queryForList(
            "SELECT m.stable_menu_key, m.menu_name, m.projected_display_title, m.route_path,"
                + " m.entry_path, m.entry_mode, m.icon, m.component_path, m.sibling_sort_order,"
                + " m.feature_status, p.candidate_permission_code"
                + " FROM iam.iam_navigation_menu m"
                + " LEFT JOIN iam.iam_navigation_menu_permission p"
                + "   ON p.stable_menu_key = m.stable_menu_key AND p.permission_scope = 'VIEW' AND p.valid = 1"
                + " WHERE m.navigation_app_code = ? AND m.menu_kind = 'PAGE'"
                + "   AND m.valid = 1 AND m.enabled = 1 AND m.visible = 1 AND m.nav_eligible = 1"
                + " ORDER BY m.sibling_sort_order ASC, m.stable_menu_key ASC",
            normalized);
        Set<String> seen = new LinkedHashSet<>();
        for (var r : menuRows) {
          String key = Objects.toString(r.get("stable_menu_key"), "");
          if (key.isBlank() || !seen.add(key)) continue;
          String reqPerm = r.get("candidate_permission_code") == null ? "" : String.valueOf(r.get("candidate_permission_code"));
          boolean allowed = user.isSuperAdmin()
              || reqPerm.isBlank()
              || user.getPermissions().contains(reqPerm);
          if (!allowed) continue;
          String title = Objects.toString(r.get("projected_display_title"), "");
          if (title.isBlank()) title = Objects.toString(r.get("menu_name"), key);
          PageLeafNode leaf = new PageLeafNode();
          leaf.setStableMenuKey(key);
          leaf.setMenuName(title);
          leaf.setNodeType("PAGE");
          leaf.setEntryMode(Objects.toString(r.get("entry_mode"), "SPA_ROUTE"));
          leaf.setRoutePath(Objects.toString(r.get("route_path"), ""));
          leaf.setEntryPath(Objects.toString(r.get("entry_path"), ""));
          leaf.setIcon(Objects.toString(r.get("icon"), ""));
          leaf.setComponentPath(Objects.toString(r.get("component_path"), ""));
          leaf.setSortOrder(r.get("sibling_sort_order") instanceof Number n ? n.intValue() : items.size() + 1);
          leaf.setFeatureStatus(Objects.toString(r.get("feature_status"), "READY"));
          leaf.setCanLaunch(true);
          items.add(leaf);
        }
      } catch (Exception ignored) {
        // 回退下方标准导航投影
      }
    }

    if (items.isEmpty()) {
      NavigationData data = projectionService.projectNavigationTree(normalized, false);
      if (data != null && data.getSystems() != null) {
        for (SystemNode sys : data.getSystems()) {
          if (normalized.equalsIgnoreCase(sys.getAppCode())) {
            displayName = sys.getDisplayName();
            if (sys.getChildren() != null) items.addAll(sys.getChildren());
            break;
          }
        }
      }
    }

    Map<String, Object> out = new LinkedHashMap<>();
    out.put("appCode", normalized);
    out.put("displayName", displayName);
    out.put("source", "DATABASE");
    out.put("items", items);
    return R.ok(out);
  }
}
