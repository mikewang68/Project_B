package com.bdemo.iam.directory;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.common.R;
import com.bdemo.iam.org.OrgService;
import com.bdemo.iam.org.domain.OrgNode;
import com.bdemo.iam.org.mapper.OrgMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 PSMS 2026-12-23 反馈对应的 IAM 班组字段契约：
 * 1. 目录与移动端 personnelProfile 同源返回 userId、teamId(=group_code)、teamName(=group_name)，workArea 独立；
 * 2. 目录支持 teamId 精确筛选且兼容旧版 8 参调用；
 * 3. 通过 profile 维护传 teamId 时经 OrgService 同步 group_code/group_name/org_path/org_codes，未传 teamId 时不动组织班组。
 */
class PersonnelTeamFieldTest {

    private JdbcTemplate db;
    private OrgService orgService;
    private PersonnelProfileService service;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        OrgMapper orgMapper = mock(OrgMapper.class);
        orgService = new OrgService(orgMapper);
        service = new PersonnelProfileService();
        ReflectionTestUtils.setField(service, "db", db);
        ReflectionTestUtils.setField(service, "orgService", orgService);

        List<OrgNode> nodes = new ArrayList<>();
        nodes.add(orgNode("z1", null, "zone", "Z_NE", "测试场站"));
        nodes.add(orgNode("c1", "z1", "company", "C_STEEL", "装卸公司"));
        nodes.add(orgNode("d1", "c1", "dept", "D_WH", "仓储部"));
        nodes.add(orgNode("g1", "d1", "group", "G_TEAM_1", "装卸一班"));
        nodes.add(orgNode("g2", "d1", "group", "G_TEAM_2", "装卸二班"));
        nodes.add(orgNode("c2", "z1", "company", "C_OTHER", "其他公司"));
        when(orgMapper.selectAll()).thenReturn(nodes);
    }

    private static OrgNode orgNode(String id, String parentId, String type, String code, String name) {
        OrgNode n = new OrgNode();
        n.setId(id);
        n.setParentId(parentId);
        n.setType(type);
        n.setCode(code);
        n.setName(name);
        n.setStatus("active");
        return n;
    }

    @Test
    void directoryAndMobileProfileReturnTeamIdTeamNameFromSameUserIdAndFilterByTeamId() {
        Map<String, Object> row = new HashMap<>();
        row.put("userId", "u-psms-001");
        row.put("employeeNo", "EMP-001");
        row.put("displayName", "张司机");
        row.put("workArea", "粉煤灰卸料区");
        row.put("teamId", "G_TEAM_1");
        row.put("teamName", "装卸一班");
        row.put("dutyStatus", "ON_DUTY");
        row.put("dispatchable", true);
        when(db.queryForList(contains("AS \"teamId\""), any(Object[].class))).thenReturn(List.of(row));
        when(db.queryForList(contains("FROM iam.iam_user WHERE id=?"), eq("u-psms-001"))).thenReturn(List.of(row));

        // 9 参带 teamId 精确筛选
        List<Map<String, Object>> list = service.queryDirectory(
                "PROJECT_B", "SHEN_TIE", null, "GANTRY_DRIVER", null, "ON_DUTY", true, null, "G_TEAM_1");
        assertThat(list).hasSize(1);
        assertThat(list.get(0)).containsEntry("userId", "u-psms-001")
                .containsEntry("teamId", "G_TEAM_1")
                .containsEntry("teamName", "装卸一班")
                .containsEntry("workArea", "粉煤灰卸料区");

        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(db).queryForList(contains("AND group_code=?"), argsCaptor.capture());
        assertThat(List.of(argsCaptor.getValue()))
                .contains("PROJECT_B", "SHEN_TIE", "GANTRY_DRIVER", "ON_DUTY", true, "G_TEAM_1");

        // 移动端 profile 使用同一 userId 查询，返回完全相同的 userId / teamId / teamName
        Map<String, Object> mobile = service.getProfileMap("u-psms-001");
        assertThat(mobile.get("userId")).isEqualTo(list.get(0).get("userId"));
        assertThat(mobile.get("teamId")).isEqualTo(list.get(0).get("teamId"));
        assertThat(mobile.get("teamName")).isEqualTo(list.get(0).get("teamName"));

        // 旧 8 参重载保持兼容且不拼 group_code 过滤
        when(db.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(row));
        List<Map<String, Object>> legacy = service.queryDirectory("PROJECT_B", null, null, null, null, null, true, null);
        assertThat(legacy).hasSize(1);
        assertThat(legacy.get(0)).containsKey("teamId");
    }

    @Test
    @SuppressWarnings("unchecked")
    void updateProfileWithTeamIdSyncsOrgColumnsConsistentlyViaOrgService() {
        when(db.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            return sql.contains("employee_no=? AND id<>?") ? 0 : 1;
        });
        when(db.queryForObject(contains("count(*) FROM iam.iam_org WHERE org_code=?"), eq(Integer.class), eq("G_TEAM_2")))
                .thenReturn(1);
        // Stub information_schema org_code -> parent_id chain lookup
        when(db.queryForList(contains("FROM iam.iam_org WHERE org_code=?"), any(Object[].class))).thenAnswer(inv -> {
            Object[] a = inv.getArguments().length == 2 && inv.getArgument(1) instanceof Object[] arr ? arr : java.util.Arrays.copyOfRange(inv.getArguments(), 1, inv.getArguments().length);
            return switch (String.valueOf(a[0])) {
                case "G_TEAM_2" -> List.of(Map.of("org_code", "G_TEAM_2", "parent_id", "d1", "org_type", "group", "status", "active"));
                case "D_WH" -> List.of(Map.of("org_code", "D_WH", "parent_id", "c1", "org_type", "dept", "status", "active"));
                case "C_STEEL" -> List.of(Map.of("org_code", "C_STEEL", "parent_id", "z1", "org_type", "company", "status", "active"));
                case "Z_NE" -> List.of(Map.of("org_code", "Z_NE", "parent_id", "", "org_type", "zone", "status", "active"));
                default -> List.of();
            };
        });
        when(db.queryForList(contains("SELECT org_code FROM iam.iam_org WHERE id=?"), any(Object[].class))).thenAnswer(inv -> {
            Object[] a = inv.getArguments().length == 2 && inv.getArgument(1) instanceof Object[] arr ? arr : java.util.Arrays.copyOfRange(inv.getArguments(), 1, inv.getArguments().length);
            return switch (String.valueOf(a[0])) {
                case "d1" -> List.of(Map.of("org_code", "D_WH"));
                case "c1" -> List.of(Map.of("org_code", "C_STEEL"));
                case "z1" -> List.of(Map.of("org_code", "Z_NE"));
                default -> List.of();
            };
        });

        var update = new PersonnelProfileService.ProfileUpdate(
                "EMP-002", "GANTRY_DRIVER", "粉煤灰卸料区", null, null, "ON_DUTY", true, null, "G_TEAM_2");
        service.updateProfile("u-psms-001", update);

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(db).update(contains("group_name=?, zone_code="), args.capture());
        Object[] vals = args.getValue();
        // zone, company, dept, group_name, zone_code, company_code, dept_code, group_code, org_path, org_codes
        assertThat(vals[0]).isEqualTo("测试场站");
        assertThat(vals[1]).isEqualTo("装卸公司");
        assertThat(vals[2]).isEqualTo("仓储部");
        assertThat(vals[3]).isEqualTo("装卸二班");
        assertThat(vals[4]).isEqualTo("Z_NE");
        assertThat(vals[5]).isEqualTo("C_STEEL");
        assertThat(vals[6]).isEqualTo("D_WH");
        assertThat(vals[7]).isEqualTo("G_TEAM_2");
        assertThat(String.valueOf(vals[8])).endsWith("装卸二班");
        assertThat(vals[9]).isEqualTo("Z_NE,C_STEEL,D_WH,G_TEAM_2");
    }

    @Test
    void updateProfileWithoutTeamIdNeverTouchesOrgGroupAndRejectsNonGroupCode() {
        when(db.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            return sql.contains("employee_no=? AND id<>?") ? 0 : 1;
        });
        var legacy8 = new PersonnelProfileService.ProfileUpdate(
                "EMP-003", "DISPATCHER", "钢材库", null, null, "ON_DUTY", true, null);
        service.updateProfile("u-1", legacy8);
        verify(db, never()).update(contains("group_code=?"), any(Object[].class));

        // 传非 group 类型编码（如部门编码）应拒绝
        when(db.queryForList(contains("FROM iam.iam_org WHERE org_code=?"), any(Object[].class))).thenAnswer(inv -> {
            Object[] a = inv.getArguments().length == 2 && inv.getArgument(1) instanceof Object[] arr ? arr : java.util.Arrays.copyOfRange(inv.getArguments(), 1, inv.getArguments().length);
            if ("D_WH".equals(a[0])) {
                return List.of(Map.of("org_code", "D_WH", "parent_id", "c1", "org_type", "dept", "status", "active"));
            }
            return List.of();
        });
        var badTeam = new PersonnelProfileService.ProfileUpdate(
                "EMP-003", "DISPATCHER", "钢材库", null, null, "ON_DUTY", true, null, "D_WH");
        assertThatThrownBy(() -> service.updateProfile("u-1", badTeam))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("teamId 必须是 group 类型");
    }

    @Test
    void updateProfileWithBlankTeamIdClearsGroupAndKeepsUpperOrgChain() {
        when(db.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            return sql.contains("employee_no=? AND id<>?") ? 0 : 1;
        });
        when(db.queryForList(contains("zone_code, company_code, dept_code, group_code, org_codes FROM iam.iam_user WHERE id=?"), any(Object[].class)))
                .thenReturn(List.of(Map.of("zone_code", "Z_NE", "company_code", "C_STEEL", "dept_code", "D_WH", "group_code", "G_TEAM_1", "org_codes", "Z_NE,C_STEEL,D_WH,G_TEAM_1")));
        when(db.queryForList(contains("FROM iam.iam_org WHERE org_code=?"), any(Object[].class))).thenAnswer(inv -> {
            Object[] a = inv.getArguments();
            Object val = a.length == 2 && a[1] instanceof Object[] arr ? arr[0] : a[1];
            return "G_TEAM_1".equals(String.valueOf(val))
                    ? List.of(Map.of("org_code", "G_TEAM_1"))
                    : List.of();
        });

        var clearTeam = new PersonnelProfileService.ProfileUpdate(
                "EMP-001", "GANTRY_DRIVER", "粉煤灰卸料区", null, null, "ON_DUTY", true, null, "");
        service.updateProfile("u-psms-001", clearTeam);

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(db).update(contains("group_name=?, zone_code="), args.capture());
        Object[] vals = args.getValue();
        assertThat(vals[3]).isNull();   // group_name
        assertThat(vals[7]).isNull();   // group_code
        assertThat(vals[9]).isEqualTo("Z_NE,C_STEEL,D_WH");  // org_codes keeps zone/company/dept
        assertThat(String.valueOf(vals[8])).doesNotContain("班组");
    }

    @Test
    void directoryControllerExposesTeamIdQueryParameter() throws Exception {
        PersonnelProfileService svc = mock(PersonnelProfileService.class);
        when(svc.queryDirectory(any(), any(), any(), any(), any(), any(), any(), any(), eq("G_TEAM_1")))
                .thenReturn(List.of(Map.of("userId", "u1", "teamId", "G_TEAM_1")));
        var controller = new PersonnelDirectoryController(svc);
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/iam/directory/personnel");
        request.addHeader("X-SSO-Service-Token", "any-svc-token");
        var identity = mock(com.bdemo.iam.sso.SsoServiceIdentity.class);
        when(identity.matchAudience("any-svc-token")).thenReturn("psms");
        ReflectionTestUtils.setField(controller, "serviceIdentity", identity);
        request.setAttribute("x", "1");

        R<Map<String, Object>> res = controller.list("PROJECT_B", null, null, null, null, "G_TEAM_1",
                "ON_DUTY", true, null, "any-svc-token");
        assertThat(res.getCode()).isEqualTo(0);
        assertThat(res.getData().get("count")).isEqualTo(1);
        verify(svc).queryDirectory(eq("PROJECT_B"), any(), any(), any(), any(), eq("ON_DUTY"), eq(true), any(), eq("G_TEAM_1"));
    }
}
