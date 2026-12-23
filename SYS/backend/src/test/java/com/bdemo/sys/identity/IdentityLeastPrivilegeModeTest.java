package com.bdemo.sys.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.bdemo.sys.identity.mapper.IamIdentityMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** 验证整合库最小权限模式下（SYS_IAM_DIRECT_SCHEMA_ACCESS=false）SYS 绝不发起跨 schema 访问 iam.* 的 SQL。 */
class IdentityLeastPrivilegeModeTest {

    @Test
    void disabledDirectSchemaAccessNeverQueriesIamTables() {
        IamIdentityMapper mapper = mock(IamIdentityMapper.class);
        IdentityService svc = new IdentityService(mapper);
        ReflectionTestUtils.setField(svc, "iamDirectSchemaAccess", false);

        assertNull(svc.load("u-123"));
        assertTrue(svc.loadRoles("u-123").isEmpty());
        verifyNoInteractions(mapper);
    }

    @Test
    void enabledDefaultKeepsLegacyBehavior() {
        IamIdentityMapper mapper = mock(IamIdentityMapper.class);
        when(mapper.selectUser("u-1")).thenReturn(java.util.Map.of("id", "u-1", "username", "bob", "displayName", "Bob", "status", "active"));
        when(mapper.selectRoles("u-1")).thenReturn(List.of(java.util.Map.of("code", "viewer")));
        when(mapper.selectPermissionCodes("u-1")).thenReturn(List.of("sys:config:list:view"));
        IdentityService svc = new IdentityService(mapper);
        ReflectionTestUtils.setField(svc, "iamDirectSchemaAccess", true);

        assertNotNull(svc.load("u-1"));
        assertEquals("bob", svc.load("u-1").getUsername());
        verify(mapper, times(2)).selectUser("u-1");
    }
}
