package com.bproject.safety.module.interlock;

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

/** 生产默认关闭模拟器时，六层联锁监视模拟端点拒绝执行。 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.demo.simulator-enabled=false",
        "app.security.enabled=false"
})
class SixLayerMonitorSimulatorDisabledTest {

    @Autowired private MockMvc mvc;

    @Test
    @DisplayName("simulator-enabled=false 时 simulate 返回 403 DEMO_FEATURE_DISABLED")
    void simulatorDisabledRejects() throws Exception {
        mvc.perform(post("/api/v1/interlock-nodes/simulate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scenario\":\"shielded\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("DEMO_FEATURE_DISABLED"));
    }
}
