package com.bproject.safety.controller;

import static org.hamcrest.Matchers.hasItems;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 本地开发（dev）profile：不启用认证，/auth/me 返回带全部 SCS 权限的本地开发用户，
 * 业务接口匿名可调用。server profile 的 IAM 鉴权不受影响（见 SecurityRoleHardeningIntegrationTest）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@DisplayName("本地开发 profile 无认证直通")
class DevLocalAuthIntegrationTest {
    @Autowired
    MockMvc mockMvc;

    @Test
    @DisplayName("dev profile 匿名 /auth/me 返回本地开发用户和全部页面权限")
    void localDevUserHasFullPermissionsWithoutLogin() throws Exception {
        mockMvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("USR-001"))
                .andExpect(jsonPath("$.name").value("李娜"))
                .andExpect(jsonPath("$.permissions", hasItems(
                        "safety:home:map:view",
                        "safety:module:alert:view",
                        "safety:module:rule:edit",
                        "safety:module:ops:view",
                        "safety:module:ops:execute",
                        "safety:module:ops:export",
                        "safety:screen:view",
                        "safety:mobile:view")))
                .andExpect(jsonPath("$.readOnly").value(false));
    }

    @Test
    @DisplayName("dev profile 业务接口无需凭据即可访问")
    void localDevBusinessApisOpenWithoutCredentials() throws Exception {
        mockMvc.perform(get("/api/v1/fences")).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/overview/summary")).andExpect(status().isOk());
    }
}
