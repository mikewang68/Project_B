package com.bdemo.iam.directory;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.common.R;
import com.bdemo.iam.security.JwtAuthFilter;
import com.bdemo.iam.security.LoginUser;
import com.bdemo.iam.sso.SsoServiceIdentity;
import com.bproject.iam.context.UserContext;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

/**
 * 跨系统只读项目与区域标准目录 API（供 SYS / DTS / PSMS / WMS / EHMS / SCS / TRUST 与整合库同步消费）。
 * 彻底消除各子系统对 PROJECT_B / SHEN_TIE 的硬编码依赖。
 */
@RestController
@RequestMapping("/directory")
public class ProjectDirectoryController {

  private final JdbcTemplate db;
  @Autowired(required = false)
  private SsoServiceIdentity serviceIdentity;

  public ProjectDirectoryController(JdbcTemplate db) {
    this.db = db;
  }

  private boolean authorizeCaller(String serviceToken) {
    LoginUser user = JwtAuthFilter.currentUser();
    if (user != null) return false; // normal authenticated user
    if (serviceIdentity != null && serviceIdentity.matchAudience(serviceToken) != null) {
      return true; // trusted internal service caller
    }
    throw BizException.unauthorized("需要有效登录会话或内部服务令牌");
  }

  @GetMapping("/projects")
  public R<List<Map<String, Object>>> projects(
      @RequestParam(required = false) String status,
      @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {
    boolean isService = authorizeCaller(serviceToken);
    LoginUser user = JwtAuthFilter.currentUser();
    UserContext ctx = user == null ? null : user.getUserContext();
    boolean global = isService || (user != null && user.isSuperAdmin())
        || (ctx != null && Set.of("L1_SUPER", "L1_READONLY").contains(ctx.adminLevel()));

    StringBuilder sql = new StringBuilder(
        "SELECT project_id AS \"projectId\", project_name AS \"projectName\","
            + " company_name AS \"companyName\", status, authz_version AS \"authzVersion\""
            + " FROM iam.iam_project_preset WHERE 1=1");
    List<Object> args = new ArrayList<>();
    if (status != null && !status.isBlank()) {
      sql.append(" AND status=?");
      args.add(status.trim());
    }
    if (!global) {
      if (ctx == null || ctx.projectId() == null || ctx.projectId().isBlank()) {
        return R.ok(List.of());
      }
      sql.append(" AND project_id=?");
      args.add(ctx.projectId());
    }
    sql.append(" ORDER BY project_id");
    List<Map<String, Object>> projectRows = db.queryForList(sql.toString(), args.toArray());

    for (var p : projectRows) {
      String pid = String.valueOf(p.get("projectId"));
      List<Map<String, Object>> regions = db.queryForList(
          "SELECT region_id AS \"regionId\", region_name AS \"regionName\", region_type AS \"regionType\", status"
              + " FROM iam.iam_region_preset WHERE project_id=? ORDER BY region_id",
          pid);
      if (!global && ctx != null && !Set.of("L1_SUPER", "L1_READONLY", "L2_PROJECT").contains(ctx.adminLevel())) {
        regions = regions.stream().filter(r -> Objects.equals(ctx.regionId(), r.get("regionId"))).toList();
      }
      p.put("regions", regions);
    }
    return R.ok(projectRows);
  }

  @GetMapping("/projects/{projectId}/regions")
  public R<List<Map<String, Object>>> regions(
      @PathVariable String projectId,
      @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {
    boolean isService = authorizeCaller(serviceToken);
    LoginUser user = JwtAuthFilter.currentUser();
    UserContext ctx = user == null ? null : user.getUserContext();
    boolean global = isService || (user != null && user.isSuperAdmin())
        || (ctx != null && Set.of("L1_SUPER", "L1_READONLY").contains(ctx.adminLevel()));
    if (!global && (ctx == null || !Objects.equals(ctx.projectId(), projectId))) {
      throw BizException.forbidden("无权读取其他项目的区域目录");
    }
    var rows = db.queryForList(
        "SELECT project_id AS \"projectId\", region_id AS \"regionId\", region_name AS \"regionName\","
            + " region_type AS \"regionType\", status"
            + " FROM iam.iam_region_preset WHERE project_id=? ORDER BY region_id",
        projectId);
    if (!global && ctx != null && !Set.of("L1_SUPER", "L1_READONLY", "L2_PROJECT").contains(ctx.adminLevel())) {
      rows = rows.stream().filter(r -> Objects.equals(ctx.regionId(), r.get("regionId"))).toList();
    }
    return R.ok(rows);
  }
}
