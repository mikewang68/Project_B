package com.bproject.safety.module.ops.service;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** P0-04：生产模式（simulator-enabled=false）下补传演示端点强制 403 且列表不暴露演示开关。 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.demo.simulator-enabled=false",
        "app.security.enabled=false"
})
@DisplayName("断网补传演示端点 DemoFeatureGuard 生产关闭保护")
class EdgeReconcileSimulatorDisabledTest {

    @Autowired private MockMvc mvc;

    @Test
    @DisplayName("simulator-enabled=false 时 POST /edge/reconcile/simulate 返回 403 DEMO_FEATURE_DISABLED，GET 声明 simulatorEnabled=false")
    void simulatorDisabledRejectsSimulateAndHidesFlag() throws Exception {
        mvc.perform(post("/api/v1/edge/reconcile/simulate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scene\":\"normal\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("DEMO_FEATURE_DISABLED"));

        mvc.perform(get("/api/v1/edge/reconcile/batches"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.simulatorEnabled").value(false));
    }
}
