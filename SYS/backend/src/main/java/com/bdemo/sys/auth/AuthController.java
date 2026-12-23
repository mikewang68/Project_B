package com.bdemo.sys.auth;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.common.R;
import com.bdemo.sys.identity.IdentityService;
import com.bdemo.sys.security.JwtAuthFilter;
import com.bdemo.sys.security.LoginUser;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * SYS 不提供登录接口：前端登录直接调用 IAM /api/v1/iam/auth/login，
 * SYS 提供 /auth/me 与 /auth/self-menu 用于恢复会话权限与数据库驱动的动态侧栏。
 */
@RestController
@RequestMapping("/auth")
public class AuthController {

    private final IdentityService identityService;
    @Autowired(required = false)
    private JdbcTemplate db;
    @org.springframework.beans.factory.annotation.Value("${sys.iam-direct-schema-access:true}")
    private boolean iamDirectSchemaAccess = true;

    public AuthController(IdentityService identityService) {
        this.identityService = identityService;
    }

    @GetMapping("/me")
    public R<Map<String, Object>> me() {
        LoginUser user = JwtAuthFilter.currentUser();
        if (user == null) {
            throw BizException.unauthorized("未登录或登录已过期");
        }
        List<Map<String, Object>> roles = user.getUserContext() == null ? identityService.loadRoles(user.getUserId()) :
            user.getUserContext().roles().stream().sorted().map(code -> Map.<String, Object>of("id", code, "code", code, "name", code)).toList();
        Object me = Map.of(
                "id", user.getUserId(),
                "username", user.getUsername(),
                "name", user.getDisplayName());
        var result = new LinkedHashMap<String, Object>();
        result.put("user", me);
        result.put("roles", roles);
        result.put("permissions", user.getPermissions().stream().sorted().toList());
        result.put("superAdmin", user.isSuperAdmin());
        result.put("readOnly", user.isReadOnly());
        if (user.getUserContext() != null) result.put("userContext", user.getUserContext());
        return R.ok(result);
    }

    /**
     * 读取 SYS 动态侧栏菜单：优先读取 iam.iam_navigation_menu（合库/共享库场景）并按当前用户权限裁剪；
     * 若当前分库无导航表则回退到受权静态兜底项，确保管理后台可用。
     */
    @GetMapping("/self-menu")
    public R<Map<String, Object>> selfMenu() {
        LoginUser user = JwtAuthFilter.currentUser();
        if (user == null) {
            throw BizException.unauthorized("未登录或登录已过期");
        }
        List<Map<String, Object>> items = new ArrayList<>();
        String source = "ROUTE_FALLBACK";
        if (db != null && iamDirectSchemaAccess) {
            try {
                var rows = db.queryForList(
                    "SELECT stable_menu_key AS \"stableMenuKey\", menu_name AS \"menuName\","
                        + " projected_display_title AS \"projectedDisplayTitle\", route_path AS \"routePath\","
                        + " entry_path AS \"entryPath\", icon, sibling_sort_order AS \"sortOrder\","
                        + " source_permission_raw AS \"requiredPerm\""
                        + " FROM iam.iam_navigation_menu"
                        + " WHERE navigation_app_code='SYS' AND menu_kind='PAGE'"
                        + "   AND valid=1 AND enabled=1 AND visible=1 AND nav_eligible=1"
                        + " ORDER BY sibling_sort_order ASC, stable_menu_key ASC");
                for (var r : rows) {
                    String key = Objects.toString(r.get("stableMenuKey"), "");
                    String route = Objects.toString(r.get("routePath"), "");
                    String reqPerm = Objects.toString(r.get("requiredPerm"), "");
                    boolean allowed = user.isSuperAdmin()
                        || (user.getUserContext() != null && user.getUserContext().hasAction(key, "VIEW"))
                        || (!reqPerm.isBlank() && user.getPermissions().contains(reqPerm))
                        || ("/maintain/dict".equals(route) && user.getPermissions().contains("sys:dict:type:view"))
                        || ("/maintain/logs".equals(route) && user.getPermissions().contains("sys:log:list:view"))
                        || ("/maintain/config".equals(route) && user.getPermissions().contains("sys:config:list:view"));
                    if (!allowed || route.isBlank()) continue;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("stableMenuKey", key);
                    String title = Objects.toString(r.get("projectedDisplayTitle"), "");
                    item.put("menuName", title.isBlank() ? Objects.toString(r.get("menuName"), key) : title);
                    item.put("nodeType", "PAGE");
                    item.put("routePath", route);
                    item.put("entryPath", Objects.toString(r.get("entryPath"), ""));
                    item.put("icon", Objects.toString(r.get("icon"), "Setting"));
                    item.put("sortOrder", r.get("sortOrder") instanceof Number n ? n.intValue() : items.size() + 1);
                    items.add(item);
                }
                if (!items.isEmpty()) source = "DATABASE";
            } catch (Exception ignored) {
                // 分库部署且尚未同步导航表时回退前端路由元数据或调用 IAM /navigation/self-menu
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("appCode", "SYS");
        out.put("displayName", "系统设置与维护");
        out.put("source", source);
        out.put("items", items);
        return R.ok(out);
    }
}
