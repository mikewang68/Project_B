package com.bdemo.iam.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.health.HealthFinding;
import com.bdemo.iam.health.PermissionHealthReport;
import com.bdemo.iam.health.PermissionHealthService;
import com.bdemo.iam.org.OrgService;
import com.bdemo.iam.permission.PermissionService;
import com.bdemo.iam.permission.domain.PermissionNode;
import com.bdemo.iam.permission.mapper.PermissionMapper;
import com.bdemo.iam.provisioning.IdentityTasks;
import com.bdemo.iam.role.RoleService;
import com.bdemo.iam.role.domain.Role;
import com.bdemo.iam.role.dto.RolePermissionRow;
import com.bdemo.iam.role.mapper.RoleMapper;
import com.bdemo.iam.scope.ScopeManagementService;
import com.bdemo.iam.security.mapper.SessionMapper;
import com.bdemo.iam.user.UserService;
import com.bdemo.iam.user.domain.User;
import com.bdemo.iam.user.dto.UserRoleRow;
import com.bdemo.iam.user.mapper.UserMapper;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 职责分离（SoD, ★2.5.1）自动化单测：
 * 同一角色或同一账号不得同时具备「远程操作/设备控制权限」与「审计日志删除/篡改权限」。
 */
class SodPolicyValidatorTest {

    private final SodPolicyValidator validator = new SodPolicyValidator();

    // ---- 1. 权限分类判定（无误报、无漏报） ----

    @Test
    void classifiesRemoteOperationAndAuditLogDeleteAccurately() {
        assertTrue(validator.isRemoteOperationPermission("dt:device:control:execute"));
        assertTrue(validator.isRemoteOperationPermission("crane:remote:operate"));
        assertTrue(validator.isRemoteOperationPermission("plc:control:write"));
        assertTrue(validator.isRemoteOperationPermission("equipment:telecontrol:execute"));

        // 只读浏览不构成远程操作
        assertFalse(validator.isRemoteOperationPermission("dt:device:control:view"));
        assertFalse(validator.isRemoteOperationPermission("device:remote:read"));
        assertFalse(validator.isRemoteOperationPermission("dts:scene:view"));
        assertFalse(validator.isRemoteOperationPermission("sys:log:list:view"));

        // 审计日志删除/篡改类
        assertTrue(validator.isAuditLogDeletePermission("ems:monitor:operlog:remove"));
        assertTrue(validator.isAuditLogDeletePermission("ems:monitor:logininfor:remove"));
        assertTrue(validator.isAuditLogDeletePermission("pps:api:audit-logs:write"));
        assertTrue(validator.isAuditLogDeletePermission("audit:log:delete"));
        assertTrue(validator.isAuditLogDeletePermission("sys:log:list:delete"));
        assertTrue(validator.isAuditLogDeletePermission("iam:log:op:delete"));
        assertTrue(validator.isAuditLogDeletePermission("iam:audit:delete"));

        // 审计日志只读/导出与普通业务删除不误报
        assertFalse(validator.isAuditLogDeletePermission("sys:log:list:view"));
        assertFalse(validator.isAuditLogDeletePermission("sys:log:list:export"));
        assertFalse(validator.isAuditLogDeletePermission("iam:log:op:view"));
        assertFalse(validator.isAuditLogDeletePermission("trust:audit:read"));
        assertFalse(validator.isAuditLogDeletePermission("iam:user:delete:delete"));
        assertFalse(validator.isAuditLogDeletePermission("wms:stockin:order:delete"));
    }

    @Test
    void classifiesV2MenuActionsAccurately() {
        assertTrue(validator.isRemoteOperationMenuAction("PLC:remote-control", "EXECUTE"));
        assertTrue(validator.isRemoteOperationMenuAction("DT:device-control", "EDIT"));
        assertFalse(validator.isRemoteOperationMenuAction("DT:device-control", "VIEW"));

        assertTrue(validator.isAuditLogDeleteMenuAction("SYS:logs", "DELETE"));
        assertTrue(validator.isAuditLogDeleteMenuAction("EMCS:500", "DELETE"));
        assertTrue(validator.isAuditLogDeleteMenuAction("PSMS:ui-013", "DELETE"));
        assertTrue(validator.isAuditLogDeleteMenuAction("EHMS:audit-logs", "DELETE"));
        assertFalse(validator.isAuditLogDeleteMenuAction("SYS:logs", "VIEW"));
        assertFalse(validator.isAuditLogDeleteMenuAction("SYS:logs", "EXPORT"));

        BizException ex = assertThrows(BizException.class, () ->
                validator.assertNoMenuActionConflict(
                        List.of(
                                new ScopeManagementService.Action("DT:device-control", "EXECUTE"),
                                new ScopeManagementService.Action("SYS:logs", "DELETE")),
                        Set.of(),
                        "角色测试"));
        assertEquals(409, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("职责分离"));
        assertTrue(ex.getMessage().contains("★2.5.1"));

        // 远程控制 + 日志只读不冲突
        validator.assertNoMenuActionConflict(
                List.of(
                        new ScopeManagementService.Action("DT:device-control", "EXECUTE"),
                        new ScopeManagementService.Action("SYS:logs", "VIEW")),
                Set.of(),
                "角色测试");
    }

    // ---- 2. RoleService 角色级与跨角色级联 SoD 校验 ----

    @Test
    void roleCreateBlocksRemoteControlPlusAuditLogDelete() throws Exception {
        RoleMapper roleMapper = mock(RoleMapper.class);
        UserMapper userMapper = mock(UserMapper.class);
        PermissionMapper permMapper = mock(PermissionMapper.class);
        RoleService roleService = new RoleService(roleMapper, userMapper, permMapper);
        inject(roleService, "identities", mock(IdentityTasks.class));

        when(roleMapper.countByCode("bad_sod_role")).thenReturn(0);
        when(permMapper.selectAllButtons()).thenReturn(List.of(
                button("dt:device:control:execute"),
                button("ems:monitor:operlog:remove")));

        BizException ex = assertThrows(BizException.class, () ->
                roleService.create("冲突角色", "bad_sod_role", "desc",
                        List.of("dt:device:control:execute", "ems:monitor:operlog:remove"), "active"));
        assertEquals(409, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("职责分离"));
        assertTrue(ex.getMessage().contains("dt:device:control:execute"));
        assertTrue(ex.getMessage().contains("ems:monitor:operlog:remove"));
        verify(roleMapper, never()).insert(any(), any(), any(), any(), any(), any());
    }

    @Test
    void roleAssignPermissionsBlocksIntraRoleAndCrossRoleUserConflict() throws Exception {
        RoleMapper roleMapper = mock(RoleMapper.class);
        UserMapper userMapper = mock(UserMapper.class);
        PermissionMapper permMapper = mock(PermissionMapper.class);
        RoleService roleService = new RoleService(roleMapper, userMapper, permMapper);
        inject(roleService, "identities", mock(IdentityTasks.class));

        Role roleA = role("r-remote", "remote_op", "远程操作员", "active");
        Role roleB = role("r-audit", "audit_cleaner", "日志清理测试角色", "active");
        when(roleMapper.selectById("r-remote")).thenReturn(roleA);
        when(roleMapper.selectById("r-audit")).thenReturn(roleB);
        when(permMapper.selectAllButtons()).thenReturn(List.of(
                button("dt:device:control:execute"),
                button("ems:monitor:operlog:remove"),
                button("sys:log:list:view")));

        // 场景 A：单角色内部同时授予两个冲突权限 -> 409 拒绝
        BizException ex1 = assertThrows(BizException.class, () ->
                roleService.assignPermissions("r-remote",
                        List.of("dt:device:control:execute", "ems:monitor:operlog:remove")));
        assertEquals(409, ex1.getHttpStatus());
        verify(roleMapper, never()).deleteRolePermissions(anyString());

        // 场景 B：跨角色级联冲突 —— 用户 u1 同时拥有 r-remote 和 r-audit（已有 operlog:remove），
        // 给 r-remote 增加 dt:device:control:execute 会导致 u1 事实同时具备两项互斥权 -> 409 拒绝
        when(userMapper.selectUserIdsByRole("r-remote")).thenReturn(List.of("u1"));
        User u1 = user("u1", "dual_user");
        when(userMapper.selectById("u1")).thenReturn(u1);
        when(userMapper.selectRoleIds("u1")).thenReturn(List.of("r-remote", "r-audit"));
        when(roleMapper.selectPermissionCodes("r-audit")).thenReturn(List.of("ems:monitor:operlog:remove"));

        BizException ex2 = assertThrows(BizException.class, () ->
                roleService.assignPermissions("r-remote", List.of("dt:device:control:execute")));
        assertEquals(409, ex2.getHttpStatus());
        assertTrue(ex2.getMessage().contains("dual_user"));
        verify(roleMapper, never()).deleteRolePermissions(anyString());

        // 场景 C：无冲突组合（远程控制 + 日志只读）-> 允许通过
        when(roleMapper.selectPermissionCodes("r-audit")).thenReturn(List.of("sys:log:list:view"));
        roleService.assignPermissions("r-remote", List.of("dt:device:control:execute"));
        verify(roleMapper).insertRolePermissions("r-remote", List.of("dt:device:control:execute"));
    }

    // ---- 3. UserService 跨角色用户绑定 SoD 校验 ----

    @Test
    void userAssignRolesBlocksConflictingRoleCombinationAndAllowsSafeCombination() throws Exception {
        UserMapper userMapper = mock(UserMapper.class);
        RoleMapper roleMapper = mock(RoleMapper.class);
        OrgService orgService = mock(OrgService.class);
        PermissionService permService = mock(PermissionService.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        UserService userService = new UserService(userMapper, roleMapper, orgService, permService, encoder);
        inject(userService, "sessions", mock(SessionMapper.class));
        inject(userService, "identities", mock(IdentityTasks.class));

        User target = user("u-test", "tester_sod");
        Role roleRemote = role("r-remote", "operator", "远程操控岗", "active");
        Role roleLogDel = role("r-logdel", "lw_emcs_admin", "EMCS管理员", "active");
        Role roleLogRead = role("r-logread", "viewer", "日志查看岗", "active");

        when(userMapper.selectById("u-test")).thenReturn(target);
        when(userMapper.selectRoleIds("u-test")).thenReturn(List.of());
        when(roleMapper.selectById("r-remote")).thenReturn(roleRemote);
        when(roleMapper.selectById("r-logdel")).thenReturn(roleLogDel);
        when(roleMapper.selectById("r-logread")).thenReturn(roleLogRead);
        when(roleMapper.selectPermissionCodes("r-remote")).thenReturn(List.of("dt:device:control:execute"));
        when(roleMapper.selectPermissionCodes("r-logdel")).thenReturn(List.of("ems:monitor:operlog:remove"));
        when(roleMapper.selectPermissionCodes("r-logread")).thenReturn(List.of("sys:log:list:view"));

        // 互斥角色组合 -> 409 拒绝且不写入 user_role
        BizException ex = assertThrows(BizException.class, () ->
                userService.assignRoles("u-test", List.of("r-remote", "r-logdel")));
        assertEquals(409, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("职责分离"));
        assertTrue(ex.getMessage().contains("★2.5.1"));
        verify(userMapper, never()).insertUserRoles(anyString(), anyList());

        // 非互斥组合（远程控制 + 日志只读）-> 允许
        userService.assignRoles("u-test", List.of("r-remote", "r-logread"));
        verify(userMapper).insertUserRoles("u-test", List.of("r-remote", "r-logread"));
    }

    // ---- 4. PermissionHealthService IAM-007 规则巡检 ----

    @Test
    void permissionHealthDetectsRoleAndUserSodConflictsAsHigh() {
        RoleMapper roleMapper = mock(RoleMapper.class);
        UserMapper userMapper = mock(UserMapper.class);
        PermissionMapper permMapper = mock(PermissionMapper.class);
        PermissionHealthService health = new PermissionHealthService(roleMapper, userMapper, permMapper);

        Role r1 = role("r1", "remote_role", "远程操作角色", "active");
        Role r2 = role("r2", "logdel_role", "日志删除角色", "active");
        User u1 = user("u1", "bob_conflict");

        when(roleMapper.selectAll()).thenReturn(List.of(r1, r2));
        when(permMapper.selectAllButtons()).thenReturn(List.of(
                button("dt:device:control:execute"),
                button("audit:log:delete")));
        when(userMapper.selectAll()).thenReturn(List.of(u1));
        when(roleMapper.selectAllRolePermissionRows()).thenReturn(List.of(
                rp("r1", "dt:device:control:execute"),
                rp("r2", "audit:log:delete")));
        when(userMapper.selectAllUserRoleRows()).thenReturn(List.of(
                ur("u1", "r1"),
                ur("u1", "r2")));

        PermissionHealthReport report = health.analyze();
        HealthFinding f = report.getFindings().stream()
                .filter(x -> "IAM-007".equals(x.getRuleId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected IAM-007 SOD_CONFLICT finding"));
        assertEquals("HIGH", f.getSeverity());
        assertEquals("SOD_CONFLICT", f.getType());
        assertTrue(f.getDescription().contains("bob_conflict"));
    }

    // ---- helpers ----

    private static PermissionNode button(String code) {
        PermissionNode n = new PermissionNode();
        n.setId("p-" + code);
        n.setNodeType("BUTTON");
        n.setCode(code);
        n.setName(code);
        n.setSystem("iam");
        return n;
    }

    private static Role role(String id, String code, String name, String status) {
        Role r = new Role();
        r.setId(id);
        r.setCode(code);
        r.setName(name);
        r.setStatus(status);
        return r;
    }

    private static User user(String id, String username) {
        User u = new User();
        u.setId(id);
        u.setUsername(username);
        u.setStatus("active");
        return u;
    }

    private static RolePermissionRow rp(String roleId, String code) {
        RolePermissionRow row = new RolePermissionRow();
        row.setRoleId(roleId);
        row.setPermissionCode(code);
        return row;
    }

    private static UserRoleRow ur(String userId, String roleId) {
        UserRoleRow row = new UserRoleRow();
        row.setUserId(userId);
        row.setRoleId(roleId);
        return row;
    }

    private static void inject(Object target, String fieldName, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(fieldName);
        f.setAccessible(true);
        f.set(target, value);
    }
}
