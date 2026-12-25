package com.bdemo.iam.role;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.permission.domain.PermissionNode;
import com.bdemo.iam.permission.mapper.PermissionMapper;
import com.bdemo.iam.role.domain.Role;
import com.bdemo.iam.role.mapper.RoleMapper;
import com.bdemo.iam.user.mapper.UserMapper;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoleService {

  private final RoleMapper roleMapper;
  private final UserMapper userMapper;
  private final PermissionMapper permissionMapper;

  public RoleService(
      RoleMapper roleMapper, UserMapper userMapper, PermissionMapper permissionMapper) {
    this.roleMapper = roleMapper;
    this.userMapper = userMapper;
    this.permissionMapper = permissionMapper;
  }

  @org.springframework.beans.factory.annotation.Autowired
  private com.bdemo.iam.provisioning.IdentityTasks identities;
  @org.springframework.beans.factory.annotation.Autowired private com.bdemo.iam.security.AppScopePolicy appScopes;
  private com.bdemo.iam.security.SodPolicyValidator sodPolicy = new com.bdemo.iam.security.SodPolicyValidator();

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setSodPolicy(com.bdemo.iam.security.SodPolicyValidator sodPolicy) {
    if (sodPolicy != null) {
      this.sodPolicy = sodPolicy;
    }
  }

  public List<Role> list() {
    List<Role> roles = new java.util.ArrayList<>(roleMapper.selectAll());
    if(appScopes!=null) roles.removeIf(r->!appScopes.visible("ROLE",r.getId()));
    roles.forEach(r -> r.setPermCodes(roleMapper.selectPermissionCodes(r.getId())));
    return roles;
  }

  public Role get(String id) {
    if(appScopes!=null && !appScopes.visible("ROLE",id))throw BizException.notFound("角色不存在");
    Role role = roleMapper.selectById(id);
    if (role == null) {
      throw BizException.notFound("角色不存在");
    }
    role.setPermCodes(roleMapper.selectPermissionCodes(id));
    return role;
  }

  @Transactional
  public Role create(
      String name, String code, String description, List<String> permCodes, String status) {
    code = code == null ? null : code.trim();
    if (code == null || code.isBlank()) {
      throw BizException.badRequest("请输入角色编码");
    }
    if(Set.of("SUPER_ADMIN","PLATFORM_ADMIN_FULL","PLATFORM_AUDITOR_READONLY").contains(code.toUpperCase(java.util.Locale.ROOT)))
      throw BizException.forbidden("保留角色不能通过业务接口创建");
    if (roleMapper.countByCode(code) > 0) {
      throw BizException.conflict("角色编码已存在：" + code);
    }
    validatePermCodes(permCodes);
    sodPolicy.assertNoRolePermissionConflict(permCodes);
    LocalDateTime now = LocalDateTime.now();
    String id = "r" + System.currentTimeMillis() + ThreadLocalRandom.current().nextInt(10, 99);
    identities.audit(id, "ROLE_CREATED");
    roleMapper.insert(id, code, name, description, status == null ? "active" : status, now);
    if (permCodes != null && !permCodes.isEmpty()) {
      roleMapper.insertRolePermissions(id, permCodes.stream().distinct().toList());
    }
    if(appScopes!=null)appScopes.recordCreated("ROLE",id);
    return get(id);
  }

  @Transactional
  public Role update(String id, String name, String description, String status) {
    Role existing = mustExist(id);
    protect(existing);
    identities.audit(id, "ROLE_UPDATED");
    roleMapper.update(
        id, name, description, status == null ? existing.getStatus() : status, LocalDateTime.now());
    return get(id);
  }

  @Transactional
  public Role updateStatus(String id, String status) {
    protect(mustExist(id));
    if (!java.util.Set.of("active", "inactive").contains(status))
      throw BizException.badRequest("角色状态非法");
    identities.audit(id, "ROLE_STATUS");
    String target = "inactive".equals(status) ? "inactive" : "active";
    roleMapper.updateStatus(id, target, LocalDateTime.now());
    return get(id);
  }

  @Transactional
  public void delete(String id) {
    if(appScopes!=null)appScopes.requireOwned("ROLE",id);
    Role existing = mustExist(id);
    if ("super_admin".equals(existing.getCode())) {
      throw BizException.badRequest("内置系统管理员角色不可删除");
    }
    List<String> users = userMapper.selectUserIdsByRole(id);
    if (users != null && !users.isEmpty()) {
      throw BizException.badRequest("该角色仍被用户使用，无法删除");
    }
    LocalDateTime now = LocalDateTime.now();
    identities.audit(id, "ROLE_DELETED");
    roleMapper.logicDelete(id, now);
    roleMapper.deleteRolePermissions(id);
  }

  @Transactional
  public Role assignPermissions(String roleId, List<String> permCodes) {
    if(appScopes!=null)appScopes.requireOwned("ROLE",roleId);
    Role role = mustExist(roleId);
    if ("super_admin".equals(role.getCode())) {
      throw BizException.badRequest("内置管理员角色权限由系统内置，不允许修改");
    }
    validatePermCodes(permCodes);
    sodPolicy.assertRolePermissionsSafeForExistingUsers(roleId, permCodes, roleMapper, userMapper);
    List<String> codes =
        permCodes == null ? List.of() : permCodes.stream().distinct().sorted().toList();
    identities.audit(roleId, "ROLE_PERMISSIONS");
    roleMapper.deleteRolePermissions(roleId);
    if (!codes.isEmpty()) {
      roleMapper.insertRolePermissions(roleId, codes);
    }
    if(appScopes!=null)appScopes.updateRoleScopes(roleId);
    return get(roleId);
  }

  private void protect(Role role) {
    if(appScopes!=null)appScopes.requireOwned("ROLE",role.getId());
    if ("super_admin".equals(role.getCode())) throw BizException.badRequest("内置管理员角色不可停用或修改");
  }

  private Role mustExist(String id) {
    Role role = roleMapper.selectById(id);
    if (role == null) {
      throw BizException.notFound("角色不存在");
    }
    return role;
  }

  private void validatePermCodes(List<String> permCodes) {
    if(appScopes!=null)appScopes.requireDelegable(permCodes);
    if (permCodes == null || permCodes.isEmpty()) {
      return;
    }
    Set<String> catalog = new HashSet<>();
    for (PermissionNode btn : permissionMapper.selectAllButtons()) {
      catalog.add(btn.getCode());
    }
    for (String code : permCodes) {
      if (!catalog.contains(code)) {
        throw BizException.badRequest("权限编码不存在于权限目录：" + code);
      }
    }
  }
}
