-- ============================================================================
-- 整合库 common.project / common.site / common.region 三级幂等同步模板（交 DBA 执行）
-- 适用对象：整合库 bpoc_integrated_v10（2026-12-23 实盘核实列定义如下）
--   common.project(project_id PK, project_name NOT NULL, enabled BOOLEAN NOT NULL)
--   common.site(site_id PK, project_id NOT NULL FK->common.project(project_id),
--               site_code NOT NULL, site_name NOT NULL, enabled BOOLEAN NOT NULL,
--               UNIQUE(project_id, site_id), UNIQUE(project_id, site_code))
--   common.region(project_id, region_id, site_id NOT NULL, region_name NOT NULL, enabled BOOLEAN NOT NULL,
--                 PK(project_id, region_id), UNIQUE(project_id, site_id, region_id),
--                 FK(project_id, site_id) -> common.site(project_id, site_id))
--
-- 注意：
--   1) PSMS 在整合库中的 16 张业务表（plans/work_orders/tasks/equipment/exceptions/appointments/
--      audit_logs/config_versions/interlocks/interlock_requests/offline_packets/
--      psms_silo_flow_gates/psms_silo_operations/psms_wms_inbound_tasks 等）均有外键：
--        FOREIGN KEY (project_id, region_id) REFERENCES common.region(project_id, region_id) MATCH FULL
--      因此新项目区域写入业务库前，必须先同步 common.project -> common.site -> common.region 三级行！
--   2) 本脚本仅操作 common 主数据 schema（零业务数据复制），由数据库负责人（周绪敬）审核后执行。
--      执行确认 SQL 见文件末尾。
-- ============================================================================

BEGIN;

-- ---------- 示例：为新项目 PROJECT_C、区域 C_AREA_1 / C_AREA_2 做三级同步 ----------
-- DBA 复制本段替换 project_id / project_name / region_id / site_id / 名称即可批量生成

-- 1) 项目
INSERT INTO common.project(project_id, project_name, enabled)
SELECT 'PROJECT_C', '联测项目C', TRUE
WHERE NOT EXISTS (SELECT 1 FROM common.project WHERE project_id = 'PROJECT_C');

-- 2) 场站（site）
INSERT INTO common.site(site_id, project_id, site_code, site_name, enabled)
SELECT 'SITE_C_AREA_1', 'PROJECT_C', 'C_AREA_1', 'C项目一场站', TRUE
WHERE NOT EXISTS (SELECT 1 FROM common.site WHERE site_id = 'SITE_C_AREA_1');

INSERT INTO common.site(site_id, project_id, site_code, site_name, enabled)
SELECT 'SITE_C_AREA_2', 'PROJECT_C', 'C_AREA_2', 'C项目二场站', TRUE
WHERE NOT EXISTS (SELECT 1 FROM common.site WHERE site_id = 'SITE_C_AREA_2');

-- 3) 区域（region），site_id 从 common.site 实读以保证外键与三列 UNIQUE 约束一致
INSERT INTO common.region(project_id, region_id, site_id, region_name, enabled)
SELECT s.project_id, 'C_AREA_1', s.site_id, 'C项目一作业区', TRUE
FROM common.site s
WHERE s.project_id = 'PROJECT_C' AND s.site_id = 'SITE_C_AREA_1'
  AND NOT EXISTS (SELECT 1 FROM common.region r WHERE r.project_id = s.project_id AND r.region_id = 'C_AREA_1');

INSERT INTO common.region(project_id, region_id, site_id, region_name, enabled)
SELECT s.project_id, 'C_AREA_2', s.site_id, 'C项目二作业区', TRUE
FROM common.site s
WHERE s.project_id = 'PROJECT_C' AND s.site_id = 'SITE_C_AREA_2'
  AND NOT EXISTS (SELECT 1 FROM common.region r WHERE r.project_id = s.project_id AND r.region_id = 'C_AREA_2');

COMMIT;

-- 执行后核验（应返回项目行数与区域行数，PROJECT_C 为 2 个区域）
SELECT 'COMMON_SYNC_CHECK' AS check_name, p.project_id, p.enabled AS project_enabled,
       (SELECT count(*) FROM common.site s WHERE s.project_id = p.project_id) AS sites,
       (SELECT count(*) FROM common.region r WHERE r.project_id = p.project_id) AS regions
FROM common.project p
WHERE p.project_id = 'PROJECT_C';
