package com.bdemo.iam.scope;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 锁定生成的 common.project / site / region 同步 SQL 与实盘整合库 DDL 严格对齐：
 * common.project(project_id, project_name, enabled)
 * common.site(site_id, project_id, site_code, site_name, enabled)
 * common.region(project_id, region_id, site_id, region_name, enabled)
 */
class ProjectOnboardingCommonSqlTest {

  @Test
  void generatedSqlUsesRealIntegratedColumnsAndNeverLegacyColumns() {
    String sql = ProjectOnboardingService.buildCommonMasterDataSyncSql(
        "PROJECT_C", "项目C（O'Reilly）",
        List.of(new ProjectOnboardingService.RegionSpec("C_AREA_1", "一作业区", "BUSINESS"),
                new ProjectOnboardingService.RegionSpec("C_AREA_2", "二作业区", "BUSINESS")));

    assertTrue(sql.contains("INSERT INTO common.project(project_id, project_name, enabled)"));
    assertTrue(sql.contains("INSERT INTO common.site(site_id, project_id, site_code, site_name, enabled)"));
    assertTrue(sql.contains("INSERT INTO common.region(project_id, region_id, site_id, region_name, enabled)"));
    assertTrue(sql.contains("FROM common.site s WHERE s.project_id = 'PROJECT_C'"));
    assertTrue(sql.contains("O''Reilly"), "single quote must be escaped");

    assertFalse(sql.contains("region_type"), "common.region has no region_type column");
    assertFalse(sql.contains(", status)"), "common.region uses enabled, not status");
  }

  @Test
  void siteIdsAreBoundedAndDeterministic() {
    assertEquals("SITE_C_AREA_1", ProjectOnboardingService.defaultSiteId("C_AREA_1"));
    String longRid = "R".repeat(90);
    String sid = ProjectOnboardingService.defaultSiteId(longRid);
    assertEquals(64, sid.length());
    assertEquals(sid, ProjectOnboardingService.defaultSiteId(longRid));
  }
}
