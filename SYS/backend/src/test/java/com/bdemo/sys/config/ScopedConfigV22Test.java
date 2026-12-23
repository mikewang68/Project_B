package com.bdemo.sys.config;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.config.domain.SysConfigItem;
import com.bdemo.sys.config.mapper.ConfigMapper;
import com.bdemo.sys.log.RequestTimingFilter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * V22 SYS 分层配置继承（GLOBAL < PROJECT < REGION_SYSTEM）、安全策略导出、核心项删除保护与耗时埋点测试。
 */
class ScopedConfigV22Test {

    private static SysConfigItem item(String id, String key, String value, String scopeKind,
                                      String projectId, String regionId, String subsystemCode) {
        SysConfigItem c = new SysConfigItem();
        c.setId(id);
        c.setGroup("基础设置");
        c.setLabel(key);
        c.setKey(key);
        c.setValue(value);
        c.setType("string");
        c.setEditable(1);
        c.setScopeKind(scopeKind);
        c.setProjectId(projectId);
        c.setRegionId(regionId);
        c.setSubsystemCode(subsystemCode);
        return c;
    }

    @Test
    @SuppressWarnings("unchecked")
    void effectiveConfigMergesGlobalProjectAndRegionSystemInOrder() {
        ConfigMapper mapper = mock(ConfigMapper.class);
        JdbcTemplate db = mock(JdbcTemplate.class);
        ConfigService service = new ConfigService(mapper);
        ReflectionTestUtils.setField(service, "db", db);

        SysConfigItem gName = item("cfg-1", "sys.name", "全局平台", "GLOBAL", null, null, null);
        SysConfigItem gTimeout = item("cfg-2", "session.timeout", "120", "GLOBAL", null, null, null);
        SysConfigItem pName = item("ov-1", "sys.name", "Project C 智慧仓", "PROJECT", "PROJECT_C", null, null);
        SysConfigItem rsTimeout = item("ov-2", "session.timeout", "60", "REGION_SYSTEM", "PROJECT_C", "SITE_C1", "WMS");

        when(db.query(contains("scope_kind IN ('GLOBAL','LEGACY')"), any(RowMapper.class)))
                .thenReturn(List.of(gName, gTimeout));
        when(db.query(contains("scope_kind=? AND project_id=? ORDER"), any(RowMapper.class), eq("PROJECT"), eq("PROJECT_C")))
                .thenReturn(List.of(pName));
        when(db.query(contains("region_id=? AND subsystem_code=?"), any(RowMapper.class),
                eq("REGION_SYSTEM"), eq("PROJECT_C"), eq("SITE_C1"), eq("WMS")))
                .thenReturn(List.of(rsTimeout));

        Map<String, Object> bundle = service.effectiveBundle("PROJECT_C", "SITE_C1", "WMS");
        Map<String, String> values = (Map<String, String>) bundle.get("values");
        assertThat(values.get("sys.name")).isEqualTo("Project C 智慧仓");
        assertThat(values.get("session.timeout")).isEqualTo("60");
        assertThat(bundle.get("count")).isEqualTo(2);
    }

    @Test
    void securityPolicyExtractsOnlySecurityAndSessionKeys() {
        ConfigMapper mapper = mock(ConfigMapper.class);
        ConfigService service = new ConfigService(mapper);
        when(mapper.selectAll()).thenReturn(List.of(
                item("cfg-1", "sys.name", "智慧仓储", "GLOBAL", null, null, null),
                item("cfg-2", "security.pwdMinLen", "8", "GLOBAL", null, null, null),
                item("cfg-3", "session.single", "true", "GLOBAL", null, null, null),
                item("cfg-4", "monitor.alertThreshold", "85", "GLOBAL", null, null, null)
        ));

        Map<String, String> policy = service.securityPolicy();
        assertThat(policy)
                .containsEntry("security.pwdMinLen", "8")
                .containsEntry("session.single", "true")
                .doesNotContainKeys("sys.name", "monitor.alertThreshold");
    }

    @Test
    void deleteConfigProtectsCoreBuiltInGlobalItems() {
        ConfigMapper mapper = mock(ConfigMapper.class);
        JdbcTemplate db = mock(JdbcTemplate.class);
        ConfigService service = new ConfigService(mapper);
        ReflectionTestUtils.setField(service, "db", db);

        when(db.queryForList(anyString(), eq("cfg-sec-pwd-min")))
                .thenReturn(List.of(Map.of("id", "cfg-sec-pwd-min", "config_key", "security.pwdMinLen", "scope_kind", "GLOBAL")));

        assertThatThrownBy(() -> service.deleteConfig("cfg-sec-pwd-min"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("内置核心全局配置不可删除");
    }

    @Test
    void sysRequestTimingFilterStampsHeadersAndCleansThreadLocal() throws Exception {
        RequestTimingFilter filter = new RequestTimingFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/sys/configs");
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicReference<Integer> inside = new AtomicReference<>();

        FilterChain chain = (request, response) -> {
            inside.set(RequestTimingFilter.currentDurationMs());
            response.getWriter().write("ok");
        };

        filter.doFilter(req, res, chain);
        assertThat(inside.get()).isNotNull().isGreaterThanOrEqualTo(0);
        assertThat(res.getHeader("X-Exec-Time-Ms")).isNotBlank();
        assertThat(res.getHeader("X-Server-Timestamp")).isNotBlank();
        assertThat(RequestTimingFilter.currentDurationMs()).isNull();
    }

    @Test
    void saveGroupIgnoresScopedOverridesWithoutDuplicateKeyException() {
        ConfigMapper mapper = mock(ConfigMapper.class);
        ConfigService service = new ConfigService(mapper);
        SysConfigItem globalPwd = item("cfg-pwdlen", "security.pwdMinLen", "8", "GLOBAL", null, null, null);
        globalPwd.setGroup("安全策略");
        globalPwd.setType("number");
        SysConfigItem projOverride = item("ov-1", "security.pwdMinLen", "10", "PROJECT", "PROJECT_C", null, null);
        projOverride.setGroup("安全策略");
        projOverride.setType("number");
        when(mapper.selectAll()).thenReturn(List.of(globalPwd, projOverride));
        when(mapper.updateValue(eq("security.pwdMinLen"), eq("10"), any())).thenReturn(1);

        var req = new com.bdemo.sys.config.dto.ConfigGroupRequest();
        var entry = new com.bdemo.sys.config.dto.ConfigGroupRequest.Entry();
        entry.setKey("security.pwdMinLen");
        entry.setValue("10");
        req.setEntries(List.of(entry));

        assertThat(service.saveGroup("安全策略", req)).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void effectiveEndpointAllowsValidServiceTokenAndRejectsMissingOrInvalidToken() {
        ConfigService configService = mock(ConfigService.class);
        com.bdemo.sys.log.LogService logService = mock(com.bdemo.sys.log.LogService.class);
        com.bdemo.sys.security.LoginUserLoader loader = mock(com.bdemo.sys.security.LoginUserLoader.class);
        String validToken = "svc-token-0123456789abcdef0123456789abcdef";
        com.bdemo.sys.security.SysSsoSessions ssoSessions = new com.bdemo.sys.security.SysSsoSessions(
                loader, "http://iam.local", validToken, true, "bindings.json");
        ConfigController controller = new ConfigController(configService, logService);
        ReflectionTestUtils.setField(controller, "ssoSessions", ssoSessions);

        when(configService.effectiveBundle("PROJECT_C", "SITE_C1", "SCS"))
                .thenReturn(Map.of("count", 1, "values", Map.of("scs.fence.warnBufferM", "18")));

        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        try {
            // 1. 缺会话且缺服务令牌 -> 401
            assertThatThrownBy(() -> controller.effective("PROJECT_C", "SITE_C1", "SCS", null))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("需要有效会话或内部服务令牌");

            // 2. 错误服务令牌 -> 403 FORBIDDEN
            assertThatThrownBy(() -> controller.effective("PROJECT_C", "SITE_C1", "SCS", "wrong-token"))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .hasMessageContaining("403");

            // 3. 合法服务令牌 -> 放行并返回 PROJECT_C 生效配置
            var resp = controller.effective("PROJECT_C", "SITE_C1", "SCS", validToken);
            assertThat(resp.getCode()).isEqualTo(0);
            Map<String, String> values = (Map<String, String>) resp.getData().get("values");
            assertThat(values).containsEntry("scs.fence.warnBufferM", "18");
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}
