package com.bdemo.iam.controller;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.common.R;
import com.bdemo.iam.log.OperationLogger;
import com.bdemo.iam.navigation.service.NavigationMenuWriteService;
import com.bdemo.iam.scope.ScopeProvisioning;
import com.bdemo.iam.security.JwtAuthFilter;
import com.bdemo.iam.security.LoginUser;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/**
 * 导航菜单维护 API。仅平台菜单同步权限可写；列表读取复用菜单树查看权限。
 * V2.2 升级：支持完整元数据（图标/入口模式/组件路径/排序/分组）、同级排序、逻辑归档及一站式动作绑定。
 */
@RestController
@RequestMapping("/navigation/menus")
public class NavigationMenuAdminController {

  private final JdbcTemplate db;
  private final OperationLogger operationLogger;
  private final NavigationMenuWriteService writes;
  @Autowired(required = false)
  private ScopeProvisioning provisioning;

  public NavigationMenuAdminController(JdbcTemplate db, OperationLogger operationLogger,
      NavigationMenuWriteService writes) {
    this.db = db;
    this.operationLogger = operationLogger;
    this.writes = writes;
  }

  @PostMapping
  @Transactional
  public R<Void> create(@RequestBody NavigationMenuWriteService.Create input, HttpServletRequest http) {
    writes.create(input);
    LoginUser me = JwtAuthFilter.currentUser();
    operationLogger.record(me.getUsername(), me.getUserId(), "operation", "menu", "add",
        input.stableMenuKey(), "创建导航菜单：" + input.menuName(), "POST", "/navigation/menus",
        http == null ? "" : http.getRemoteAddr(), "success");
    return R.ok();
  }

  @GetMapping
  public R<List<Map<String, Object>>> list(@RequestParam(required = false) String appCode) {
    LoginUser me = writes.requireReader();
    Set<String> allowedApps = writes.readableApps(me);
    String requestedApp = (appCode != null && !appCode.isBlank()) ? appCode.trim().toUpperCase(Locale.ROOT) : null;
    if (allowedApps != null && requestedApp != null && !allowedApps.contains(requestedApp)) {
      throw new BizException(403, 40301, "无权查看其他系统的导航菜单：" + requestedApp);
    }
    String where = " WHERE valid = 1";
    Object[] args = new Object[0];
    if (requestedApp != null) {
      where += " AND navigation_app_code = ?";
      args = new Object[] {requestedApp};
    }
    List<Map<String, Object>> rows = db.queryForList(
        "SELECT stable_menu_key AS \"stableMenuKey\", navigation_app_code AS \"appCode\","
            + " parent_stable_menu_key AS \"parentStableMenuKey\", normalized_level AS \"normalizedLevel\","
            + " sibling_sort_order AS \"siblingSortOrder\", menu_name AS \"menuName\","
            + " projected_display_title AS \"projectedDisplayTitle\", menu_kind AS \"menuKind\","
            + " entry_mode AS \"entryMode\", entry_path AS \"entryPath\", route_path AS \"routePath\","
            + " page_key AS \"pageKey\", tab_key AS \"tabKey\", icon, component_path AS \"componentPath\","
            + " group_label AS \"groupLabel\", visible, enabled, nav_eligible AS \"navEligible\","
            + " feature_status AS \"featureStatus\", unavailable_reason AS \"unavailableReason\","
            + " row_version AS \"rowVersion\", updated_by AS \"updatedBy\", updated_at AS \"updatedAt\""
            + " FROM iam.iam_navigation_menu" + where
            + " ORDER BY navigation_app_code, normalized_level, sibling_sort_order, stable_menu_key",
        args);
    if (allowedApps != null) {
      rows = rows.stream()
          .filter(r -> allowedApps.contains(Objects.toString(r.get("appCode"), "").toUpperCase(Locale.ROOT)))
          .toList();
    }
    // 附带已启用的菜单动作列表（容忍 V1 测试库无 iam_menu_operation 表）
    Map<String, List<String>> actionsByMenu = new HashMap<>();
    try {
      for (var op : db.queryForList(
          "SELECT stable_menu_key, op_code FROM iam.iam_menu_operation WHERE enabled=TRUE ORDER BY op_code")) {
        actionsByMenu.computeIfAbsent(String.valueOf(op.get("stable_menu_key")), k -> new ArrayList<>())
            .add(String.valueOf(op.get("op_code")));
      }
    } catch (Exception ignored) {
      // V1 schema without iam_menu_operation
    }
    for (var row : rows) {
      row.put("actions", actionsByMenu.getOrDefault(String.valueOf(row.get("stableMenuKey")), List.of()));
    }
    return R.ok(rows);
  }

  @PutMapping("/{stableMenuKey}")
  @Transactional
  public R<Map<String, Object>> update(@PathVariable String stableMenuKey,
                                       @RequestBody MenuUpdateRequest req,
                                       HttpServletRequest http) {
    List<Map<String, Object>> existing = db.queryForList(
        "SELECT stable_menu_key,navigation_app_code,menu_kind,entry_path,route_path"
            + " FROM iam.iam_navigation_menu WHERE stable_menu_key=? AND valid=1 FOR UPDATE",
        stableMenuKey);
    if (existing.isEmpty()) throw BizException.notFound("导航菜单不存在");
    String kind = String.valueOf(existing.get(0).get("menu_kind"));
    writes.validateEdit(existing.get(0), req.menuName(), req.entryPath(), req.routePath(),
        req.visible(), req.enabled(), req.navEligible(), req.featureStatus());
    String mode = req.entryMode() != null ? NavigationMenuWriteService.normalizeEntryMode(kind, req.entryMode()) : null;
    if (req.rowVersion() != null && db.queryForObject("SELECT count(*) FROM iam.iam_navigation_menu"
        + " WHERE stable_menu_key=? AND row_version=?", Integer.class, stableMenuKey, req.rowVersion()) != 1)
      throw BizException.conflict("菜单已被更新，请刷新");
    writes.move(stableMenuKey, req.parentStableMenuKey());
    LoginUser me = JwtAuthFilter.currentUser();
    String actor = me == null ? "unknown" : me.getUsername();
    db.update(
        "UPDATE iam.iam_navigation_menu SET"
            + " menu_name=COALESCE(?,menu_name),"
            + " projected_display_title=COALESCE(?,projected_display_title),"
            + " entry_mode=COALESCE(?,entry_mode),"
            + " entry_path=COALESCE(?,entry_path),"
            + " route_path=COALESCE(?,route_path),"
            + " page_key=COALESCE(?,page_key),"
            + " tab_key=COALESCE(?,tab_key),"
            + " icon=COALESCE(?,icon),"
            + " component_path=COALESCE(?,component_path),"
            + " group_label=COALESCE(?,group_label),"
            + " visible=COALESCE(?,visible),"
            + " enabled=COALESCE(?,enabled),"
            + " nav_eligible=COALESCE(?,nav_eligible),"
            + " feature_status=COALESCE(?,feature_status),"
            + " unavailable_reason=COALESCE(?,unavailable_reason),"
            + " row_version=row_version+1,"
            + " updated_at=CURRENT_TIMESTAMP,"
            + " last_operation_source='ADMIN_UI',"
            + " updated_by=?"
            + " WHERE stable_menu_key=? AND valid=1",
        req.menuName(), req.projectedDisplayTitle(), mode, req.entryPath(), req.routePath(),
        req.pageKey(), req.tabKey(), req.icon(), req.componentPath(), req.groupLabel(),
        req.visible(), req.enabled(), req.navEligible(), req.featureStatus(),
        req.unavailableReason(), actor, stableMenuKey);
    operationLogger.record(actor, me == null ? null : me.getUserId(), "operation", "menu", "edit",
        stableMenuKey, "修改导航菜单：" + stableMenuKey, "PUT",
        "/navigation/menus/" + stableMenuKey, http.getRemoteAddr(), "success");
    if (provisioning != null) provisioning.syncAllBindings();
    return R.ok(db.queryForMap(
        "SELECT stable_menu_key AS \"stableMenuKey\", navigation_app_code AS \"appCode\","
            + " parent_stable_menu_key AS \"parentStableMenuKey\", normalized_level AS \"normalizedLevel\","
            + " sibling_sort_order AS \"siblingSortOrder\", menu_name AS \"menuName\","
            + " projected_display_title AS \"projectedDisplayTitle\", menu_kind AS \"menuKind\","
            + " entry_mode AS \"entryMode\", entry_path AS \"entryPath\", route_path AS \"routePath\","
            + " page_key AS \"pageKey\", tab_key AS \"tabKey\", icon, component_path AS \"componentPath\","
            + " group_label AS \"groupLabel\", visible, enabled, nav_eligible AS \"navEligible\","
            + " feature_status AS \"featureStatus\", unavailable_reason AS \"unavailableReason\","
            + " row_version AS \"rowVersion\", updated_by AS \"updatedBy\", updated_at AS \"updatedAt\""
            + " FROM iam.iam_navigation_menu WHERE stable_menu_key=? AND valid=1",
        stableMenuKey));
  }

  @PutMapping("/{stableMenuKey}/reorder")
  @Transactional
  public R<Void> reorder(@PathVariable String stableMenuKey,
                         @RequestBody ReorderRequest req,
                         HttpServletRequest http) {
    writes.reorder(stableMenuKey, req == null ? null : req.direction());
    LoginUser me = JwtAuthFilter.currentUser();
    operationLogger.record(me.getUsername(), me.getUserId(), "operation", "menu", "reorder",
        stableMenuKey, "调整菜单顺序：" + (req == null ? "" : req.direction()), "PUT",
        "/navigation/menus/" + stableMenuKey + "/reorder", http.getRemoteAddr(), "success");
    return R.ok();
  }

  @DeleteMapping("/{stableMenuKey}")
  @Transactional
  public R<Void> archive(@PathVariable String stableMenuKey, HttpServletRequest http) {
    writes.archive(stableMenuKey);
    if (provisioning != null) provisioning.syncAllBindings();
    LoginUser me = JwtAuthFilter.currentUser();
    operationLogger.record(me.getUsername(), me.getUserId(), "operation", "menu", "delete",
        stableMenuKey, "归档导航菜单：" + stableMenuKey, "DELETE",
        "/navigation/menus/" + stableMenuKey, http.getRemoteAddr(), "success");
    return R.ok();
  }

  @PostMapping("/{stableMenuKey}/actions/batch")
  @Transactional
  public R<List<String>> batchActions(@PathVariable String stableMenuKey,
                                      @RequestBody BatchActionsRequest req,
                                      HttpServletRequest http) {
    List<String> saved = writes.batchActions(stableMenuKey, req == null ? List.of() : req.opCodes());
    if (provisioning != null) provisioning.syncAllBindings();
    LoginUser me = JwtAuthFilter.currentUser();
    operationLogger.record(me.getUsername(), me.getUserId(), "operation", "menu", "assignPerms",
        stableMenuKey, "批量配置菜单动作：" + String.join(",", saved), "POST",
        "/navigation/menus/" + stableMenuKey + "/actions/batch", http.getRemoteAddr(), "success");
    return R.ok(saved);
  }

  public record ReorderRequest(String direction) {}
  public record BatchActionsRequest(List<String> opCodes) {}

  public record MenuUpdateRequest(
      String menuName,
      String projectedDisplayTitle,
      String entryPath,
      String routePath,
      Integer visible,
      Integer enabled,
      Integer navEligible,
      String featureStatus,
      String unavailableReason,
      String parentStableMenuKey,
      Integer rowVersion,
      String entryMode,
      String pageKey,
      String tabKey,
      String icon,
      String componentPath,
      String groupLabel) {
    /** 兼容既有 11 参构造调用 */
    public MenuUpdateRequest(String menuName, String projectedDisplayTitle, String entryPath,
        String routePath, Integer visible, Integer enabled, Integer navEligible,
        String featureStatus, String unavailableReason, String parentStableMenuKey, Integer rowVersion) {
      this(menuName, projectedDisplayTitle, entryPath, routePath, visible, enabled, navEligible,
          featureStatus, unavailableReason, parentStableMenuKey, rowVersion,
          null, null, null, null, null, null);
    }
  }
}
