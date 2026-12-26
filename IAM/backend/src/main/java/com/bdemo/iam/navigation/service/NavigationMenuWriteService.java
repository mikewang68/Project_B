package com.bdemo.iam.navigation.service;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.security.JwtAuthFilter;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class NavigationMenuWriteService {
  private final JdbcTemplate db;
  public NavigationMenuWriteService(JdbcTemplate db) { this.db = db; }

  public record Create(
      String appCode,
      String stableMenuKey,
      String parentStableMenuKey,
      String menuKind,
      String menuName,
      String routePath,
      String entryPath,
      String projectedDisplayTitle,
      String entryMode,
      String pageKey,
      String tabKey,
      String icon,
      String componentPath,
      String groupLabel) {
    /** 兼容既有 7 参构造调用 */
    public Create(String appCode, String stableMenuKey, String parentStableMenuKey,
        String menuKind, String menuName, String routePath, String entryPath) {
      this(appCode, stableMenuKey, parentStableMenuKey, menuKind, menuName, routePath, entryPath,
          null, null, null, null, null, null, null);
    }
  }

  private void administratorForApp(String appCode) {
    NavigationScopeAccess.requireAppWriter(appCode, db, "仅平台管理员、项目管理员或对应系统负责人可维护该系统菜单结构");
  }

  public com.bdemo.iam.security.LoginUser requireReader() {
    return NavigationScopeAccess.requireMenuReader();
  }

  public Set<String> readableApps(com.bdemo.iam.security.LoginUser user) {
    return NavigationScopeAccess.manageableApps(user, db, true);
  }

  private Map<String, Object> menu(String key) {
    var rows = db.queryForList("SELECT stable_menu_key,navigation_app_code,parent_stable_menu_key,"
        + "normalized_level,sibling_sort_order,menu_kind FROM iam.iam_navigation_menu WHERE stable_menu_key=? AND valid=1", key);
    if (rows.isEmpty()) throw BizException.notFound("菜单或父节点不存在");
    return rows.get(0);
  }

  public static void path(String value) {
    if (value == null || value.isEmpty()) return;
    if (value.length() > 255 || !value.startsWith("/") || value.startsWith("//")
        || value.chars().anyMatch(c -> c <= 32 || c >= 127 || "\\%?#".indexOf(c) >= 0))
      throw BizException.badRequest("菜单路径必须为站内绝对路径");
    for (String segment : value.split("/"))
      if (segment.equals(".") || segment.equals("..")) throw BizException.badRequest("菜单路径不能跳转目录");
  }

  public static String normalizeEntryMode(String menuKind, String rawMode) {
    if (!"PAGE".equals(menuKind)) return "NONE";
    if (rawMode == null || rawMode.isBlank()) return "SPA_ROUTE";
    String mode = rawMode.trim().toUpperCase(Locale.ROOT);
    if ("TAB_TARGET".equals(mode)) mode = "TAB";
    if (!Set.of("SPA_ROUTE", "PAGE_KEY", "TAB", "EXTERNAL_ROUTE").contains(mode))
      throw BizException.badRequest("入口跳转模式无效，仅允许 SPA_ROUTE/PAGE_KEY/TAB/EXTERNAL_ROUTE");
    return mode;
  }

  public void validateEdit(Map<String, Object> prior, String name, String entry, String route,
      Integer visible, Integer enabled, Integer navigable, String feature) {
    administratorForApp(Objects.toString(prior.get("navigation_app_code"), ""));
    if (name != null && (name.isBlank() || name.length() > 128)) throw BizException.badRequest("菜单名无效");
    for (Integer value : Arrays.asList(visible, enabled, navigable))
      if (value != null && value != 0 && value != 1) throw BizException.badRequest("菜单开关只允许0或1");
    if (feature != null && !Set.of("READY", "PARTIAL", "PENDING_VERIFICATION", "PLANNED").contains(feature))
      throw BizException.badRequest("菜单发布状态无效");
    if (Integer.valueOf(1).equals(navigable) && !"PAGE".equals(prior.get("menu_kind")))
      throw BizException.badRequest("只有页面可以直接导航");
    if (route != null && !Objects.equals(route, prior.get("route_path"))) path(route);
    if (entry != null && !Objects.equals(entry, prior.get("entry_path"))) {
      path(entry);
      if ("PAGE".equals(prior.get("menu_kind"))) {
        String base = db.queryForObject("SELECT entry_base_path FROM iam.iam_navigation_app WHERE app_code=?",
            String.class, prior.get("navigation_app_code"));
        if (entry.isBlank() || base != null && !base.isBlank() && !base.equals("/")
            && !entry.equals(base) && !entry.startsWith(base.endsWith("/") ? base : base + "/"))
          throw BizException.badRequest("入口路径不属于当前系统");
      }
    }
    if ("PAGE".equals(prior.get("menu_kind")) && route != null && route.isBlank())
      throw BizException.badRequest("页面需要路由路径");
  }

  public void create(Create input) {
    administratorForApp(input == null ? "" : input.appCode());
    if (input.appCode() == null || input.stableMenuKey() == null
        || input.stableMenuKey().length() > 128
        || !input.stableMenuKey().startsWith(input.appCode() + ":")
        || input.stableMenuKey().chars().anyMatch(c -> !(c >= 'A' && c <= 'Z'
            || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || "_:-.".indexOf(c) >= 0))
        || !Set.of("DIRECTORY", "PAGE").contains(Objects.toString(input.menuKind(), ""))
        || input.menuName() == null || input.menuName().isBlank() || input.menuName().length() > 128)
      throw BizException.badRequest("菜单名称、类型或稳定键无效");
    var apps = db.queryForList("SELECT app_code,entry_base_path FROM iam.iam_navigation_app"
        + " WHERE app_code=? AND valid=1 FOR UPDATE", input.appCode());
    if (apps.isEmpty()) throw BizException.notFound("所属系统未登记");
    if (db.queryForObject("SELECT count(*) FROM iam.iam_navigation_menu WHERE stable_menu_key=?",
        Integer.class, input.stableMenuKey()) != 0) throw BizException.conflict("稳定菜单键已存在");
    var parent = menu(input.parentStableMenuKey());
    checkParent(input.appCode(), parent);
    int level = ((Number) parent.get("normalized_level")).intValue() + 1;
    if (level > 6) throw BizException.badRequest("菜单最多六级");
    String mode = normalizeEntryMode(input.menuKind(), input.entryMode());
    path(input.routePath());
    path(input.entryPath());
    if (input.menuKind().equals("PAGE")
        && (input.routePath() == null || input.routePath().isBlank()
            || input.entryPath() == null || input.entryPath().isBlank()))
      throw BizException.badRequest("页面需要路由及入口路径");
    String base = Objects.toString(apps.get(0).get("entry_base_path"), "");
    if (input.menuKind().equals("PAGE") && !base.isBlank() && !base.equals("/")
        && !input.entryPath().equals(base) && !input.entryPath().startsWith(base.endsWith("/") ? base : base + "/"))
      throw BizException.badRequest("入口路径不属于当前系统");
    int order = nextOrder(input.appCode(), input.parentStableMenuKey());
    String title = input.projectedDisplayTitle() == null || input.projectedDisplayTitle().isBlank()
        ? input.menuName().trim() : input.projectedDisplayTitle().trim();
    db.update("INSERT INTO iam.iam_navigation_menu(stable_menu_key,navigation_app_code,source_app_code,"
        + "source_menu_id,parent_stable_menu_key,hierarchy_code,normalized_level,sibling_sort_order,"
        + "menu_name,projected_display_title,menu_kind,entry_mode,route_path,entry_path,"
        + "page_key,tab_key,icon,component_path,group_label,enabled,nav_eligible,feature_status,"
        + "source_reference,content_sha256,last_batch_id,last_operation_source,updated_by)"
        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,0,'PENDING_VERIFICATION',?,?,'V22_ADMIN_UI','ADMIN_UI',?)",
        input.stableMenuKey(), input.appCode(), input.appCode(), input.stableMenuKey(),
        input.parentStableMenuKey(), "UI-" + UUID.randomUUID().toString().replace("-", ""),
        level, order, input.menuName().trim(), title, input.menuKind(), mode,
        Objects.toString(input.routePath(), ""), Objects.toString(input.entryPath(), ""),
        Objects.toString(input.pageKey(), ""), Objects.toString(input.tabKey(), ""),
        Objects.toString(input.icon(), ""), Objects.toString(input.componentPath(), ""),
        Objects.toString(input.groupLabel(), ""),
        "ADMIN_UI menu management", "0".repeat(64), JwtAuthFilter.currentUser().getUserId());
  }

  private int nextOrder(String app, String parent) {
    return db.queryForObject("SELECT COALESCE(max(sibling_sort_order),0)+1 FROM iam.iam_navigation_menu"
        + " WHERE navigation_app_code=? AND parent_stable_menu_key=? AND valid=1", Integer.class, app, parent);
  }

  private void checkParent(String app, Map<String, Object> parent) {
    if (!app.equals(parent.get("navigation_app_code"))
        || !Set.of("APP", "DIRECTORY").contains(parent.get("menu_kind")))
      throw BizException.badRequest("父节点必须是同系统的根节点或目录");
  }

  public void move(String key, String parentKey) {
    if (parentKey == null) return;
    var current = menu(key);
    administratorForApp(Objects.toString(current.get("navigation_app_code"), ""));
    if (Objects.equals(parentKey, current.get("parent_stable_menu_key"))) return;
    if ("APP".equals(current.get("menu_kind"))) throw BizException.badRequest("系统根节点不可移动");
    String app = current.get("navigation_app_code").toString();
    db.queryForList("SELECT app_code FROM iam.iam_navigation_app WHERE app_code=? FOR UPDATE", app);
    var parent = menu(parentKey);
    checkParent(app, parent);
    String ancestor = parentKey;
    for (int count = 0; ancestor != null && !ancestor.isBlank(); count++) {
      if (ancestor.equals(key) || count > 6) throw BizException.badRequest("菜单层级形成环");
      ancestor = (String) menu(ancestor).get("parent_stable_menu_key");
    }
    int nextLevel = ((Number) parent.get("normalized_level")).intValue() + 1;
    int oldLevel = ((Number) current.get("normalized_level")).intValue();
    var descendants = db.queryForList("WITH RECURSIVE children AS ("
        + "SELECT stable_menu_key,normalized_level FROM iam.iam_navigation_menu WHERE parent_stable_menu_key=? AND valid=1"
        + " UNION ALL SELECT m.stable_menu_key,m.normalized_level FROM iam.iam_navigation_menu m"
        + " JOIN children c ON m.parent_stable_menu_key=c.stable_menu_key WHERE m.valid=1)"
        + " SELECT * FROM children ORDER BY normalized_level", key);
    int delta = nextLevel - oldLevel;
    if (nextLevel > 6 || descendants.stream().anyMatch(r -> ((Number) r.get("normalized_level")).intValue() + delta > 6))
      throw BizException.badRequest("移动后菜单超过六级");
    db.update("UPDATE iam.iam_navigation_menu SET parent_stable_menu_key=?,normalized_level=?,"
        + "sibling_sort_order=? WHERE stable_menu_key=?", parentKey, nextLevel, nextOrder(app, parentKey), key);
    for (var child : descendants) db.update("UPDATE iam.iam_navigation_menu SET normalized_level=?,"
        + "row_version=row_version+1,updated_at=CURRENT_TIMESTAMP WHERE stable_menu_key=?",
        ((Number) child.get("normalized_level")).intValue() + delta, child.get("stable_menu_key"));
  }

  /** 同级菜单上移 / 下移排序（避开 uq_iam_nav_menu_sibling_sort_v2 唯一索引冲突）。 */
  public void reorder(String key, String direction) {
    if (!Set.of("UP", "DOWN").contains(Objects.toString(direction, "").toUpperCase(Locale.ROOT)))
      throw BizException.badRequest("排序方向仅支持 UP 或 DOWN");
    var current = menu(key);
    administratorForApp(Objects.toString(current.get("navigation_app_code"), ""));
    if ("APP".equals(current.get("menu_kind"))) throw BizException.badRequest("系统根节点不支持排序");
    String app = current.get("navigation_app_code").toString();
    String parent = (String) current.get("parent_stable_menu_key");
    int level = ((Number) current.get("normalized_level")).intValue();
    db.queryForList("SELECT app_code FROM iam.iam_navigation_app WHERE app_code=? FOR UPDATE", app);
    var siblings = db.queryForList(
        "SELECT stable_menu_key, sibling_sort_order FROM iam.iam_navigation_menu"
            + " WHERE navigation_app_code=? AND COALESCE(parent_stable_menu_key,'')=COALESCE(?,'')"
            + " AND normalized_level=? AND valid=1 ORDER BY sibling_sort_order ASC, stable_menu_key ASC",
        app, parent, level);
    int idx = -1;
    for (int i = 0; i < siblings.size(); i++) {
      if (key.equals(siblings.get(i).get("stable_menu_key"))) { idx = i; break; }
    }
    if (idx < 0) throw BizException.notFound("导航菜单不存在");
    int targetIdx = "UP".equalsIgnoreCase(direction) ? idx - 1 : idx + 1;
    if (targetIdx < 0 || targetIdx >= siblings.size()) return; // 已在边界，幂等返回
    String otherKey = siblings.get(targetIdx).get("stable_menu_key").toString();
    int curOrder = ((Number) siblings.get(idx).get("sibling_sort_order")).intValue();
    int otherOrder = ((Number) siblings.get(targetIdx).get("sibling_sort_order")).intValue();
    if (curOrder == otherOrder) otherOrder = curOrder + ("UP".equalsIgnoreCase(direction) ? -1 : 1);
    int tempOrder = -Math.abs(Math.max(curOrder, otherOrder) + 100000);
    String actor = JwtAuthFilter.currentUser().getUsername();
    db.update("UPDATE iam.iam_navigation_menu SET sibling_sort_order=? WHERE stable_menu_key=?", tempOrder, key);
    db.update("UPDATE iam.iam_navigation_menu SET sibling_sort_order=?,row_version=row_version+1,"
        + "updated_at=CURRENT_TIMESTAMP,last_operation_source='ADMIN_UI',updated_by=? WHERE stable_menu_key=?",
        curOrder, actor, otherKey);
    db.update("UPDATE iam.iam_navigation_menu SET sibling_sort_order=?,row_version=row_version+1,"
        + "updated_at=CURRENT_TIMESTAMP,last_operation_source='ADMIN_UI',updated_by=? WHERE stable_menu_key=?",
        otherOrder, actor, key);
  }

  /** 逻辑归档导航菜单（非物理删除，留存审计）；禁止归档系统根节点或仍含有效子节点的目录。 */
  public void archive(String key) {
    var current = menu(key);
    administratorForApp(Objects.toString(current.get("navigation_app_code"), ""));
    if ("APP".equals(current.get("menu_kind"))) throw BizException.badRequest("系统根节点不可归档删除");
    int children = db.queryForObject(
        "SELECT count(*) FROM iam.iam_navigation_menu WHERE parent_stable_menu_key=? AND valid=1",
        Integer.class, key);
    if (children > 0) throw BizException.conflict("请先移除或归档该目录下的所有子菜单");
    String actor = JwtAuthFilter.currentUser().getUsername();
    db.update("UPDATE iam.iam_navigation_menu SET valid=0,enabled=0,visible=0,nav_eligible=0,"
        + "row_version=row_version+1,updated_at=CURRENT_TIMESTAMP,last_operation_source='ADMIN_UI',updated_by=?"
        + " WHERE stable_menu_key=? AND valid=1", actor, key);
  }

  /** 一站式批量维护菜单可选动作（iam_menu_operation），并对 L3/L2 自身作用域自动开放岗位可分配授权。 */
  public List<String> batchActions(String key, List<String> opCodes) {
    var current = menu(key);
    String appCode = Objects.toString(current.get("navigation_app_code"), "");
    administratorForApp(appCode);
    if (!"PAGE".equals(current.get("menu_kind"))) throw BizException.badRequest("仅页面节点可绑定操作动作");
    List<String> normalized = opCodes == null ? List.of() : opCodes.stream()
        .filter(Objects::nonNull).map(s -> s.trim().toUpperCase(Locale.ROOT))
        .filter(s -> !s.isBlank()).distinct().sorted().toList();
    for (String op : normalized) {
      Integer exists = db.queryForObject(
          "SELECT count(*) FROM iam.iam_operation_perm_dict WHERE op_code=? AND status='active'",
          Integer.class, op);
      if (exists == null || exists != 1) throw BizException.badRequest("无效或已停用的操作动作码：" + op);
    }
    // 先将现有未在目标列表中的动作停用（保留历史外键引用不物理删）
    var existing = db.queryForList("SELECT op_code FROM iam.iam_menu_operation WHERE stable_menu_key=?", String.class, key);
    Set<String> existingSet = new HashSet<>(existing);
    Set<String> targetSet = new HashSet<>(normalized);
    for (String oldOp : existingSet) {
      if (!targetSet.contains(oldOp)) {
        db.update("UPDATE iam.iam_menu_operation SET enabled=FALSE WHERE stable_menu_key=? AND op_code=?", key, oldOp);
      }
    }
    for (String op : normalized) {
      if (existingSet.contains(op)) {
        db.update("UPDATE iam.iam_menu_operation SET enabled=TRUE WHERE stable_menu_key=? AND op_code=?", key, op);
      } else {
        db.update("INSERT INTO iam.iam_menu_operation(stable_menu_key,op_code,enabled) VALUES(?,?,TRUE)", key, op);
      }
    }
    autoGrantScopedMenuActions(appCode, key, normalized);
    return normalized;
  }

  /**
   * 闭环授权：当 L3 系统负责人或 L2 项目管理员在导航菜单维护中为本系统菜单绑定动作时，
   * 自动在其当前项目/区域作用域的 iam_project_menu_grant 中开启（l1_allowed=TRUE, l2_checked=TRUE），
   * 使其在「分级人员与权限 → 业务岗位」即可直接将该新菜单/动作分配给下属岗位。
   */
  private void autoGrantScopedMenuActions(String appCode, String menuKey, List<String> ops) {
    var user = JwtAuthFilter.currentUser();
    if (user == null || user.getUserContext() == null || ops.isEmpty()) return;
    var ctx = user.getUserContext();
    if (!NavigationScopeAccess.isActiveScopedNavManager(ctx)) return;
    String projectId = ctx.projectId();
    if (projectId == null || projectId.isBlank()) return;
    List<String> regionIds = new ArrayList<>();
    if ("L3_SUBSYSTEM".equals(ctx.adminLevel())) {
      if (ctx.regionId() != null && !ctx.regionId().isBlank()) regionIds.add(ctx.regionId());
    } else if ("L2_PROJECT".equals(ctx.adminLevel())) {
      try {
        var grantedRegions = db.queryForList(
            "SELECT DISTINCT region_id FROM iam.iam_project_system_grant"
                + " WHERE project_id=? AND subsystem_code=? AND l1_allowed=TRUE",
            String.class, projectId, appCode);
        if (grantedRegions != null) regionIds.addAll(grantedRegions);
      } catch (Exception ignored) {
        // 测试桩无该表时静默跳过
      }
    }
    if (regionIds.isEmpty()) return;
    String actorId = user.getUserId() == null ? user.getUsername() : user.getUserId();
    for (String regionId : regionIds) {
      for (String op : ops) {
        var prior = db.queryForList(
            "SELECT l1_allowed FROM iam.iam_project_menu_grant"
                + " WHERE project_id=? AND region_id=? AND subsystem_code=? AND stable_menu_key=? AND op_code=?",
            projectId, regionId, appCode, menuKey, op);
        if (prior.isEmpty()) {
          db.update(
              "INSERT INTO iam.iam_project_menu_grant(project_id,region_id,subsystem_code,stable_menu_key,op_code,l1_allowed,l2_checked,updated_by)"
                  + " VALUES(?,?,?,?,?,TRUE,TRUE,?)",
              projectId, regionId, appCode, menuKey, op, actorId);
        } else {
          db.update(
              "UPDATE iam.iam_project_menu_grant SET l1_allowed=TRUE,l2_checked=TRUE,updated_by=?,updated_at=CURRENT_TIMESTAMP"
                  + " WHERE project_id=? AND region_id=? AND subsystem_code=? AND stable_menu_key=? AND op_code=?",
              actorId, projectId, regionId, appCode, menuKey, op);
        }
      }
    }
    db.update("UPDATE iam.iam_project_preset SET authz_version=authz_version+1,updated_at=CURRENT_TIMESTAMP WHERE project_id=?",
        projectId);
  }
}
