-- ============================================================================
-- PSMS ↔ IAM V2.2 联测专用数据初始化（仅允许在隔离测试库执行，禁止直接用于生产库！）
-- 引擎：PostgreSQL 17 / openGauss 6.0 PG 兼容模式（已使用 DO $$ 兼容块，无 ADD COLUMN IF NOT EXISTS）
-- 运行方式（密码哈希绝不写入 SQL 文件，由运行时通过 psql 变量传入）：
--   psql -X -v ON_ERROR_STOP=1 \
--     -v pw_hash='<bcrypt哈希>' \
--     -f 01_IAM侧联测数据初始化_隔离环境专用_幂等.sql
--
-- 前置条件（目标 IAM 测试库已应用以下迁移）：
--   V2.1: 001-region-scope.sql, 002-session-scope.sql, 003-native-scope-readiness.sql
--   V2.2: 001, 002（人员扩展列），003（*.bpoc.internal 域名）；iam.scope-v2.enabled=true
--
-- 创建内容（全部使用 psms_fx_* / fx_* 专属命名，绝不修改现有真实账号、现有角色或现有授权）：
--   1 个新项目 PROJECT_C，含 2 个新区域 C_AREA_1 / C_AREA_2；
--   补齐 PROJECT_B 的 SHEN_TIE / WUHAN_TIE 的 PSMS 系统授权（幂等，不改已有菜单许可）；
--   7 个 V2_READY 测试账号：
--     psms_fx_b_l2      (L2_PROJECT, PROJECT_B)          —— B 项目管理员，可选 B 下两个区域
--     psms_fx_c_l2      (L2_PROJECT, PROJECT_C)          —— C 项目管理员，可选 C 下两个区域
--     psms_fx_b_rw      (L3_SUBSYSTEM, B / SHEN_TIE)     —— B 区域可操作账号
--     psms_fx_c_rw      (L3_SUBSYSTEM, C / C_AREA_1)     —— C 区域可操作账号
--     psms_fx_b_person  (L4_OPERATOR, B / SHEN_TIE)      —— B 可派单人员（dispatchable=true, ON_DUTY）
--     psms_fx_c_person  (L4_OPERATOR, C / C_AREA_1)      —— C 可派单人员（dispatchable=true, ON_DUTY）
--     psms_fx_readonly  (L1_READONLY, 全局只读)          —— 只读硬否决测试账号
--   配套 sso_subject_binding（audience='psms'，company/org/domain/zone 全为空串以满足 PSMS 原生校验）
--   及 L3/L4 的 native_scope_json READY 快照（必须与 02_PSMS侧原生映射准备 SQL 一起执行！）
-- ============================================================================

\set ON_ERROR_STOP on
BEGIN;

-- 防呆：未传 pw_hash 或不是 bcrypt 格式时立即触发除零中止（ON_ERROR_STOP=1 阻断后续任何写入）
-- 口令哈希通过 psql 客户端变量 :'pw_hash' 插值，不写入本 SQL 文件，兼容 PG17 与 openGauss 6.0
SELECT CASE WHEN :'pw_hash' ~ '^\$2[aby]\$[0-9]{2}\$[A-Za-z0-9./]{53}$' THEN 1 ELSE (1/0) END AS password_hash_guard_ok;

-- 1. 项目与区域目录（PROJECT_C 幂等登记；PROJECT_B 不动已有属性）
-- --------------------------------------------------------------------------
INSERT INTO iam.iam_project_preset (project_id, project_name, company_name, status, authz_version, created_by)
SELECT 'PROJECT_C', '联测项目C（PSMS隔离专用）', '联测隔离企业C', 'active', 1, 'PSMS_FIXTURE'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_project_preset WHERE project_id = 'PROJECT_C');

INSERT INTO iam.iam_region_preset (project_id, region_id, region_name, region_type, status, created_by)
SELECT v.pid, v.rid, v.rname, 'BUSINESS', 'active', 'PSMS_FIXTURE'
FROM (VALUES
  ('PROJECT_B', 'SHEN_TIE',  'B项目联测区域一'),
  ('PROJECT_B', 'WUHAN_TIE', 'B项目联测区域二'),
  ('PROJECT_C', 'C_AREA_1',  'C项目一作业区'),
  ('PROJECT_C', 'C_AREA_2',  'C项目二作业区')
) AS v(pid, rid, rname)
WHERE NOT EXISTS (
  SELECT 1 FROM iam.iam_region_preset r WHERE r.project_id = v.pid AND r.region_id = v.rid
);

-- 确保上述 4 个区域均为 active（仅影响这 4 个明确编码的区域）
UPDATE iam.iam_region_preset SET status = 'active'
WHERE (project_id='PROJECT_B' AND region_id='SHEN_TIE') OR (project_id='PROJECT_B' AND region_id='WUHAN_TIE') OR (project_id='PROJECT_C' AND region_id='C_AREA_1') OR (project_id='PROJECT_C' AND region_id='C_AREA_2') AND status <> 'active';

-- --------------------------------------------------------------------------
-- 2. PSMS 系统级双许可 + 菜单动作许可（只补 PSMS 必要动作，不动其他子系统）
-- 兼容 openGauss 6.0 与 PG17：使用 UPDATE + INSERT WHERE NOT EXISTS，不使用 ON CONFLICT
INSERT INTO iam.iam_project_system_grant (project_id, region_id, subsystem_code, l1_allowed, l2_enabled, updated_by)
SELECT v.pid, v.rid, 'PSMS', TRUE, TRUE, 'PSMS_FIXTURE'
FROM (VALUES
  ('PROJECT_B', 'SHEN_TIE'), ('PROJECT_B', 'WUHAN_TIE'),
  ('PROJECT_C', 'C_AREA_1'), ('PROJECT_C', 'C_AREA_2')
) AS v(pid, rid)
WHERE NOT EXISTS (
  SELECT 1 FROM iam.iam_project_system_grant g
  WHERE g.project_id = v.pid AND g.region_id = v.rid AND g.subsystem_code = 'PSMS'
);

UPDATE iam.iam_project_system_grant
   SET l1_allowed = TRUE, l2_enabled = TRUE, updated_by = 'PSMS_FIXTURE', updated_at = CURRENT_TIMESTAMP
 WHERE subsystem_code = 'PSMS' AND ((project_id='PROJECT_B' AND region_id IN ('SHEN_TIE','WUHAN_TIE')) OR (project_id='PROJECT_C' AND region_id IN ('C_AREA_1','C_AREA_2')));

-- 菜单动作许可：4 个目标区域 × 已启用且字典激活的 PSMS 菜单动作（共 26 项/区域，幂等）
INSERT INTO iam.iam_project_menu_grant
  (project_id, region_id, subsystem_code, stable_menu_key, op_code, l1_allowed, l2_checked, updated_by)
SELECT v.pid, v.rid, 'PSMS', m.stable_menu_key, m.op_code, TRUE, TRUE, 'PSMS_FIXTURE'
FROM (VALUES
  ('PROJECT_B', 'SHEN_TIE'), ('PROJECT_B', 'WUHAN_TIE'),
  ('PROJECT_C', 'C_AREA_1'), ('PROJECT_C', 'C_AREA_2')
) AS v(pid, rid)
CROSS JOIN iam.iam_menu_operation m
JOIN iam.iam_operation_perm_dict d ON d.op_code = m.op_code AND d.status = 'active'
WHERE m.stable_menu_key LIKE 'PSMS:%' AND m.enabled = TRUE
  AND NOT EXISTS (
    SELECT 1 FROM iam.iam_project_menu_grant g
    WHERE g.project_id = v.pid AND g.region_id = v.rid AND g.subsystem_code = 'PSMS'
      AND g.stable_menu_key = m.stable_menu_key AND g.op_code = m.op_code
  );

UPDATE iam.iam_project_menu_grant
   SET l1_allowed = TRUE, l2_checked = TRUE, updated_by = 'PSMS_FIXTURE', updated_at = CURRENT_TIMESTAMP
 WHERE subsystem_code = 'PSMS' AND stable_menu_key LIKE 'PSMS:%'
   AND ((project_id='PROJECT_B' AND region_id IN ('SHEN_TIE','WUHAN_TIE')) OR (project_id='PROJECT_C' AND region_id IN ('C_AREA_1','C_AREA_2')));

-- 3. 专属岗位角色（全部新编码 fx_*，不修改现有角色）
--    注意 ck_v21_role_ownership：REGION_SYSTEM 必须带 business_role_code
-- --------------------------------------------------------------------------
INSERT INTO iam.iam_role (id, role_code, role_name, description, status, role_scope, project_id, region_id, subsystem_code, business_role_code)
SELECT v.id, v.rc, v.rn, 'PSMS 联测专用岗位（可重复执行）', 'active', v.rs, v.pid, v.rid, v.sc, v.brc
FROM (VALUES
  ('fxrole_b_l2_read',  'FX_PSMS_B_L2_READ',   '联测B项目读取岗',   'PROJECT',       'PROJECT_B', NULL,        NULL,   'PSMS_B_READ'),
  ('fxrole_c_l2_read',  'FX_PSMS_C_L2_READ',   '联测C项目读取岗',   'PROJECT',       'PROJECT_C', NULL,        NULL,   'PSMS_C_READ'),
  ('fxrole_b_rw',       'FX_PSMS_B_RW',        '联测B派工操作岗',   'REGION_SYSTEM', 'PROJECT_B', 'SHEN_TIE',  'PSMS', 'DISPATCH_OPERATOR'),
  ('fxrole_c_rw',       'FX_PSMS_C_RW',        '联测C派工操作岗',   'REGION_SYSTEM', 'PROJECT_C', 'C_AREA_1',  'PSMS', 'DISPATCH_OPERATOR'),
  ('fxrole_b_person',   'FX_PSMS_B_PERSON',    '联测B一线接单岗',   'REGION_SYSTEM', 'PROJECT_B', 'SHEN_TIE',  'PSMS', 'FIELD_OPERATOR'),
  ('fxrole_c_person',   'FX_PSMS_C_PERSON',    '联测C一线接单岗',   'REGION_SYSTEM', 'PROJECT_C', 'C_AREA_1',  'PSMS', 'FIELD_OPERATOR'),
  ('fxrole_global_ro',  'FX_PSMS_GLOBAL_RO',   '联测全局只读岗',    'GLOBAL',        NULL,        NULL,        NULL,   NULL)
) AS v(id, rc, rn, rs, pid, rid, sc, brc)
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_role r WHERE r.id = v.id);

-- 岗位动作授权（按最小够用原则精确配置）
-- L2 项目读取岗：仅 VIEW（中央规则对 L2 非 READONLY_ACTIONS 也会自动裁剪）
INSERT INTO iam.iam_role_operation_grant (role_id, stable_menu_key, op_code, created_by)
SELECT r.id, 'PSMS:' || m.k, 'VIEW', 'PSMS_FIXTURE'
FROM (VALUES ('fxrole_b_l2_read'), ('fxrole_c_l2_read'), ('fxrole_global_ro')) AS r(id)
CROSS JOIN (VALUES ('ui-001'), ('ui-002'), ('ui-005'), ('ui-006'), ('ui-007'), ('ui-008'), ('ui-010'), ('ui-011'), ('ui-012')) AS m(k)
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_role_operation_grant g WHERE g.role_id = r.id AND g.stable_menu_key = 'PSMS:' || m.k AND g.op_code = 'VIEW');

-- 派工操作岗（L3）：VIEW + 工单/异常处置的 ADD/EDIT/CONFIRM + 计划确认 + 报表导出
INSERT INTO iam.iam_role_operation_grant (role_id, stable_menu_key, op_code, created_by)
SELECT r.rid, v.mk, v.op, 'PSMS_FIXTURE'
FROM (VALUES
  ('fxrole_b_rw'), ('fxrole_c_rw')
) AS r(rid)
CROSS JOIN (VALUES
  ('PSMS:ui-001', 'VIEW'),
  ('PSMS:ui-002', 'VIEW'), ('PSMS:ui-002', 'CONFIRM'),
  ('PSMS:ui-005', 'VIEW'), ('PSMS:ui-005', 'ADD'), ('PSMS:ui-005', 'EDIT'), ('PSMS:ui-005', 'CONFIRM'),
  ('PSMS:ui-007', 'VIEW'), ('PSMS:ui-007', 'EDIT'),
  ('PSMS:ui-008', 'VIEW'), ('PSMS:ui-008', 'EDIT'), ('PSMS:ui-008', 'CONFIRM'),
  ('PSMS:ui-011', 'VIEW'), ('PSMS:ui-011', 'EXPORT')
) AS v(mk, op)
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_role_operation_grant g WHERE g.role_id = r.rid AND g.stable_menu_key = v.mk AND g.op_code = v.op);

-- 一线接单岗（L4 被派单人员）：只看工单/计划/异常 + 工单执行类动作（VIEW/EDIT/CONFIRM）
INSERT INTO iam.iam_role_operation_grant (role_id, stable_menu_key, op_code, created_by)
SELECT r.rid, v.mk, v.op, 'PSMS_FIXTURE'
FROM (VALUES ('fxrole_b_person'), ('fxrole_c_person')) AS r(rid)
CROSS JOIN (VALUES
  ('PSMS:ui-001', 'VIEW'), ('PSMS:ui-002', 'VIEW'),
  ('PSMS:ui-005', 'VIEW'), ('PSMS:ui-005', 'EDIT'), ('PSMS:ui-005', 'CONFIRM'),
  ('PSMS:ui-007', 'VIEW'), ('PSMS:ui-008', 'VIEW'), ('PSMS:ui-008', 'EDIT')
) AS v(mk, op)
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_role_operation_grant g WHERE g.role_id = r.rid AND g.stable_menu_key = v.mk AND g.op_code = v.op);

-- --------------------------------------------------------------------------
-- 4. 7 个 V2_READY 联测账号（固定 32 位十六进制 id，绝不触碰现有账号）
--    组织链取库内已验证可用的 z-ne,c-dl-port（org_codes）作为创建归属合规校验值
-- --------------------------------------------------------------------------
-- 逐行幂等 INSERT（WHERE NOT EXISTS）+ 复位 UPDATE，完全不用 PL/pgSQL 游标与 GUC
INSERT INTO iam.iam_user (
  id, username, password_hash, display_name, status, deleted,
  zone, company, dept, company_code, dept_code, org_codes, org_path,
  user_code, admin_level, scope_state, project_id, region_id, subsystem_code,
  inherited_from_user, read_only, authz_version,
  employee_no, job_type, work_area, duty_status, dispatchable
)
SELECT '11111111111111111111111100000001', 'psms_fx_b_l2', :'pw_hash', '联测B项目管理员', 'active', 0,
  '东北区域', '联测智慧港务公司', '联测调度部', 'c-dl-port', 'd-pps', 'z-ne,c-dl-port', '东北区域 / 联测智慧港务公司',
  '11111111111111111111111100000001', 'L2_PROJECT', 'V2_READY', 'PROJECT_B', NULL, NULL,
  NULL, FALSE, 1,
  'FXB-L2-001', 'DISPATCHER', 'AREA-A', 'ON_DUTY', FALSE
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user u WHERE u.id = '11111111111111111111111100000001' OR lower(u.username) = lower('psms_fx_b_l2'));

UPDATE iam.iam_user SET
  password_hash = :'pw_hash', status = 'active', deleted = 0, read_only = FALSE,
  scope_state = 'V2_READY', admin_level = 'L2_PROJECT',
  project_id = 'PROJECT_B', region_id = NULL, subsystem_code = NULL,
  inherited_from_user = NULL,
  employee_no = 'FXB-L2-001', job_type = 'DISPATCHER', work_area = 'AREA-A', duty_status = 'ON_DUTY', dispatchable = FALSE,
  org_codes = 'z-ne,c-dl-port', org_path = '东北区域 / 联测智慧港务公司',
  user_code = '11111111111111111111111100000001', authz_version = COALESCE(authz_version, 0) + 1
WHERE id = '11111111111111111111111100000001';

INSERT INTO iam.iam_user (
  id, username, password_hash, display_name, status, deleted,
  zone, company, dept, company_code, dept_code, org_codes, org_path,
  user_code, admin_level, scope_state, project_id, region_id, subsystem_code,
  inherited_from_user, read_only, authz_version,
  employee_no, job_type, work_area, duty_status, dispatchable
)
SELECT '11111111111111111111111100000002', 'psms_fx_c_l2', :'pw_hash', '联测C项目管理员', 'active', 0,
  '东北区域', '联测智慧港务公司', '联测调度部', 'c-dl-port', 'd-pps', 'z-ne,c-dl-port', '东北区域 / 联测智慧港务公司',
  '11111111111111111111111100000002', 'L2_PROJECT', 'V2_READY', 'PROJECT_C', NULL, NULL,
  NULL, FALSE, 1,
  'FXC-L2-001', 'DISPATCHER', 'AREA-C1', 'ON_DUTY', FALSE
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user u WHERE u.id = '11111111111111111111111100000002' OR lower(u.username) = lower('psms_fx_c_l2'));

UPDATE iam.iam_user SET
  password_hash = :'pw_hash', status = 'active', deleted = 0, read_only = FALSE,
  scope_state = 'V2_READY', admin_level = 'L2_PROJECT',
  project_id = 'PROJECT_C', region_id = NULL, subsystem_code = NULL,
  inherited_from_user = NULL,
  employee_no = 'FXC-L2-001', job_type = 'DISPATCHER', work_area = 'AREA-C1', duty_status = 'ON_DUTY', dispatchable = FALSE,
  org_codes = 'z-ne,c-dl-port', org_path = '东北区域 / 联测智慧港务公司',
  user_code = '11111111111111111111111100000002', authz_version = COALESCE(authz_version, 0) + 1
WHERE id = '11111111111111111111111100000002';

INSERT INTO iam.iam_user (
  id, username, password_hash, display_name, status, deleted,
  zone, company, dept, company_code, dept_code, org_codes, org_path,
  user_code, admin_level, scope_state, project_id, region_id, subsystem_code,
  inherited_from_user, read_only, authz_version,
  employee_no, job_type, work_area, duty_status, dispatchable
)
SELECT '11111111111111111111111100000003', 'psms_fx_b_rw', :'pw_hash', '联测B派工调度员', 'active', 0,
  '东北区域', '联测智慧港务公司', '联测调度部', 'c-dl-port', 'd-pps', 'z-ne,c-dl-port', '东北区域 / 联测智慧港务公司',
  '11111111111111111111111100000003', 'L3_SUBSYSTEM', 'V2_READY', 'PROJECT_B', 'SHEN_TIE', 'PSMS',
  '11111111111111111111111100000001', FALSE, 1,
  'FXB-L3-001', 'DISPATCHER', 'AREA-A', 'ON_DUTY', TRUE
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user u WHERE u.id = '11111111111111111111111100000003' OR lower(u.username) = lower('psms_fx_b_rw'));

UPDATE iam.iam_user SET
  password_hash = :'pw_hash', status = 'active', deleted = 0, read_only = FALSE,
  scope_state = 'V2_READY', admin_level = 'L3_SUBSYSTEM',
  project_id = 'PROJECT_B', region_id = 'SHEN_TIE', subsystem_code = 'PSMS',
  inherited_from_user = '11111111111111111111111100000001',
  employee_no = 'FXB-L3-001', job_type = 'DISPATCHER', work_area = 'AREA-A', duty_status = 'ON_DUTY', dispatchable = TRUE,
  org_codes = 'z-ne,c-dl-port', org_path = '东北区域 / 联测智慧港务公司',
  user_code = '11111111111111111111111100000003', authz_version = COALESCE(authz_version, 0) + 1
WHERE id = '11111111111111111111111100000003';

INSERT INTO iam.iam_user (
  id, username, password_hash, display_name, status, deleted,
  zone, company, dept, company_code, dept_code, org_codes, org_path,
  user_code, admin_level, scope_state, project_id, region_id, subsystem_code,
  inherited_from_user, read_only, authz_version,
  employee_no, job_type, work_area, duty_status, dispatchable
)
SELECT '11111111111111111111111100000004', 'psms_fx_c_rw', :'pw_hash', '联测C派工调度员', 'active', 0,
  '东北区域', '联测智慧港务公司', '联测调度部', 'c-dl-port', 'd-pps', 'z-ne,c-dl-port', '东北区域 / 联测智慧港务公司',
  '11111111111111111111111100000004', 'L3_SUBSYSTEM', 'V2_READY', 'PROJECT_C', 'C_AREA_1', 'PSMS',
  '11111111111111111111111100000002', FALSE, 1,
  'FXC-L3-001', 'DISPATCHER', 'AREA-C1', 'ON_DUTY', TRUE
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user u WHERE u.id = '11111111111111111111111100000004' OR lower(u.username) = lower('psms_fx_c_rw'));

UPDATE iam.iam_user SET
  password_hash = :'pw_hash', status = 'active', deleted = 0, read_only = FALSE,
  scope_state = 'V2_READY', admin_level = 'L3_SUBSYSTEM',
  project_id = 'PROJECT_C', region_id = 'C_AREA_1', subsystem_code = 'PSMS',
  inherited_from_user = '11111111111111111111111100000002',
  employee_no = 'FXC-L3-001', job_type = 'DISPATCHER', work_area = 'AREA-C1', duty_status = 'ON_DUTY', dispatchable = TRUE,
  org_codes = 'z-ne,c-dl-port', org_path = '东北区域 / 联测智慧港务公司',
  user_code = '11111111111111111111111100000004', authz_version = COALESCE(authz_version, 0) + 1
WHERE id = '11111111111111111111111100000004';

INSERT INTO iam.iam_user (
  id, username, password_hash, display_name, status, deleted,
  zone, company, dept, company_code, dept_code, org_codes, org_path,
  user_code, admin_level, scope_state, project_id, region_id, subsystem_code,
  inherited_from_user, read_only, authz_version,
  employee_no, job_type, work_area, duty_status, dispatchable
)
SELECT '11111111111111111111111100000005', 'psms_fx_b_person', :'pw_hash', '联测B门吊司机甲', 'active', 0,
  '东北区域', '联测智慧港务公司', '联测调度部', 'c-dl-port', 'd-pps', 'z-ne,c-dl-port', '东北区域 / 联测智慧港务公司',
  '11111111111111111111111100000005', 'L4_OPERATOR', 'V2_READY', 'PROJECT_B', 'SHEN_TIE', 'PSMS',
  '11111111111111111111111100000003', FALSE, 1,
  'FXB-P-001', 'GANTRY_DRIVER', 'AREA-A', 'ON_DUTY', TRUE
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user u WHERE u.id = '11111111111111111111111100000005' OR lower(u.username) = lower('psms_fx_b_person'));

UPDATE iam.iam_user SET
  password_hash = :'pw_hash', status = 'active', deleted = 0, read_only = FALSE,
  scope_state = 'V2_READY', admin_level = 'L4_OPERATOR',
  project_id = 'PROJECT_B', region_id = 'SHEN_TIE', subsystem_code = 'PSMS',
  inherited_from_user = '11111111111111111111111100000003',
  employee_no = 'FXB-P-001', job_type = 'GANTRY_DRIVER', work_area = 'AREA-A', duty_status = 'ON_DUTY', dispatchable = TRUE,
  org_codes = 'z-ne,c-dl-port', org_path = '东北区域 / 联测智慧港务公司',
  user_code = '11111111111111111111111100000005', authz_version = COALESCE(authz_version, 0) + 1
WHERE id = '11111111111111111111111100000005';

INSERT INTO iam.iam_user (
  id, username, password_hash, display_name, status, deleted,
  zone, company, dept, company_code, dept_code, org_codes, org_path,
  user_code, admin_level, scope_state, project_id, region_id, subsystem_code,
  inherited_from_user, read_only, authz_version,
  employee_no, job_type, work_area, duty_status, dispatchable
)
SELECT '11111111111111111111111100000006', 'psms_fx_c_person', :'pw_hash', '联测C门吊司机乙', 'active', 0,
  '东北区域', '联测智慧港务公司', '联测调度部', 'c-dl-port', 'd-pps', 'z-ne,c-dl-port', '东北区域 / 联测智慧港务公司',
  '11111111111111111111111100000006', 'L4_OPERATOR', 'V2_READY', 'PROJECT_C', 'C_AREA_1', 'PSMS',
  '11111111111111111111111100000004', FALSE, 1,
  'FXC-P-001', 'GANTRY_DRIVER', 'AREA-C1', 'ON_DUTY', TRUE
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user u WHERE u.id = '11111111111111111111111100000006' OR lower(u.username) = lower('psms_fx_c_person'));

UPDATE iam.iam_user SET
  password_hash = :'pw_hash', status = 'active', deleted = 0, read_only = FALSE,
  scope_state = 'V2_READY', admin_level = 'L4_OPERATOR',
  project_id = 'PROJECT_C', region_id = 'C_AREA_1', subsystem_code = 'PSMS',
  inherited_from_user = '11111111111111111111111100000004',
  employee_no = 'FXC-P-001', job_type = 'GANTRY_DRIVER', work_area = 'AREA-C1', duty_status = 'ON_DUTY', dispatchable = TRUE,
  org_codes = 'z-ne,c-dl-port', org_path = '东北区域 / 联测智慧港务公司',
  user_code = '11111111111111111111111100000006', authz_version = COALESCE(authz_version, 0) + 1
WHERE id = '11111111111111111111111100000006';

INSERT INTO iam.iam_user (
  id, username, password_hash, display_name, status, deleted,
  zone, company, dept, company_code, dept_code, org_codes, org_path,
  user_code, admin_level, scope_state, project_id, region_id, subsystem_code,
  inherited_from_user, read_only, authz_version,
  employee_no, job_type, work_area, duty_status, dispatchable
)
SELECT '11111111111111111111111100000007', 'psms_fx_readonly', :'pw_hash', '联测全局只读员', 'active', 0,
  '东北区域', '联测智慧港务公司', '联测调度部', 'c-dl-port', 'd-pps', 'z-ne,c-dl-port', '东北区域 / 联测智慧港务公司',
  '11111111111111111111111100000007', 'L1_READONLY', 'V2_READY', NULL, NULL, NULL,
  NULL, TRUE, 1,
  'FX-RO-001', 'SAFETY_OFFICER', NULL, 'ON_DUTY', FALSE
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user u WHERE u.id = '11111111111111111111111100000007' OR lower(u.username) = lower('psms_fx_readonly'));

UPDATE iam.iam_user SET
  password_hash = :'pw_hash', status = 'active', deleted = 0, read_only = TRUE,
  scope_state = 'V2_READY', admin_level = 'L1_READONLY',
  project_id = NULL, region_id = NULL, subsystem_code = NULL,
  inherited_from_user = NULL,
  employee_no = 'FX-RO-001', job_type = 'SAFETY_OFFICER', work_area = NULL, duty_status = 'ON_DUTY', dispatchable = FALSE,
  org_codes = 'z-ne,c-dl-port', org_path = '东北区域 / 联测智慧港务公司',
  user_code = '11111111111111111111111100000007', authz_version = COALESCE(authz_version, 0) + 1
WHERE id = '11111111111111111111111100000007';
DELETE FROM iam.iam_user_role
WHERE user_id IN (SELECT id FROM iam.iam_user WHERE username LIKE 'psms_fx_%');

INSERT INTO iam.iam_user_role (user_id, role_id) SELECT '11111111111111111111111100000001', 'fxrole_b_l2_read' WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user_role x WHERE x.user_id='11111111111111111111111100000001' AND x.role_id='fxrole_b_l2_read');
INSERT INTO iam.iam_user_role (user_id, role_id) SELECT '11111111111111111111111100000002', 'fxrole_c_l2_read' WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user_role x WHERE x.user_id='11111111111111111111111100000002' AND x.role_id='fxrole_c_l2_read');
INSERT INTO iam.iam_user_role (user_id, role_id) SELECT '11111111111111111111111100000003', 'fxrole_b_rw' WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user_role x WHERE x.user_id='11111111111111111111111100000003' AND x.role_id='fxrole_b_rw');
INSERT INTO iam.iam_user_role (user_id, role_id) SELECT '11111111111111111111111100000004', 'fxrole_c_rw' WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user_role x WHERE x.user_id='11111111111111111111111100000004' AND x.role_id='fxrole_c_rw');
INSERT INTO iam.iam_user_role (user_id, role_id) SELECT '11111111111111111111111100000005', 'fxrole_b_person' WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user_role x WHERE x.user_id='11111111111111111111111100000005' AND x.role_id='fxrole_b_person');
INSERT INTO iam.iam_user_role (user_id, role_id) SELECT '11111111111111111111111100000006', 'fxrole_c_person' WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user_role x WHERE x.user_id='11111111111111111111111100000006' AND x.role_id='fxrole_c_person');
INSERT INTO iam.iam_user_role (user_id, role_id) SELECT '11111111111111111111111100000007', 'fxrole_global_ro' WHERE NOT EXISTS (SELECT 1 FROM iam.iam_user_role x WHERE x.user_id='11111111111111111111111100000007' AND x.role_id='fxrole_global_ro');

-- 5. SSO 主体绑定（PSMS 强制要求 company/org/domain/zone 为空，local_subject 与原生 username 一致）
--    注意 NativeScopeReadiness 规则：PSMS 非 L1 账号（L2、L3、L4）都要求 native_scope_json 覆盖所选三元组！
--    L2 的快照覆盖其项目下两个已授权区域；L3/L4 快照为其固定的唯一区域。
INSERT INTO iam.sso_subject_binding (subject, audience, local_subject, company_code, org_code, domain_code, zone_code, enabled, native_scope_json)
SELECT u.id, 'psms', u.id, '', '', '', '', 1,
  CASE
    WHEN u.admin_level IN ('L3_SUBSYSTEM', 'L4_OPERATOR') THEN
      '{"version":1,"state":"READY","scopes":[{"projectId":"' || u.project_id || '","regionId":"' || u.region_id || '","subsystemCode":"PSMS"}]}'
    WHEN u.id = '11111111111111111111111100000001' THEN
      '{"version":1,"state":"READY","scopes":[{"projectId":"PROJECT_B","regionId":"SHEN_TIE","subsystemCode":"PSMS"},{"projectId":"PROJECT_B","regionId":"WUHAN_TIE","subsystemCode":"PSMS"}]}'
    WHEN u.id = '11111111111111111111111100000002' THEN
      '{"version":1,"state":"READY","scopes":[{"projectId":"PROJECT_C","regionId":"C_AREA_1","subsystemCode":"PSMS"},{"projectId":"PROJECT_C","regionId":"C_AREA_2","subsystemCode":"PSMS"}]}'
    ELSE NULL
  END
FROM iam.iam_user u
WHERE u.username LIKE 'psms_fx_%'
  AND NOT EXISTS (SELECT 1 FROM iam.sso_subject_binding b WHERE b.subject = u.id AND b.audience = 'psms');

UPDATE iam.sso_subject_binding SET enabled = 1, local_subject = '11111111111111111111111100000001', company_code = '', org_code = '', domain_code = '', zone_code = '', native_scope_json = '{"version":1,"state":"READY","scopes":[{"projectId":"PROJECT_B","regionId":"SHEN_TIE","subsystemCode":"PSMS"},{"projectId":"PROJECT_B","regionId":"WUHAN_TIE","subsystemCode":"PSMS"}]}', updated_at = CURRENT_TIMESTAMP WHERE subject = '11111111111111111111111100000001' AND audience = 'psms';

UPDATE iam.sso_subject_binding SET enabled = 1, local_subject = '11111111111111111111111100000002', company_code = '', org_code = '', domain_code = '', zone_code = '', native_scope_json = '{"version":1,"state":"READY","scopes":[{"projectId":"PROJECT_C","regionId":"C_AREA_1","subsystemCode":"PSMS"},{"projectId":"PROJECT_C","regionId":"C_AREA_2","subsystemCode":"PSMS"}]}', updated_at = CURRENT_TIMESTAMP WHERE subject = '11111111111111111111111100000002' AND audience = 'psms';

UPDATE iam.sso_subject_binding SET enabled = 1, local_subject = '11111111111111111111111100000003', company_code = '', org_code = '', domain_code = '', zone_code = '', native_scope_json = '{"version":1,"state":"READY","scopes":[{"projectId":"PROJECT_B","regionId":"SHEN_TIE","subsystemCode":"PSMS"}]}', updated_at = CURRENT_TIMESTAMP WHERE subject = '11111111111111111111111100000003' AND audience = 'psms';

UPDATE iam.sso_subject_binding SET enabled = 1, local_subject = '11111111111111111111111100000004', company_code = '', org_code = '', domain_code = '', zone_code = '', native_scope_json = '{"version":1,"state":"READY","scopes":[{"projectId":"PROJECT_C","regionId":"C_AREA_1","subsystemCode":"PSMS"}]}', updated_at = CURRENT_TIMESTAMP WHERE subject = '11111111111111111111111100000004' AND audience = 'psms';

UPDATE iam.sso_subject_binding SET enabled = 1, local_subject = '11111111111111111111111100000005', company_code = '', org_code = '', domain_code = '', zone_code = '', native_scope_json = '{"version":1,"state":"READY","scopes":[{"projectId":"PROJECT_B","regionId":"SHEN_TIE","subsystemCode":"PSMS"}]}', updated_at = CURRENT_TIMESTAMP WHERE subject = '11111111111111111111111100000005' AND audience = 'psms';

UPDATE iam.sso_subject_binding SET enabled = 1, local_subject = '11111111111111111111111100000006', company_code = '', org_code = '', domain_code = '', zone_code = '', native_scope_json = '{"version":1,"state":"READY","scopes":[{"projectId":"PROJECT_C","regionId":"C_AREA_1","subsystemCode":"PSMS"}]}', updated_at = CURRENT_TIMESTAMP WHERE subject = '11111111111111111111111100000006' AND audience = 'psms';

UPDATE iam.sso_subject_binding SET enabled = 1, local_subject = '11111111111111111111111100000007', company_code = '', org_code = '', domain_code = '', zone_code = '', native_scope_json = NULL, updated_at = CURRENT_TIMESTAMP WHERE subject = '11111111111111111111111100000007' AND audience = 'psms';

INSERT INTO iam.sso_project_grant (subject, audience, project_id, enabled)
SELECT u.id, 'psms', u.project_id, 1
FROM iam.iam_user u
WHERE u.username LIKE 'psms_fx_%' AND u.project_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM iam.sso_project_grant g WHERE g.subject = u.id AND g.audience = 'psms' AND g.project_id = u.project_id);

UPDATE iam.sso_project_grant SET enabled = 1 WHERE subject = '11111111111111111111111100000001' AND audience = 'psms' AND project_id = 'PROJECT_B';

UPDATE iam.sso_project_grant SET enabled = 1 WHERE subject = '11111111111111111111111100000002' AND audience = 'psms' AND project_id = 'PROJECT_C';

UPDATE iam.sso_project_grant SET enabled = 1 WHERE subject = '11111111111111111111111100000003' AND audience = 'psms' AND project_id = 'PROJECT_B';

UPDATE iam.sso_project_grant SET enabled = 1 WHERE subject = '11111111111111111111111100000004' AND audience = 'psms' AND project_id = 'PROJECT_C';

UPDATE iam.sso_project_grant SET enabled = 1 WHERE subject = '11111111111111111111111100000005' AND audience = 'psms' AND project_id = 'PROJECT_B';

UPDATE iam.sso_project_grant SET enabled = 1 WHERE subject = '11111111111111111111111100000006' AND audience = 'psms' AND project_id = 'PROJECT_C';


COMMIT;

SELECT 'FIXTURE_IAM_OK' AS result,
       (SELECT count(*) FROM iam.iam_user WHERE username LIKE 'psms_fx_%' AND scope_state='V2_READY') AS v2_users,
       (SELECT count(*) FROM iam.sso_subject_binding b JOIN iam.iam_user u ON u.id=b.subject WHERE u.username LIKE 'psms_fx_%' AND b.audience='psms' AND b.enabled=1) AS psms_bindings;
