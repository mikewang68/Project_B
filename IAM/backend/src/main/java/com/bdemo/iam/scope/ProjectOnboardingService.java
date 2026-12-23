package com.bdemo.iam.scope;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.log.OperationLogger;
import com.bdemo.iam.provisioning.UserCreation;
import com.bdemo.iam.user.domain.User;
import com.bdemo.iam.user.dto.UserUpsertRequest;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 动态新增项目一键初始化引擎（WP2 核心：支持如动态新增 Project C 及跨项目复用与就绪度自检）。
 *
 * <p>严格红线：仅克隆元数据、授权骨架与默认岗位模板，<b>严禁复制任何旧项目业务数据</b>。
 */
@Service
public class ProjectOnboardingService {

  private final JdbcTemplate db;
  private final ScopeContextService contexts;
  private final ScopeProvisioning provisioning;
  private final OperationLogger operationLogger;
  @Autowired(required = false)
  private UserCreation userCreation;

  public ProjectOnboardingService(
      JdbcTemplate db,
      ScopeContextService contexts,
      ScopeProvisioning provisioning,
      OperationLogger operationLogger) {
    this.db = db;
    this.contexts = contexts;
    this.provisioning = provisioning;
    this.operationLogger = operationLogger;
  }

  public record RegionSpec(String regionId, String regionName, String regionType) {}

  public record L2AdminSpec(
      String username,
      String displayName,
      String password,
      String phone,
      List<String> orgCodes) {}

  public record OnboardRequest(
      String projectId,
      String projectName,
      String companyName,
      List<RegionSpec> regions,
      List<String> subsystemCodes,
      String templateProjectId,
      Boolean activateL2,
      Boolean createStandardRole,
      L2AdminSpec l2Admin) {}

  @Transactional
  public Map<String, Object> onboard(OnboardRequest req) {
    UserContext actor = contexts.requireManager(true);
    if (!actor.managementCapabilities().contains("CONFIGURE_PLATFORM")) {
      throw BizException.forbidden("动态新增项目仅限 L1 平台管理员执行");
    }
    if (req == null) throw BizException.badRequest("建项参数不能为空");
    String projectId = validateCode(req.projectId(), 64, "项目编码");
    String projectName = validateName(req.projectName(), "项目名称");
    String companyName = req.companyName() == null ? "" : req.companyName().trim();
    if (companyName.length() > 128) throw BizException.badRequest("所属企业名称不能超过128字");

    List<RegionSpec> regions = req.regions() == null ? List.of() : req.regions();
    if (regions.isEmpty()) throw BizException.badRequest("至少须配置 1 个初始作业区域");

    // 校验模板项目（可选）
    String templateProject = req.templateProjectId() == null || req.templateProjectId().isBlank()
        ? null : validateCode(req.templateProjectId(), 64, "模板项目编码");
    if (templateProject != null && templateProject.equals(projectId)) {
      throw BizException.badRequest("模板项目不能与新建项目编码相同");
    }
    if (templateProject != null) {
      Integer tplExists = db.queryForObject(
          "SELECT count(*) FROM iam.iam_project_preset WHERE project_id=?", Integer.class, templateProject);
      if (tplExists == null || tplExists != 1) throw BizException.notFound("模板项目不存在：" + templateProject);
    }

    // 校验启用子系统清单
    List<String> activeApps = db.queryForList(
        "SELECT app_code FROM iam.iam_navigation_app WHERE enabled=1 AND valid=1 AND in_nav_scope=1 ORDER BY sort_order",
        String.class);
    Set<String> activeAppSet = new LinkedHashSet<>(activeApps);
    List<String> selectedApps = (req.subsystemCodes() == null || req.subsystemCodes().isEmpty())
        ? activeApps
        : req.subsystemCodes().stream()
            .filter(Objects::nonNull)
            .map(s -> s.trim().toUpperCase(Locale.ROOT))
            .filter(s -> !s.isBlank())
            .distinct()
            .toList();
    for (String app : selectedApps) {
      if (!activeAppSet.contains(app)) {
        throw BizException.badRequest("子系统未登记或未启用：" + app);
      }
    }

    boolean activateL2 = req.activateL2() == null || req.activateL2();
    boolean createRole = req.createStandardRole() == null || req.createStandardRole();

    // 1. 写入或更新 iam_project_preset（新项目默认 active）
    Integer existingProj = db.queryForObject(
        "SELECT count(*) FROM iam.iam_project_preset WHERE project_id=?", Integer.class, projectId);
    if (existingProj != null && existingProj > 0) {
      throw BizException.conflict("项目编码已存在：" + projectId + "（如需微调请使用编辑入口）");
    }
    db.update(
        "INSERT INTO iam.iam_project_preset(project_id, project_name, company_name, status, authz_version, created_by)"
            + " VALUES(?,?,?,'active',1,?)",
        projectId, projectName, companyName.isBlank() ? null : companyName, actor.userId());

    // 2. 写入区域 iam_region_preset；同时生成供 DBA 在整合库执行的 common.project/site/region 三级幂等同步脚本
    List<String> regionIds = new ArrayList<>();
    List<RegionSpec> validRegions = new ArrayList<>();
    for (RegionSpec r : regions) {
      String rid = validateCode(r.regionId(), 64, "区域编码");
      String rname = validateName(r.regionName(), "区域名称");
      String rtype = r.regionType() == null || r.regionType().isBlank() ? "BUSINESS" : r.regionType().trim();
      if (rtype.length() > 32) throw BizException.badRequest("区域类型不能超过32字");
      if (regionIds.contains(rid)) throw BizException.badRequest("重复的区域编码：" + rid);
      regionIds.add(rid);
      validRegions.add(new RegionSpec(rid, rname, rtype));
      db.update(
          "INSERT INTO iam.iam_region_preset(project_id, region_id, region_name, region_type, status, created_by)"
              + " VALUES(?,?,?,?,'active',?)",
          projectId, rid, rname, rtype, actor.userId());
    }
    String commonRegionSql = buildCommonMasterDataSyncSql(projectId, projectName, validRegions);
    CommonSyncResult commonSync = writeCommonMasterDataIfAvailable(projectId, projectName, validRegions);

    // 3. 批量写入系统授权 iam_project_system_grant 与菜单动作授权 iam_project_menu_grant
    int systemGrants = 0;
    int menuGrants = 0;
    Set<String> standardRoleViewKeys = new LinkedHashSet<>();

    // 预先读取模板项目中每个子系统的菜单动作授权（仅取不同菜单动作组合，不带旧区域名）
    Map<String, List<Map<String, Object>>> templateGrantsByApp = new HashMap<>();
    if (templateProject != null) {
      var tplRows = db.queryForList(
          "SELECT DISTINCT subsystem_code, stable_menu_key, op_code"
              + " FROM iam.iam_project_menu_grant"
              + " WHERE project_id=? AND l1_allowed=TRUE"
              + " ORDER BY subsystem_code, stable_menu_key, op_code",
          templateProject);
      for (var tr : tplRows) {
        templateGrantsByApp.computeIfAbsent(String.valueOf(tr.get("subsystem_code")), k -> new ArrayList<>())
            .add(tr);
      }
    }

    for (String rid : regionIds) {
      for (String app : selectedApps) {
        db.update(
            "INSERT INTO iam.iam_project_system_grant(project_id, region_id, subsystem_code, l1_allowed, l2_enabled, updated_by)"
                + " VALUES(?,?,?,TRUE,?,?)",
            projectId, rid, app, activateL2, actor.userId());
        systemGrants++;

        List<Map<String, Object>> toGrant = templateGrantsByApp.get(app);
        if (toGrant != null && !toGrant.isEmpty()) {
          for (var g : toGrant) {
            String mk = String.valueOf(g.get("stable_menu_key"));
            String op = String.valueOf(g.get("op_code"));
            menuGrants += insertMenuGrantSafe(projectId, rid, app, mk, op, activateL2, actor.userId());
            if ("VIEW".equals(op)) standardRoleViewKeys.add(mk);
          }
        } else {
          // 模板无该系统记录时：自动为该系统所有已发布可导航页面（含 DTS）授予已启用的菜单动作（至少 VIEW）
          var menuOps = db.queryForList(
              "SELECT n.stable_menu_key, COALESCE(m.op_code, 'VIEW') AS op_code"
                  + " FROM iam.iam_navigation_menu n"
                  + " LEFT JOIN iam.iam_menu_operation m ON m.stable_menu_key = n.stable_menu_key AND m.enabled = TRUE"
                  + " WHERE n.navigation_app_code=? AND n.menu_kind='PAGE' AND n.valid=1 AND n.enabled=1 AND n.nav_eligible=1",
              app);
          for (var mo : menuOps) {
            String mk = String.valueOf(mo.get("stable_menu_key"));
            String op = String.valueOf(mo.get("op_code"));
            // 确保 iam_menu_operation 存在，满足外键约束（兼容 openGauss 无 ON CONFLICT）
            int opUpdated = db.update(
                "UPDATE iam.iam_menu_operation SET enabled=TRUE WHERE stable_menu_key=? AND op_code=?",
                mk, op);
            if (opUpdated == 0) {
              db.update(
                  "INSERT INTO iam.iam_menu_operation(stable_menu_key, op_code, enabled) VALUES(?,?,TRUE)",
                  mk, op);
            }
            menuGrants += insertMenuGrantSafe(projectId, rid, app, mk, op, activateL2, actor.userId());
            if ("VIEW".equals(op)) standardRoleViewKeys.add(mk);
          }
        }
      }
    }

    // 4. 可选创建标准项目级只读浏览岗位（便于 L2 管理员立即跨系统只读巡检）
    String standardRoleId = null;
    if (createRole && !standardRoleViewKeys.isEmpty()) {
      standardRoleId = UUID.randomUUID().toString().replace("-", "");
      String bizCode = ("PR_" + projectId + "_READER").toUpperCase(Locale.ROOT);
      if (bizCode.length() > 64) bizCode = bizCode.substring(0, 64);
      db.update(
          "INSERT INTO iam.iam_role(id, role_code, role_name, description, status, role_scope, project_id, business_role_code)"
              + " VALUES(?,?,?,?, 'active', 'PROJECT', ?, ?)",
          standardRoleId, "BR_" + standardRoleId, projectName + "·项目只读浏览岗",
          "由动态建项向导自动生成的项目级只读岗位模板", projectId, bizCode);
      db.update("INSERT INTO iam.iam_management_owner(object_kind, object_id, app_code) VALUES('ROLE', ?, 'GLOBAL')",
          standardRoleId);
      for (String mk : standardRoleViewKeys) {
        Integer exists = db.queryForObject(
            "SELECT count(*) FROM iam.iam_role_operation_grant WHERE role_id=? AND stable_menu_key=? AND op_code='VIEW'",
            Integer.class, standardRoleId, mk);
        if (exists == null || exists == 0) {
          db.update(
              "INSERT INTO iam.iam_role_operation_grant(role_id, stable_menu_key, op_code, created_by)"
                  + " VALUES(?, ?, 'VIEW', ?)",
              standardRoleId, mk, actor.userId());
        }
      }
    }

    // 5. 可选创建初始 L2 项目管理员（不要求强制，空 username 即跳过）
    String l2AdminId = null;
    if (req.l2Admin() != null && req.l2Admin().username() != null && !req.l2Admin().username().isBlank()) {
      if (userCreation == null) throw BizException.badRequest("用户供给组件未就绪");
      var adminSpec = req.l2Admin();
      List<String> roleIds = standardRoleId != null ? List.of(standardRoleId) : List.of();
      UserUpsertRequest uReq = new UserUpsertRequest(
          adminSpec.username().trim(),
          adminSpec.displayName() == null || adminSpec.displayName().isBlank()
              ? projectName + "管理员" : adminSpec.displayName().trim(),
          adminSpec.phone(),
          null,
          adminSpec.password(),
          roleIds,
          adminSpec.orgCodes() == null ? List.of() : adminSpec.orgCodes(),
          "active",
          null,
          null,
          "L2_PROJECT",
          false,
          projectId,
          null,
          null);
      User created = userCreation.create("onboard-" + projectId + "-" + UUID.randomUUID(), uReq);
      l2AdminId = created.getId();
    }

    // 6. 同步可信范围绑定 & 审计
    provisioning.syncAllBindings();
    operationLogger.record(
        actor.username(), actor.userId(), "operation", "project", "onboard",
        projectId,
        String.format("动态新增项目 %s（%d区域/%d系统许可/%d菜单动作，模板=%s，0业务数据复制）",
            projectId, regionIds.size(), systemGrants, menuGrants,
            templateProject == null ? "自动基线" : templateProject),
        "POST", "/management/projects/onboard", "", "success");

    Map<String, Object> out = new LinkedHashMap<>();
    out.put("projectId", projectId);
    out.put("projectName", projectName);
    out.put("status", "active");
    out.put("regions", regionIds);
    out.put("enabledSubsystems", selectedApps);
    out.put("systemGrantsCreated", systemGrants);
    out.put("menuGrantsCreated", menuGrants);
    out.put("standardRoleId", standardRoleId);
    out.put("l2AdminUserId", l2AdminId);
    out.put("clonedFromTemplate", templateProject);
    out.put("businessDataCopied", 0);
    out.put("commonRegionSyncSql", commonRegionSql);
    out.put("commonMasterDataWritten", commonSync.written());
    out.put("commonMasterDataStatus", commonSync.status());
    out.put("commonMasterDataRows", commonSync.rowsWritten());
    return out;
  }

  record CommonSyncResult(boolean written, String status, int rowsWritten) {}

  /**
   * 在整合库同一数据源下（bpoc_iam_app 已获 common.project/site/region 仅 INSERT 权限，2026-12-24 周绪敬授权），
   * 同步执行三级幂等插入；若为分库部署（无 common 表或无 INSERT 权限），安全降级为仅返回 SQL 供 DBA 执行，不报错也不污染事务。
   *
   * <p>说明：openGauss 不支持 ON CONFLICT，统一采用 INSERT ... SELECT ... WHERE NOT EXISTS 幂等写法；
   * 所有 SQL 均为参数绑定（占位符 ?），杜绝 SQL 注入。
   */
  private CommonSyncResult writeCommonMasterDataIfAvailable(String projectId, String projectName, List<RegionSpec> regions) {
    Integer tables = db.queryForObject(
        "SELECT count(*) FROM information_schema.tables WHERE table_schema='common' AND table_name IN ('project','site','region')",
        Integer.class);
    if (tables == null || tables != 3) {
      return new CommonSyncResult(false, "SKIPPED_NO_COMMON_SCHEMA_IN_DATASOURCE", 0);
    }
    Boolean canInsert = db.queryForObject(
        "SELECT has_table_privilege(current_user, 'common.project', 'INSERT')"
            + " AND has_table_privilege(current_user, 'common.site', 'INSERT')"
            + " AND has_table_privilege(current_user, 'common.region', 'INSERT')",
        Boolean.class);
    if (!Boolean.TRUE.equals(canInsert)) {
      return new CommonSyncResult(false, "SKIPPED_NO_INSERT_PRIVILEGE_ON_COMMON", 0);
    }

    int rows = 0;
    rows += db.update(
        "INSERT INTO common.project(project_id, project_name, enabled) SELECT ?, ?, TRUE"
            + " WHERE NOT EXISTS (SELECT 1 FROM common.project WHERE project_id = ?)",
        projectId, projectName, projectId);
    for (RegionSpec r : regions) {
      String rid = r.regionId();
      String siteId = defaultSiteId(rid);
      rows += db.update(
          "INSERT INTO common.site(site_id, project_id, site_code, site_name, enabled) SELECT ?, ?, ?, ?, TRUE"
              + " WHERE NOT EXISTS (SELECT 1 FROM common.site WHERE site_id = ?)"
              + " AND NOT EXISTS (SELECT 1 FROM common.site WHERE project_id = ? AND site_code = ?)",
          siteId, projectId, rid, r.regionName() + "站场", siteId, projectId, rid);
      rows += db.update(
          "INSERT INTO common.region(project_id, region_id, site_id, region_name, enabled)"
              + " SELECT ?, ?, s.site_id, ?, TRUE FROM common.site s"
              + " WHERE s.project_id = ? AND (s.site_id = ?"
              + " OR (NOT EXISTS (SELECT 1 FROM common.site x WHERE x.site_id = ?) AND s.site_code = ?))"
              + " AND NOT EXISTS (SELECT 1 FROM common.region r WHERE r.project_id = s.project_id AND r.region_id = ?)",
          projectId, rid, r.regionName(), projectId, siteId, siteId, rid, rid);
    }
    return new CommonSyncResult(true, "WRITTEN_IDEMPOTENT", rows);
  }

  /**
   * 生成供 DBA 在整合库（如 bpoc_integrated_v10，PG 兼容模式）执行的 common.project / common.site / common.region
   * 三级幂等同步 SQL。
   *
   * <p>以整合库实盘 DDL 为准：common.project(project_id, project_name, enabled)、common.site(site_id, project_id, site_code, site_name, enabled)、
   * common.region(project_id, region_id, site_id, region_name, enabled)，复合外键 FK(project_id, site_id) -> common.site(project_id, site_id)。
   */
  static String buildCommonMasterDataSyncSql(String projectId, String projectName, List<RegionSpec> regions) {
    String safePid = projectId.replace("'", "''");
    String safePname = projectName.replace("'", "''");
    StringBuilder sb = new StringBuilder();
    sb.append("-- 供 DBA 在整合库执行的 common 三级主数据同步（由 IAM 生成，需人工核对归属后执行）\n");
    sb.append("INSERT INTO common.project(project_id, project_name, enabled)\n")
        .append("SELECT '").append(safePid).append("', '").append(safePname).append("', TRUE\n")
        .append("WHERE NOT EXISTS (SELECT 1 FROM common.project WHERE project_id = '").append(safePid).append("');\n");
    for (RegionSpec r : regions) {
      String rid = r.regionId();
      String siteId = defaultSiteId(rid);
      String safeRid = rid.replace("'", "''");
      String safeSite = siteId.replace("'", "''");
      String safeRname = r.regionName().replace("'", "''");
      sb.append("INSERT INTO common.site(site_id, project_id, site_code, site_name, enabled)\n")
          .append("SELECT '").append(safeSite).append("', '").append(safePid).append("', '").append(safeRid)
          .append("', '").append(safeRname).append("站场', TRUE\n")
          .append("WHERE NOT EXISTS (SELECT 1 FROM common.site WHERE site_id = '").append(safeSite)
          .append("') AND NOT EXISTS (SELECT 1 FROM common.site WHERE project_id = '").append(safePid)
          .append("' AND site_code = '").append(safeRid).append("');\n");
      // 收紧判重：优先按确定性 site_id 匹配，仅当默认 site_id 未落库时才回退匹配同 project_id 下 site_code=regionId 的场站
      sb.append("INSERT INTO common.region(project_id, region_id, site_id, region_name, enabled)\n")
          .append("SELECT '").append(safePid).append("', '").append(safeRid).append("', s.site_id, '").append(safeRname).append("', TRUE\n")
          .append("FROM common.site s WHERE s.project_id = '").append(safePid)
          .append("' AND (s.site_id = '").append(safeSite)
          .append("' OR (NOT EXISTS (SELECT 1 FROM common.site x WHERE x.site_id = '").append(safeSite)
          .append("') AND s.site_code = '").append(safeRid).append("'))\n")
          .append("  AND NOT EXISTS (SELECT 1 FROM common.region r WHERE r.project_id = '").append(safePid)
          .append("' AND r.region_id = '").append(safeRid).append("');\n");
    }
    return sb.toString().trim();
  }

  static String defaultSiteId(String regionId) {
    String base = "SITE_" + regionId;
    if (base.length() <= 64) return base;
    String digest = UUID.nameUUIDFromBytes(base.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        .toString().replace("-", "").substring(0, 12);
    return base.substring(0, 64 - 13) + "_" + digest;
  }

  /** 新项目跨系统接入就绪度自检报告。 */
  public Map<String, Object> readiness(String projectId) {
    UserContext actor = contexts.requireManager(false);
    String pid = validateCode(projectId, 64, "项目编码");
    boolean isL1 = Set.of("L1_SUPER", "L1_READONLY").contains(actor.adminLevel());
    if (!isL1 && !Objects.equals(actor.projectId(), pid)) {
      throw BizException.forbidden("无权查看其他项目的就绪度报告");
    }

    var projects = db.queryForList(
        "SELECT project_id, project_name, company_name, status, authz_version, created_at"
            + " FROM iam.iam_project_preset WHERE project_id=?", pid);
    if (projects.isEmpty()) throw BizException.notFound("项目不存在：" + pid);
    var proj = projects.get(0);

    var regions = db.queryForList(
        "SELECT region_id, region_name, region_type, status FROM iam.iam_region_preset WHERE project_id=? ORDER BY region_id", pid);
    long activeRegions = regions.stream().filter(r -> "active".equals(r.get("status"))).count();

    var sysGrants = db.queryForList(
        "SELECT g.region_id, g.subsystem_code, g.l1_allowed, g.l2_enabled, a.display_name, a.context_contract_max"
            + " FROM iam.iam_project_system_grant g"
            + " JOIN iam.iam_navigation_app a ON a.app_code = g.subsystem_code"
            + " WHERE g.project_id=? ORDER BY g.region_id, a.sort_order", pid);
    long activeSystemGrants = sysGrants.stream()
        .filter(g -> Boolean.TRUE.equals(g.get("l1_allowed")) && Boolean.TRUE.equals(g.get("l2_enabled"))).count();

    Integer grantedMenus = db.queryForObject(
        "SELECT count(*) FROM iam.iam_project_menu_grant WHERE project_id=? AND l1_allowed=TRUE AND l2_checked=TRUE",
        Integer.class, pid);
    Integer l2Admins = db.queryForObject(
        "SELECT count(*) FROM iam.iam_user WHERE deleted=0 AND status='active' AND admin_level='L2_PROJECT' AND project_id=?",
        Integer.class, pid);
    Integer scopedUsers = db.queryForObject(
        "SELECT count(*) FROM iam.iam_user WHERE deleted=0 AND status='active' AND project_id=?",
        Integer.class, pid);
    Integer projectRoles = db.queryForObject(
        "SELECT count(*) FROM iam.iam_role WHERE deleted=0 AND status='active' AND project_id=?",
        Integer.class, pid);

    int sysConfigOverrides = -1;
    try {
      Integer hasSysConfig = db.queryForObject(
          "SELECT count(*) FROM information_schema.tables WHERE table_schema='sys' AND table_name='sys_config'",
          Integer.class);
      if (hasSysConfig != null && hasSysConfig > 0) {
        Integer cnt = db.queryForObject(
            "SELECT count(*) FROM sys.sys_config WHERE scope_kind='PROJECT' AND project_id=?", Integer.class, pid);
        sysConfigOverrides = cnt == null ? 0 : cnt;
      }
    } catch (Exception ignored) {
      // 分库场景下 SYS 表不在本库中
    }

    List<Map<String, Object>> checks = new ArrayList<>();
    checks.add(check("PROJECT_ACTIVE", "项目主档已启用", "active".equals(proj.get("status")),
        "状态=" + proj.get("status") + ", 版本=" + proj.get("authz_version")));
    checks.add(check("REGIONS_READY", "已登记有效作业区域", activeRegions > 0,
        "有效区域 " + activeRegions + " / 总计 " + regions.size()));
    checks.add(check("SYSTEM_GRANTS_READY", "区域与子系统双级授权已开通", activeSystemGrants > 0,
        "L1许可且L2启用 " + activeSystemGrants + " 项"));
    checks.add(check("MENU_GRANTS_READY", "动态菜单动作授权已配置", grantedMenus != null && grantedMenus > 0,
        "已生效菜单动作 " + (grantedMenus == null ? 0 : grantedMenus) + " 条"));
    checks.add(check("ROLE_TEMPLATE_READY", "项目级/区域级业务岗位已配置", projectRoles != null && projectRoles > 0,
        "有效岗位 " + (projectRoles == null ? 0 : projectRoles) + " 个"));
    checks.add(check("L2_ADMIN_READY", "项目管理员 (L2) 已配置", l2Admins != null && l2Admins > 0,
        "活跃 L2 管理员 " + (l2Admins == null ? 0 : l2Admins) + " 人（全项目活跃账号 " + (scopedUsers == null ? 0 : scopedUsers) + " 人）"));
    checks.add(check("SYS_CONFIG_LAYER", "SYS 项目级配置继承层", true,
        sysConfigOverrides < 0 ? "自动继承 SYS 全局配置（分库模式）"
            : (sysConfigOverrides == 0 ? "当前继承 SYS 全局默认配置，可随时在 SYS 添加项目覆盖" : "已存在 " + sysConfigOverrides + " 项项目专属覆盖配置")));

    // 各业务子系统兼容清单
    Set<String> enabledCodes = new LinkedHashSet<>();
    for (var g : sysGrants) {
      if (Boolean.TRUE.equals(g.get("l1_allowed")) && Boolean.TRUE.equals(g.get("l2_enabled"))) {
        enabledCodes.add(String.valueOf(g.get("subsystem_code")));
      }
    }
    List<Map<String, Object>> downstreamChecklist = new ArrayList<>();
    for (String code : enabledCodes) {
      String hint = switch (code) {
        case "IAM", "SYS" -> "底座已原生动态兼容，无需改造";
        case "DTS" -> "只读网关原生支持任意新项目隔离，后续按需接入该场站场景配置";
        case "WMS" -> "需业务负责人初始化该项目对应逻辑仓库/货主并校验 my_info 隔离";
        case "PSMS" -> "需业务负责人配置该项目作业区 work_area 与工单默认流程";
        case "EHMS" -> "需业务负责人登记该项目一物一码设备台账并验证零跨区泄漏";
        case "SCS" -> "需业务负责人导入该项目脱敏 CAD 坐标与围栏配置";
        case "TRUST" -> "需确认该项目区块存证来源与本地组织映射";
        default -> "需核对 IAM 上下文三字段(project_id/region_id/subsystem_code)接入";
      };
      downstreamChecklist.add(Map.of("subsystemCode", code, "iamAuthorized", true, "adapterNote", hint));
    }

    boolean iamReady = checks.stream()
        .filter(c -> !Set.of("L2_ADMIN_READY", "SYS_CONFIG_LAYER").contains(c.get("code")))
        .allMatch(c -> Boolean.TRUE.equals(c.get("passed")));

    Map<String, Object> report = new LinkedHashMap<>();
    report.put("projectId", pid);
    report.put("projectName", proj.get("project_name"));
    report.put("status", proj.get("status"));
    report.put("iamReady", iamReady);
    report.put("regions", regions);
    report.put("checks", checks);
    report.put("downstreamChecklist", downstreamChecklist);
    return report;
  }

  private int insertMenuGrantSafe(String pid, String rid, String app, String mk, String op,
      boolean l2Checked, String actorId) {
    Integer exists = db.queryForObject(
        "SELECT count(*) FROM iam.iam_project_menu_grant"
            + " WHERE project_id=? AND region_id=? AND subsystem_code=? AND stable_menu_key=? AND op_code=?",
        Integer.class, pid, rid, app, mk, op);
    if (exists != null && exists > 0) return 0;
    return db.update(
        "INSERT INTO iam.iam_project_menu_grant(project_id, region_id, subsystem_code, stable_menu_key, op_code, l1_allowed, l2_checked, updated_by)"
            + " VALUES(?,?,?,?,?,TRUE,?,?)",
        pid, rid, app, mk, op, l2Checked, actorId);
  }

  private static Map<String, Object> check(String code, String title, boolean passed, String detail) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("code", code);
    m.put("title", title);
    m.put("passed", passed);
    m.put("detail", detail);
    return m;
  }

  private static String validateCode(String raw, int max, String label) {
    try {
      return ScopeTriple.identifier(raw, max);
    } catch (IllegalArgumentException e) {
      throw BizException.badRequest(label + "格式无效（仅支持字母、数字、下划线和连字符）");
    }
  }

  private static String validateName(String raw, String label) {
    if (raw == null || raw.isBlank() || raw.trim().length() > 128) {
      throw BizException.badRequest(label + "不能为空且不能超过128字");
    }
    return raw.trim();
  }
}
