package com.bdemo.sys.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.bdemo.sys.config.domain.SysConfigItem;
import com.bdemo.sys.log.LogService;
import com.bdemo.sys.security.LoginUser;
import com.bdemo.sys.security.SysSsoSessions;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 验证参数保存接口的审计日志契约（★2.5.2 参数修改须生成审计日志）：
 * - saveGroup 保存修改项时写入 action=edit、module=config 的审计记录并带变更数量；
 * - 新增与覆盖保存同样写审计记录；未产生变更时不产生无意义重复审计。
 */
class ConfigControllerAuditContractTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static LoginUser adminUser() {
        return new LoginUser("u-admin", "e2e_admin", "E2E管理员", true, Set.of("sys:config:list:view", "sys:config:list:edit"));
    }

    @Test
    void saveGroupRecordsConfigAuditWhenValuesChanged() {
        ConfigService service = mock(ConfigService.class);
        LogService logService = mock(LogService.class);
        ConfigController controller = new ConfigController(service, logService);
        HttpServletRequest req = Mockito.mock(HttpServletRequest.class);
        when(req.getMethod()).thenReturn("PUT");
        when(req.getRequestURI()).thenReturn("/api/v1/sys/configs/group/仓储参数(WMS)");

        LoginUser user = adminUser();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, List.of()));

        when(service.saveGroup(eq("仓储参数(WMS)"), any())).thenReturn(1);
        var body = new com.bdemo.sys.config.dto.ConfigGroupRequest();
        var e = new com.bdemo.sys.config.dto.ConfigGroupRequest.Entry();
        e.setKey("wms.steel.spanCount");
        e.setValue("15");
        body.setEntries(List.of(e));

        var res = controller.saveGroup("仓储参数(WMS)", body, req);
        assertEquals(0, res.getCode());
        assertEquals(1, res.getData().get("updated"));
        verify(logService, times(1)).record(eq(user), eq("operation"), eq("config"), eq("edit"),
                eq("系统配置"), contains("仓储参数(WMS)"), eq("PUT"), eq("/api/v1/sys/configs/group/仓储参数(WMS)"),
                any(), eq("success"));
    }

    @Test
    void saveGroupDoesNotWriteAuditWhenNoValueChanged() {
        ConfigService service = mock(ConfigService.class);
        LogService logService = mock(LogService.class);
        ConfigController controller = new ConfigController(service, logService);
        HttpServletRequest req = Mockito.mock(HttpServletRequest.class);
        when(req.getMethod()).thenReturn("PUT");
        when(req.getRequestURI()).thenReturn("/api/v1/sys/configs/group/仓储参数(WMS)");

        when(service.saveGroup(anyString(), any())).thenReturn(0);
        var body = new com.bdemo.sys.config.dto.ConfigGroupRequest();
        controller.saveGroup("仓储参数(WMS)", body, req);
        verify(logService, never()).record(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void scopedUserCannotReadOtherProjectConfigOrGlobalSecurityPolicy() {
        ConfigService service = mock(ConfigService.class);
        LogService logService = mock(LogService.class);
        ConfigController controller = new ConfigController(service, logService);

        var scope = new com.bproject.iam.context.ScopeTriple("PROJECT_B", "SHEN_TIE", "WMS");
        var sql = com.bproject.iam.context.ScopeSql.build(com.bproject.iam.context.ScopeSql.Mode.SCOPED, List.of(scope));
        var ctx = new com.bproject.iam.context.UserContext(
                2, "u-l2", "proj_b_user", "u-l2", "ProjectB", "L2_PROJECT", false, "SYS",
                "PROJECT_B", null, null, com.bproject.iam.context.ScopeSql.Mode.SCOPED,
                List.of(scope), List.of(scope), Set.of("r"), Set.of("SYS:config"), Map.of("SYS:config", Set.of("VIEW")),
                Set.of(), "v1", sql.my_info(), sql.my_project_zone_info(),
                sql.my_info_template(), sql.my_project_zone_info_template(), sql.scope_params());
        LoginUser scoped = new LoginUser("u-l2", "proj_b_user", "ProjectB", false, Set.of("sys:config:list:view"));
        scoped.setUserContext(ctx);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(scoped, null, List.of()));

        assertThrows(com.bdemo.sys.common.BizException.class,
                () -> controller.effective("PROJECT_C", null, "WMS", null));
        assertThrows(com.bdemo.sys.common.BizException.class,
                () -> controller.securityPolicy(null));
    }

    @Test
    void exportTaskCsvRequiresExportPermissionNotOnlyView() {
        var taskSvc = mock(com.bdemo.sys.log.task.TaskEventLogService.class);
        var logService = mock(LogService.class);
        var controller = new com.bdemo.sys.log.task.TaskEventLogController(taskSvc, logService);
        HttpServletRequest req = Mockito.mock(HttpServletRequest.class);

        LoginUser viewOnly = new LoginUser("u-v", "viewer", "查看员", false, Set.of("sys:log:list:view"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(viewOnly, null, List.of()));
        assertThrows(com.bdemo.sys.common.BizException.class,
                () -> controller.exportTaskCsv("SYS-CFG-20261225", null, null, null, req));
    }
}
