package com.bdemo.iam.scope;

import com.bdemo.iam.common.R;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/**
 * 动态项目一键新增与跨项目接入就绪度自检控制器。
 */
@RestController
@RequestMapping("/management/projects")
@ConditionalOnProperty(name = "iam.scope-v2.enabled", havingValue = "true")
public class ProjectOnboardingController {

  private final ProjectOnboardingService onboarding;

  public ProjectOnboardingController(ProjectOnboardingService onboarding) {
    this.onboarding = onboarding;
  }

  @PostMapping("/onboard")
  public R<Map<String, Object>> onboard(@RequestBody ProjectOnboardingService.OnboardRequest req) {
    return R.ok(onboarding.onboard(req));
  }

  @GetMapping("/{projectId}/readiness")
  public R<Map<String, Object>> readiness(@PathVariable String projectId) {
    return R.ok(onboarding.readiness(projectId));
  }
}
