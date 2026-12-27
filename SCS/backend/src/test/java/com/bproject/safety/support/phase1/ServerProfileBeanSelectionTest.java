package com.bproject.safety.support.phase1;

import com.bproject.safety.module.ai.repository.AiEventRepository;
import com.bproject.safety.module.ai.repository.AiModelRepository;
import com.bproject.safety.module.ai.repository.InMemoryAiEventRepository;
import com.bproject.safety.module.ai.repository.InMemoryAiModelRepository;
import com.bproject.safety.module.ai.repository.JdbcAiModelRepository;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.collision.repository.JdbcCollisionRepository;
import com.bproject.safety.module.fence.repository.FenceRepository;
import com.bproject.safety.module.fence.repository.InMemoryFenceRepository;
import com.bproject.safety.module.fence.repository.JdbcFenceRepository;
import com.bproject.safety.module.ops.repository.EdgeEventQueueRepository;
import com.bproject.safety.module.ops.repository.EdgeNodeRepository;
import com.bproject.safety.module.ops.repository.InMemoryEdgeEventQueueRepository;
import com.bproject.safety.module.ops.repository.InMemoryEdgeNodeRepository;
import com.bproject.safety.module.ops.repository.InMemoryOpsEventLogRepository;
import com.bproject.safety.module.ops.repository.JdbcEdgeEventQueueRepository;
import com.bproject.safety.module.ops.repository.JdbcEdgeNodeRepository;
import com.bproject.safety.module.ops.repository.JdbcOpsEventLogRepository;
import com.bproject.safety.module.ops.repository.OpsEventLogRepository;
import com.bproject.safety.module.personnel.repository.InMemoryPersonnelRepository;
import com.bproject.safety.module.personnel.repository.JdbcPersonnelRepository;
import com.bproject.safety.module.personnel.repository.PersonnelRepository;
import com.bproject.safety.module.rule.repository.InMemoryRuleRepository;
import com.bproject.safety.module.rule.repository.JdbcRuleRepository;
import com.bproject.safety.module.rule.repository.RuleRepository;
import com.bproject.safety.support.masterdata.DemoDeviceMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData;
import java.time.Clock;
import com.bproject.safety.module.alert.repository.JdbcAlertRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DisplayName("Phase 2: server profile 下 10 个 JDBC Bean 选择性装配测试")
class ServerProfileBeanSelectionTest {

    @Configuration(proxyBeanMethods = false)
    static class MockJdbcConfig {
        @Bean
        NamedParameterJdbcTemplate namedParameterJdbcTemplate() {
            return new NamedParameterJdbcTemplate(mock(org.springframework.jdbc.core.JdbcTemplate.class));
        }

        @Bean
        Clock testClock() {
            return Clock.systemDefaultZone();
        }

        @Bean
        DemoMasterData demoMasterData() {
            return new DemoMasterData();
        }

        @Bean
        DemoDeviceMasterData demoDeviceMasterData(DemoMasterData masterData) {
            return new DemoDeviceMasterData(masterData);
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        org.springframework.transaction.PlatformTransactionManager platformTransactionManager() {
            return mock(org.springframework.transaction.PlatformTransactionManager.class);
        }
    }

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(
                    MockJdbcConfig.class,
                    // 10 个目标 JDBC 仓储
                    JdbcCollisionRepository.class,
                    JdbcEdgeNodeRepository.class,
                    JdbcAlertRepository.class,
                    com.bproject.safety.module.ai.repository.JdbcAiEventRepository.class,
                    JdbcAiModelRepository.class,
                    JdbcFenceRepository.class,
                    JdbcPersonnelRepository.class,
                    JdbcRuleRepository.class,
                    JdbcEdgeEventQueueRepository.class,
                    JdbcOpsEventLogRepository.class,
                    // 10 个 InMemory 仓储
                    InMemoryCollisionRepository.class,
                    InMemoryEdgeNodeRepository.class,
                    InMemoryAlertRepository.class,
                    InMemoryAiEventRepository.class,
                    InMemoryAiModelRepository.class,
                    InMemoryFenceRepository.class,
                    InMemoryPersonnelRepository.class,
                    InMemoryRuleRepository.class,
                    InMemoryEdgeEventQueueRepository.class,
                    InMemoryOpsEventLogRepository.class,
                    // 业务发号器
                    com.bproject.safety.support.number.JdbcBusinessNumberStore.class,
                    com.bproject.safety.support.number.JdbcAlertNumberGenerator.class,
                    com.bproject.safety.support.demo.DemoAlertNumberGenerator.class,
                    com.bproject.safety.support.number.JdbcAiEventNumberGenerator.class,
                    com.bproject.safety.support.demo.DemoAiEventNumberGenerator.class,
                    // P1-02 现场照片存储（server: JdbcAlertPhotoStore vs !server: AlertPhotoStore）
                    com.bproject.safety.module.alert.service.AlertPhotoStore.class,
                    com.bproject.safety.module.alert.service.JdbcAlertPhotoStore.class
            );

    @Test
    @DisplayName("server profile：严格激活 10 个 JDBC Repository（Step 6/7 后队列、运维日志与 AI 模型全部落库）")
    void testServerProfileBeanSelection() {
        contextRunner
                .withPropertyValues("spring.profiles.active=server")
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    // 1. CollisionRepository -> JdbcCollisionRepository
                    assertThat(context).hasSingleBean(CollisionRepository.class);
                    assertThat(context.getBean(CollisionRepository.class))
                            .isInstanceOf(JdbcCollisionRepository.class);
                    assertThat(context).doesNotHaveBean(InMemoryCollisionRepository.class);

                    // 2. EdgeNodeRepository -> JdbcEdgeNodeRepository
                    assertThat(context).hasSingleBean(EdgeNodeRepository.class);
                    assertThat(context.getBean(EdgeNodeRepository.class))
                            .isInstanceOf(JdbcEdgeNodeRepository.class);
                    assertThat(context).doesNotHaveBean(InMemoryEdgeNodeRepository.class);

                    // 3. AlertRepository -> JdbcAlertRepository
                    assertThat(context).hasSingleBean(AlertRepository.class);
                    assertThat(context.getBean(AlertRepository.class))
                            .isInstanceOf(JdbcAlertRepository.class);
                    assertThat(context).doesNotHaveBean(InMemoryAlertRepository.class);

                    // 4. AiEventRepository -> JdbcAiEventRepository
                    assertThat(context).hasSingleBean(AiEventRepository.class);
                    assertThat(context.getBean(AiEventRepository.class))
                            .isInstanceOf(com.bproject.safety.module.ai.repository.JdbcAiEventRepository.class);
                    assertThat(context).doesNotHaveBean(InMemoryAiEventRepository.class);

                    // 5. FenceRepository -> JdbcFenceRepository
                    assertThat(context).hasSingleBean(FenceRepository.class);
                    assertThat(context.getBean(FenceRepository.class)).isInstanceOf(JdbcFenceRepository.class);
                    assertThat(context).doesNotHaveBean(InMemoryFenceRepository.class);

                    // 6. PersonnelRepository -> JdbcPersonnelRepository
                    assertThat(context).hasSingleBean(PersonnelRepository.class);
                    assertThat(context.getBean(PersonnelRepository.class)).isInstanceOf(JdbcPersonnelRepository.class);
                    assertThat(context).doesNotHaveBean(InMemoryPersonnelRepository.class);

                    // 7. RuleRepository -> JdbcRuleRepository
                    assertThat(context).hasSingleBean(RuleRepository.class);
                    assertThat(context.getBean(RuleRepository.class)).isInstanceOf(JdbcRuleRepository.class);
                    assertThat(context).doesNotHaveBean(InMemoryRuleRepository.class);

                    // 8. Step 6 新增：边缘队列与运维日志在 server profile 下同样由 JDBC 接管
                    assertThat(context).hasSingleBean(EdgeEventQueueRepository.class);
                    assertThat(context.getBean(EdgeEventQueueRepository.class))
                            .isInstanceOf(JdbcEdgeEventQueueRepository.class);
                    assertThat(context).doesNotHaveBean(InMemoryEdgeEventQueueRepository.class);

                    assertThat(context).hasSingleBean(OpsEventLogRepository.class);
                    assertThat(context.getBean(OpsEventLogRepository.class))
                            .isInstanceOf(JdbcOpsEventLogRepository.class);
                    assertThat(context).doesNotHaveBean(InMemoryOpsEventLogRepository.class);

                    // 8.5 Step 7 新增：AI 模型配置在 server profile 下由 JDBC 接管
                    assertThat(context).hasSingleBean(AiModelRepository.class);
                    assertThat(context.getBean(AiModelRepository.class))
                            .isInstanceOf(JdbcAiModelRepository.class);
                    assertThat(context).doesNotHaveBean(InMemoryAiModelRepository.class);

                    // 9. AlertNumberGenerator -> JdbcAlertNumberGenerator
                    assertThat(context).hasSingleBean(com.bproject.safety.module.alert.service.AlertNumberGenerator.class);
                    assertThat(context.getBean(com.bproject.safety.module.alert.service.AlertNumberGenerator.class))
                            .isInstanceOf(com.bproject.safety.support.number.JdbcAlertNumberGenerator.class);
                    assertThat(context).doesNotHaveBean(com.bproject.safety.support.demo.DemoAlertNumberGenerator.class);

                    // 10. AiEventNumberGenerator -> JdbcAiEventNumberGenerator
                    assertThat(context).hasSingleBean(com.bproject.safety.module.ai.service.AiEventNumberGenerator.class);
                    assertThat(context.getBean(com.bproject.safety.module.ai.service.AiEventNumberGenerator.class))
                            .isInstanceOf(com.bproject.safety.support.number.JdbcAiEventNumberGenerator.class);
                    assertThat(context).doesNotHaveBean(com.bproject.safety.support.demo.DemoAiEventNumberGenerator.class);

                    // 11. P1-02 AlertPhotoStore -> JdbcAlertPhotoStore（不写容器只读根盘 ./data/alert-photos）
                    assertThat(context).hasSingleBean(com.bproject.safety.module.alert.service.AlertPhotoStore.class);
                    assertThat(context.getBean(com.bproject.safety.module.alert.service.AlertPhotoStore.class))
                            .isInstanceOf(com.bproject.safety.module.alert.service.JdbcAlertPhotoStore.class);
                });
    }

    @Test
    @DisplayName("default / test profile（非 server）：全部 9 个业务 Repository 均使用 InMemory，且使用 Demo 发号器")
    void testDefaultProfileBeanSelection() {
        contextRunner
                .withPropertyValues("spring.profiles.active=test")
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertThat(context).hasSingleBean(CollisionRepository.class);
                    assertThat(context.getBean(CollisionRepository.class))
                            .isInstanceOf(InMemoryCollisionRepository.class);
                    assertThat(context).doesNotHaveBean(JdbcCollisionRepository.class);

                    assertThat(context).hasSingleBean(EdgeNodeRepository.class);
                    assertThat(context.getBean(EdgeNodeRepository.class))
                            .isInstanceOf(InMemoryEdgeNodeRepository.class);
                    assertThat(context).doesNotHaveBean(JdbcEdgeNodeRepository.class);

                    assertThat(context).hasSingleBean(AlertRepository.class);
                    assertThat(context.getBean(AlertRepository.class))
                            .isInstanceOf(InMemoryAlertRepository.class);
                    assertThat(context).doesNotHaveBean(JdbcAlertRepository.class);

                    assertThat(context).hasSingleBean(AiEventRepository.class);
                    assertThat(context.getBean(AiEventRepository.class))
                            .isInstanceOf(InMemoryAiEventRepository.class);
                    assertThat(context).doesNotHaveBean(com.bproject.safety.module.ai.repository.JdbcAiEventRepository.class);

                    assertThat(context).hasSingleBean(FenceRepository.class);
                    assertThat(context.getBean(FenceRepository.class))
                            .isInstanceOf(InMemoryFenceRepository.class);
                    assertThat(context).doesNotHaveBean(JdbcFenceRepository.class);

                    assertThat(context).hasSingleBean(PersonnelRepository.class);
                    assertThat(context.getBean(PersonnelRepository.class))
                            .isInstanceOf(InMemoryPersonnelRepository.class);
                    assertThat(context).doesNotHaveBean(JdbcPersonnelRepository.class);

                    assertThat(context).hasSingleBean(RuleRepository.class);
                    assertThat(context.getBean(RuleRepository.class))
                            .isInstanceOf(InMemoryRuleRepository.class);
                    assertThat(context).doesNotHaveBean(JdbcRuleRepository.class);

                    assertThat(context).hasSingleBean(EdgeEventQueueRepository.class);
                    assertThat(context.getBean(EdgeEventQueueRepository.class))
                            .isInstanceOf(InMemoryEdgeEventQueueRepository.class);
                    assertThat(context).doesNotHaveBean(JdbcEdgeEventQueueRepository.class);

                    assertThat(context).hasSingleBean(OpsEventLogRepository.class);
                    assertThat(context.getBean(OpsEventLogRepository.class))
                            .isInstanceOf(InMemoryOpsEventLogRepository.class);
                    assertThat(context).doesNotHaveBean(JdbcOpsEventLogRepository.class);

                    assertThat(context).hasSingleBean(AiModelRepository.class);
                    assertThat(context.getBean(AiModelRepository.class))
                            .isInstanceOf(InMemoryAiModelRepository.class);
                    assertThat(context).doesNotHaveBean(JdbcAiModelRepository.class);

                    assertThat(context).hasSingleBean(com.bproject.safety.module.alert.service.AlertNumberGenerator.class);
                    assertThat(context.getBean(com.bproject.safety.module.alert.service.AlertNumberGenerator.class))
                            .isInstanceOf(com.bproject.safety.support.demo.DemoAlertNumberGenerator.class);
                    assertThat(context).doesNotHaveBean(com.bproject.safety.support.number.JdbcAlertNumberGenerator.class);

                    assertThat(context).hasSingleBean(com.bproject.safety.module.ai.service.AiEventNumberGenerator.class);
                    assertThat(context.getBean(com.bproject.safety.module.ai.service.AiEventNumberGenerator.class))
                            .isInstanceOf(com.bproject.safety.support.demo.DemoAiEventNumberGenerator.class);
                    assertThat(context).doesNotHaveBean(com.bproject.safety.support.number.JdbcAiEventNumberGenerator.class);
                });
    }
}
