package com.bdemo.iam.provisioning;

import static org.junit.jupiter.api.Assertions.*;

import com.bproject.iam.context.ScopeTriple;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 锁定 PSMS 本地角色上限的有限边界与跨区锚定一致性：
 * 派单/建单类接口在 PSMS 内要求本地角色属于 admin/super_admin/scheduler/dispatcher，
 * 因此新增受控 roleCode 配置时必须严格限制取值且禁止自动授予 admin/super_admin。
 */
class NativeOnboardingPsmsRoleTest {
  private static final ObjectMapper JSON = new ObjectMapper();

  private JsonNode policy(String levelRole) {
    String rolePart = levelRole == null ? "" : ",\"roleCode\":\"" + levelRole + "\"";
    return JSON.createObjectNode()
        .put("projectId", "PROJECT_TEST").put("regionId", "REGION_TEST")
        .put("subsystemCode", "PSMS").put("registry", "/tmp/reg.json")
        .put("roleCode", levelRole == null ? "" : levelRole);
  }

  @Test
  void defaultRoleRemainsOperatorAndL2StaysViewer() {
    assertEquals("operator", NativeOnboardingWorker.psmsNativeRole("L4_OPERATOR", JSON.createObjectNode()));
    assertEquals("operator", NativeOnboardingWorker.psmsNativeRole("L3_SUBSYSTEM", null));
    assertEquals("viewer", NativeOnboardingWorker.psmsNativeRole("L2_PROJECT", policy("dispatcher")));
  }

  @Test
  void dispatcherAllowedForL3ButNotL4AndAdminNeverAutoGranted() {
    assertEquals("dispatcher", NativeOnboardingWorker.psmsNativeRole("L3_SUBSYSTEM", policy("dispatcher")));
    assertEquals("scheduler", NativeOnboardingWorker.psmsNativeRole("L4_OPERATOR", policy("scheduler")));
    for (String bad : new String[] {"admin", "super_admin", "operator; DROP TABLE users", "viewer"}) {
      assertThrows(IllegalStateException.class,
          () -> NativeOnboardingWorker.psmsNativeRole("L3_SUBSYSTEM", policy(bad)), bad);
    }
    assertThrows(IllegalStateException.class,
        () -> NativeOnboardingWorker.psmsNativeRole("L4_OPERATOR", policy("dispatcher")));
  }

  @Test
  void projectPlanRequiresConsistentRoleCodeAcrossMergedRegionsWhenSpecified() throws Exception {
    String base = "{\"projectId\":\"P1\",\"regionId\":\"%s\",\"subsystemCode\":\"PSMS\",\"workAreas\":[\"AREA-A\"],\"registry\":\"/tmp/r.json\"%s}";
    var p1 = JSON.readTree(String.format(base, "R1", ",\"roleCode\":\"dispatcher\""));
    var p2 = JSON.readTree(String.format(base, "R2", ""));
    // Missing roleCode in p2 mismatches explicit p1 roleCode -> fail closed rather than guessing.
    assertThrows(IllegalStateException.class, () -> NativeProjectPlan.create(
        List.of(new ScopeTriple("P1", "R1", "PSMS"), new ScopeTriple("P1", "R2", "PSMS")),
        JSON.createArrayNode().add(p1).add(p2), "PSMS"));
  }

  @Test
  void projectPlanAcceptsConsistentExplicitRoleCodeAndBindsItInAnchor() throws Exception {
    String base = "{\"projectId\":\"P1\",\"regionId\":\"%s\",\"subsystemCode\":\"PSMS\",\"workAreas\":[\"AREA-A\"],\"registry\":\"/tmp/r.json\",\"roleCode\":\"dispatcher\"}";
    var p1 = JSON.readTree(String.format(base, "R1"));
    var p2 = JSON.readTree(String.format(base, "R2"));
    var plan = NativeProjectPlan.create(
        List.of(new ScopeTriple("P1", "R1", "PSMS"), new ScopeTriple("P1", "R2", "PSMS")),
        JSON.createArrayNode().add(p1).add(p2), "PSMS");
    assertEquals("dispatcher", plan.merged().path("roleCode").asText());
    assertEquals(2, plan.mappings().size());
  }
}
