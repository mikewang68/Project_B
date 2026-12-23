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
    assertTrue(sql.contains("s.project_id = 'PROJECT_C'"));
    assertTrue(sql.contains("O''Reilly"), "single quote must be escaped");
    assertFalse(sql.contains("ON CONFLICT"), "openGauss does not support ON CONFLICT");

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

  @Test
  void regionSiteLookupNeverFallsBackToDuplicateSiteCodeWhenDefaultSiteIdExists() {
    String sql = ProjectOnboardingService.buildCommonMasterDataSyncSql(
        "PROJECT_C", "项目C",
        List.of(new ProjectOnboardingService.RegionSpec("R1", "区域1", "BUSINESS")));

    // 必须优先锁定确定性 site_id；仅在默认 site_id 不存在时才允许按同项目 site_code 回退匹配，避免多行 OR 误匹配
    assertTrue(sql.contains("s.site_id = 'SITE_R1'"));
    assertTrue(sql.contains("NOT EXISTS (SELECT 1 FROM common.site x WHERE x.site_id = 'SITE_R1') AND s.site_code = 'R1'"));
    assertTrue(sql.contains("WHERE r.project_id = 'PROJECT_C' AND r.region_id = 'R1'"));
    assertTrue(sql.contains("SELECT 'PROJECT_C', 'R1', s.site_id, '区域1', TRUE"));
  }
}
