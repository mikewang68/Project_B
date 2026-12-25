package com.bdemo.iam.user;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.org.OrgService;
import com.bdemo.iam.role.domain.Role;
import com.bdemo.iam.role.mapper.RoleMapper;
import com.bdemo.iam.security.LoginUser;
import com.bdemo.iam.security.LoginUserLoader;
import com.bdemo.iam.user.domain.User;
import com.bdemo.iam.user.mapper.UserMapper;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService implements LoginUserLoader {

  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UserService.class);

  private final UserMapper userMapper;
  private final RoleMapper roleMapper;
  private final OrgService orgService;
  private final com.bdemo.iam.permission.PermissionService permissionService;
  private final PasswordEncoder passwordEncoder;

  public UserService(
      UserMapper userMapper,
      RoleMapper roleMapper,
      OrgService orgService,
      com.bdemo.iam.permission.PermissionService permissionService,
      PasswordEncoder passwordEncoder) {
    this.userMapper = userMapper;
    this.roleMapper = roleMapper;
    this.orgService = orgService;
    this.permissionService = permissionService;
    this.passwordEncoder = passwordEncoder;
  }

  @org.springframework.beans.factory.annotation.Autowired
  private com.bdemo.iam.security.mapper.SessionMapper sessions;

  @org.springframework.beans.factory.annotation.Autowired
  private com.bdemo.iam.provisioning.IdentityTasks identities;

  @org.springframework.beans.factory.annotation.Autowired
  private com.bdemo.iam.security.AppScopePolicy appScopes;

  @org.springframework.beans.factory.annotation.Autowired
  private com.bdemo.iam.scope.ScopeContextService scopeContexts;

  @org.springframework.beans.factory.annotation.Autowired
  private com.bdemo.iam.scope.ScopeProvisioning scopeProvisioning;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private com.bdemo.iam.security.SecurityPolicyService securityPolicy;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private com.bdemo.iam.directory.PersonnelProfileService personnelProfiles;

  private com.bdemo.iam.security.SodPolicyValidator sodPolicy = new com.bdemo.iam.security.SodPolicyValidator();

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setSodPolicy(com.bdemo.iam.security.SodPolicyValidator sodPolicy) {
    if (sodPolicy != null) {
      this.sodPolicy = sodPolicy;
    }
  }

  private void validateRawPassword(String rawPassword) {
    if (securityPolicy != null) {
      securityPolicy.validatePassword(rawPassword);
    } else if (rawPassword == null || rawPassword.length() < 6) {
      throw BizException.badRequest("密码至少 6 位");
    }
  }

  // ---- 查询 ----

  public List<User> list(String keyword, String status, String roleId) {
    String kw = keyword == null || keyword.isBlank() ? null : "%" + keyword.trim() + "%";
    LoginUser current = com.bdemo.iam.security.JwtAuthFilter.currentUser();
    String scopeZone = null;
    String scopeCompany = null;
    if (current != null && current.getUserContext()==null && !hasGlobalUserRead(current)) {
      // 非全权管理员：只允许看到本人可信域内的用户；域缺失则 fail-closed 返回空集合
      scopeZone = current.getScopeZone();
      scopeCompany = current.getScopeCompany();
      if ((scopeZone == null || scopeZone.isBlank())
          && (scopeCompany == null || scopeCompany.isBlank())) {
        return new java.util.ArrayList<>();
      }
    }
    List<User> users =
        userMapper.selectList(
            UserMapper.COLUMNS,
            status,
            kw == null ? null : keyword.trim(),
            kw,
            scopeZone,
            scopeCompany);
    users=new java.util.ArrayList<>(users);
    if(appScopes!=null) users.removeIf(u -> !appScopes.visible("USER",u.getId()));
    for (User u : users) {
      hydrate(u);
    }
    if (roleId != null && !roleId.isBlank()) {
      users.removeIf(u -> !u.getRoleIds().contains(roleId));
    }
    return users;
  }

  public User get(String id) {
    User u = userMapper.selectById(id);
    if (u == null) {
      throw BizException.notFound("用户不存在");
    }
    if(appScopes!=null && !appScopes.visible("USER",id)) throw BizException.notFound("用户不存在");
    LoginUser current = com.bdemo.iam.security.JwtAuthFilter.currentUser();
    if (current != null && !hasGlobalUserRead(current) && !inCurrentScope(current, u)) {
      // 与列表保持一致的 fail-closed：不能通过猜 ID 读取域外用户
      throw BizException.notFound("用户不存在");
    }
    hydrate(u);
    return u;
  }

  /** Self-profile restoration does not grant permission to list other users. */
  public User currentProfile(LoginUser current) {
    if (current == null || current.getUserId() == null) throw BizException.unauthorized("未登录或登录已过期");
    User user = userMapper.selectById(current.getUserId());
    if (user == null) throw BizException.notFound("用户不存在");
    hydrate(user);
    return user;
  }

  private boolean hasGlobalUserRead(LoginUser current) {
    return current.isSuperAdmin() || current.isReadOnly() && current.getRoles().stream()
        .anyMatch(role -> "platform_auditor_readonly".equalsIgnoreCase(role));
  }

  /** 判断目标用户是否落在当前登录主体的可信数据域内。 */
  private boolean inCurrentScope(LoginUser current, User target) {
    if(current.getUserContext()!=null)return appScopes!=null&&appScopes.visible("USER",target.getId());
    String zone = current.getScopeZone();
    String company = current.getScopeCompany();
    boolean hasZone = zone != null && !zone.isBlank();
    boolean hasCompany = company != null && !company.isBlank();
    if (!hasZone && !hasCompany) {
      return false;
    }
    boolean zoneOk = !hasZone || zone.equals(target.getZoneCode());
    boolean companyOk = !hasCompany || company.equals(target.getCompanyCode());
    return zoneOk && companyOk;
  }

  private void hydrate(User u) {
    u.setRoleIds(userMapper.selectRoleIds(u.getId()));
    List<String> codes = new java.util.ArrayList<>();
    if (u.getZoneCode() != null) codes.add(u.getZoneCode());
    if (u.getCompanyCode() != null) codes.add(u.getCompanyCode());
    if (u.getDeptCode() != null) codes.add(u.getDeptCode());
    if (u.getGroupCode() != null) codes.add(u.getGroupCode());
    u.setOrgCodes(codes);
    u.setFabricIdentity(identities.status(u.getId()));
    if (personnelProfiles != null) personnelProfiles.hydrate(u);
  }

  // ---- CRUD ----

  @Transactional
  public User create(
      String username,
      String name,
      String phone,
      String email,
      String rawPassword,
      List<String> roleIds,
      List<String> orgCodes,
      String status,
      String blockchainId,
      String blockchainAddress) {
    return createInternal(username,name,phone,email,rawPassword,roleIds,orgCodes,status,blockchainId,blockchainAddress,null);
  }

  @Transactional
  public User createScoped(com.bdemo.iam.user.dto.UserUpsertRequest r,com.bdemo.iam.scope.ScopeProvisioning.Plan plan) {
    return createInternal(r.username(),r.name(),r.phone(),r.email(),r.password(),r.roleIds(),plan.orgCodes(),r.status(),r.blockchainId(),r.blockchainAddress(),plan);
  }

  private User createInternal(String username,String name,String phone,String email,String rawPassword,
      List<String> roleIds,List<String> orgCodes,String status,String blockchainId,String blockchainAddress,
      com.bdemo.iam.scope.ScopeProvisioning.Plan plan) {
    if (blockchainId != null || blockchainAddress != null)
      throw BizException.badRequest("身份字段由服务端管理");
    username = username == null ? null : username.trim();
    if (username == null || username.isBlank()) {
      throw BizException.badRequest("请输入用户名");
    }
    if (username.length() < 3 || username.length() > 64) {
      throw BizException.badRequest("用户名长度需为 3-64 位");
    }
    if (!username.matches("^[A-Za-z0-9_.-]+$")) {
      throw BizException.badRequest("用户名仅支持字母、数字、下划线、点和连字符");
    }
    validateRawPassword(rawPassword);
    if (userMapper.countByUsername(username) > 0) {
      throw new UsernameConflictException();
    }
    if(plan==null)validateRoles(roleIds);else {scopeProvisioning.validateRoles(plan,roleIds);sodPolicy.assertNoUserRoleCombinationConflict(roleIds,roleMapper,username);}
    OrgService.OrgResolveResult org = orgService.resolve(orgCodes);
    identities.validateOrganization(org.companyCode);
    LocalDateTime now = LocalDateTime.now();
    String id = java.util.UUID.randomUUID().toString().replace("-", "");
    userMapper.insert(
        id,
        username,
        passwordEncoder.encode(rawPassword),
        name,
        emptyToNull(phone),
        emptyToNull(email),
        status == null ? "active" : status,
        org.zone,
        org.company,
        org.dept,
        org.group,
        org.zoneCode,
        org.companyCode,
        org.deptCode,
        org.groupCode,
        org.orgPath,
        joinOrgCodes(orgCodes, org),
        null,
        null,
        now);
    if(plan!=null)scopeProvisioning.apply(id,plan);
    replaceRoles(id, roleIds);
    if(plan!=null)scopeProvisioning.refreshReadonlyBindings(id);
    if(appScopes!=null) appScopes.recordCreated("USER",id);
    identities.sync(id, "USER_CHANGED");
    return get(id);
  }

  @Transactional
  public User update(
      String id,
      String name,
      String phone,
      String email,
      String rawPassword,
      List<String> roleIds,
      List<String> orgCodes,
      String status,
      String blockchainId,
      String blockchainAddress,
      LoginUser current) {
    if(appScopes!=null) appScopes.requireOwned("USER",id);
    if (blockchainId != null || blockchainAddress != null)
      throw BizException.badRequest("身份字段由服务端管理");
    userMapper.lockUser(id);
    User existing = userMapper.selectById(id);
    if (existing == null) {
      throw BizException.notFound("用户不存在");
    }
    protectAdministrator(existing);
    if(scopeProvisioning!=null)scopeProvisioning.validateExistingUserRoles(id,roleIds);
    validateRoles(roleIds);
    if (current != null && id.equals(current.getUserId()) && "disabled".equals(status)) {
      throw BizException.badRequest("不能停用当前登录账号");
    }
    OrgService.OrgResolveResult org = orgService.resolve(orgCodes);
    identities.validateOrganization(org.companyCode);
    String passwordHash = null;
    if (rawPassword != null && !rawPassword.isBlank()) {
      validateRawPassword(rawPassword);
      passwordHash = passwordEncoder.encode(rawPassword);
    }
    userMapper.update(
        id,
        name,
        emptyToNull(phone),
        emptyToNull(email),
        status == null ? existing.getStatus() : status,
        org.zone,
        org.company,
        org.dept,
        org.group,
        org.zoneCode,
        org.companyCode,
        org.deptCode,
        org.groupCode,
        org.orgPath,
        joinOrgCodes(orgCodes, org),
        existing.getBlockchainId(),
        existing.getBlockchainAddress(),
        passwordHash,
        LocalDateTime.now());
    sessions.revokeUser(id);
    replaceRoles(id, roleIds);
    if(scopeProvisioning!=null)scopeProvisioning.refreshReadonlyBindings(id);
    identities.sync(id, "USER_CHANGED");
    return get(id);
  }

  @Transactional
  public void delete(String id, LoginUser current) {
    if(appScopes!=null) appScopes.requireOwned("USER",id);
    userMapper.lockUser(id);
    if (current != null && id.equals(current.getUserId())) {
      throw BizException.badRequest("不能删除当前登录账号");
    }
    if (userMapper.selectById(id) == null) {
      throw BizException.notFound("用户不存在");
    }
    protectAdministrator(userMapper.selectById(id));
    sessions.revokeUser(id);
    userMapper.logicDelete(id, LocalDateTime.now());
    identities.sync(id, "USER_DELETED");
    userMapper.deleteUserRoles(id);
  }

  @Transactional
  public User setStatus(String id, String target, LoginUser current) {
    if(appScopes!=null) appScopes.requireOwned("USER",id);
    userMapper.lockUser(id);
    User u = userMapper.selectById(id);
    if (u == null) {
      throw BizException.notFound("用户不存在");
    }
    protectAdministrator(u);
    if (!java.util.Set.of("active", "disabled").contains(target))
      throw BizException.badRequest("用户状态非法");
    if (target.equals(u.getStatus())) {
      if(scopeProvisioning!=null)scopeProvisioning.refreshReadonlyBindings(id);
      return get(id);
    }
    if (current != null && id.equals(current.getUserId()) && "disabled".equals(target)) {
      throw BizException.badRequest("不能停用当前登录账号");
    }
    sessions.revokeUser(id);
    userMapper.updateStatus(id, target, LocalDateTime.now());
    if(scopeProvisioning!=null)scopeProvisioning.refreshReadonlyBindings(id);
    identities.sync(id, "USER_STATUS");
    return get(id);
  }

  @Transactional
  public void resetPassword(String id, String rawPassword) {
    if(appScopes!=null) appScopes.requireOwned("USER",id);
    userMapper.lockUser(id);
    if (userMapper.selectById(id) == null) {
      throw BizException.notFound("用户不存在");
    }
    protectAdministrator(userMapper.selectById(id));
    validateRawPassword(rawPassword);
    sessions.revokeUser(id);
    userMapper.updatePassword(id, passwordEncoder.encode(rawPassword), LocalDateTime.now());
    identities.audit(id, "PASSWORD_RESET");
  }

  @Transactional
  public User assignRoles(String id, List<String> roleIds) {
    if(appScopes!=null) appScopes.requireOwned("USER",id);
    userMapper.lockUser(id);
    if (userMapper.selectById(id) == null) {
      throw BizException.notFound("用户不存在");
    }
    protectAdministrator(userMapper.selectById(id));
    if(scopeProvisioning!=null)scopeProvisioning.validateExistingUserRoles(id,roleIds);
    validateRoles(roleIds);
    sessions.revokeUser(id);
    replaceRoles(id, roleIds);
    if(scopeProvisioning!=null)scopeProvisioning.syncBindings(id);
    identities.sync(id, "USER_CHANGED");
    return get(id);
  }

  // ---- 认证加载 ----

  @Override
  public LoginUser load(String userId) {
    User u = userMapper.selectById(userId);
    if (u == null || !"active".equals(u.getStatus())) {
      return null;
    }
    List<String> roleIds = userMapper.selectRoleIds(userId);
    boolean hasSuperAdmin = false;
    boolean hasReadonlyAuditor = false;
    Set<String> activeRoleCodes = new HashSet<>();
    Set<String> scopedApps = new HashSet<>();

    for (String rid : roleIds) {
      Role role = roleMapper.selectById(rid);
      if (role != null && "active".equals(role.getStatus())) {
        String code = role.getCode();
        activeRoleCodes.add(code);
        if ("super_admin".equalsIgnoreCase(code) || "PLATFORM_ADMIN_FULL".equalsIgnoreCase(code)) {
          hasSuperAdmin = true;
        }
        if ("PLATFORM_AUDITOR_READONLY".equalsIgnoreCase(code)
            || "auditor_readonly".equalsIgnoreCase(code)
            || "readonly_auditor".equalsIgnoreCase(code)
            || "platform_auditor_readonly".equalsIgnoreCase(code)
            || "auditor".equalsIgnoreCase(code)) {
          hasReadonlyAuditor = true;
        }
      }
    }

    boolean readOnly = false;
    String accessMode = "SCOPED_USER";
    boolean effectiveSuperAdmin = false;

    if (hasReadonlyAuditor) {
      readOnly = true;
      accessMode = "READONLY_AUDITOR";
      effectiveSuperAdmin = false; // 只读硬否决剥离 superAdmin 写绕过能力
      if (hasSuperAdmin) {
        log.warn("Security Alert: User {} ({}) assigned both FULL_ADMIN and READONLY_AUDITOR. Readonly Hard Veto prevails.",
            u.getUsername(), userId);
      }
    } else if (hasSuperAdmin) {
      readOnly = false;
      accessMode = "FULL_ADMIN";
      effectiveSuperAdmin = true;
    } else {
      readOnly = false;
      accessMode = "SCOPED_USER";
      effectiveSuperAdmin = false;
    }

    Set<String> perms = permissionService.codesByRoleIds(roleIds);
    if(appScopes!=null) scopedApps.addAll(appScopes.allowedApps(userId));
    LoginUser loginUser = new LoginUser(u.getId(), u.getUsername(), u.getName(), effectiveSuperAdmin, perms);
    loginUser.setReadOnly(readOnly);
    loginUser.setAccessMode(accessMode);
    loginUser.setRoles(activeRoleCodes);
    loginUser.setScopedApps(scopedApps);
    if(appScopes!=null)loginUser.setAdminAppCodes(new java.util.HashSet<>(roleMapper.selectAdminApps(userId)));
    // 可信数据域：直接取库内归属，供行级查询下推过滤；客户端 Header 不参与
    loginUser.setScopeZone(u.getZoneCode());
    loginUser.setScopeCompany(u.getCompanyCode());
    if(scopeContexts!=null)scopeContexts.enrich(loginUser);
    return loginUser;
  }

  /** 登录成功后组装用户拥有的完整角色对象（前端需要角色名展示）；停用角色不返回，其权限本就不生效。 */
  public List<Role> loadRoles(String userId) {
    List<String> roleIds = userMapper.selectRoleIds(userId);
    return roleIds.stream()
        .map(roleMapper::selectById)
        .filter(java.util.Objects::nonNull)
        .filter(r -> "active".equals(r.getStatus()))
        .toList();
  }

  public void touchLastLogin(String userId) {
    userMapper.updateLastLogin(userId, LocalDateTime.now());
  }

  /** 供 AuthService 做密码校验 */
  public java.util.Map<String, Object> authRow(String username) {
    return userMapper.selectAuthByUsername(username);
  }

  public User byUsername(String username) {
    var row = userMapper.selectAuthByUsername(username);
    if (row == null) {
      return null;
    }
    return get((String) row.get("id"));
  }

  // ---- 内部 ----

  private void protectAdministrator(User user) {
    if (user != null
        && userMapper.selectRoleIds(user.getId()).stream()
            .map(roleMapper::selectById)
            .filter(java.util.Objects::nonNull)
            .anyMatch(role -> "super_admin".equals(role.getCode())))
      throw BizException.badRequest("内置管理员账号必须通过受控维护流程变更");
  }

  private void replaceRoles(String userId, List<String> roleIds) {
    List<String> ids = roleIds == null ? List.of() : roleIds.stream().distinct().toList();
    userMapper.deleteUserRoles(userId);
    if (!ids.isEmpty()) {
      userMapper.insertUserRoles(userId, ids);
    }
  }

  private void validateRoles(List<String> roleIds) {
    if (roleIds == null || roleIds.isEmpty()) {
      throw BizException.badRequest("请至少选择一个角色");
    }
    Set<String> seen = new HashSet<>();
    for (String rid : roleIds) {
      Role role = roleMapper.selectById(rid);
      if (role == null) {
        throw BizException.badRequest("角色不存在：" + rid);
      }
      if (!"active".equals(role.getStatus())) {
        throw BizException.badRequest("角色「" + role.getName() + "」已停用，不能分配");
      }
      var actor = com.bdemo.iam.security.JwtAuthFilter.currentUser();
      if(appScopes!=null) appScopes.requireAssignableRole(rid,role.getCode());
      if ("super_admin".equals(role.getCode()) && (actor == null || !actor.isSuperAdmin()))
        throw BizException.forbidden("仅系统管理员可授予管理员角色");
      seen.add(rid);
    }
    sodPolicy.assertNoUserRoleCombinationConflict(roleIds, roleMapper, null);
  }

  private String emptyToNull(String s) {
    return s == null || s.isBlank() ? null : s;
  }

  /**
   * 拼接 org_codes 冗余列（逗号分隔，无空格），与种子格式及 zone/company/dept/group 四个 code 列严格同源， 不直接信任入参（非法组织编码在
   * resolve 阶段会被拒绝）。
   */
  private String joinOrgCodes(List<String> requested, OrgService.OrgResolveResult org) {
    List<String> codes = new java.util.ArrayList<>();
    if (org.zoneCode != null) codes.add(org.zoneCode);
    if (org.companyCode != null) codes.add(org.companyCode);
    if (org.deptCode != null) codes.add(org.deptCode);
    if (org.groupCode != null) codes.add(org.groupCode);
    return codes.isEmpty() ? null : String.join(",", codes);
  }
}
