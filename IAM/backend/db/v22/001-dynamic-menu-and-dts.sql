-- ============================================================================
-- Project B V2.2 增量迁移 001：动态菜单全系统纳管（解除 DTS 硬限制）与 IAM/SYS 自身动态侧栏补齐
-- 目标库：IAM openGauss 6.0.x（PG 兼容），幂等可重入（不使用 ON CONFLICT）
-- 原则：不破坏历史主键/约束/已发布八系统数据，仅解除 DTS 硬编码排除并补齐标准菜单元数据
-- ============================================================================
BEGIN;

SET LOCAL search_path TO iam, public;

-- 1. 放宽 6 门槛正交约束：解除 navigation_app_code <> 'DTS' 硬编码排除，允许 EXTERNAL_ROUTE 入口模式
ALTER TABLE iam.iam_navigation_menu
    DROP CONSTRAINT IF EXISTS chk_iam_nav_menu_6gates_orthogonality_v2;

ALTER TABLE iam.iam_navigation_menu
    ADD CONSTRAINT chk_iam_nav_menu_6gates_orthogonality_v2 CHECK (
        (nav_eligible = 1 AND menu_kind = 'PAGE' AND visible = 1 AND enabled = 1 AND valid = 1
            AND entry_mode IN ('SPA_ROUTE', 'PAGE_KEY', 'TAB', 'EXTERNAL_ROUTE'))
        OR (nav_eligible = 0)
    );

-- 2. 正式登记/升级 DTS（S5 数字孪生可视化系统）到 iam_navigation_app（取代 BFF 临时拦截注入）
UPDATE iam.iam_navigation_app
SET display_name = '数字孪生可视化系统',
    nav_group = 'BUSINESS',
    sort_order = 90,
    entry_base_path = '/dts/',
    in_nav_scope = 1,
    enabled = 1,
    valid = 1,
    mapping_status = 'VERIFIED_EXISTING',
    approval_status = 'APPROVED',
    context_contract_max = GREATEST(context_contract_max, 2),
    last_operation_source = 'SYSTEM_MIGRATION',
    updated_at = CURRENT_TIMESTAMP,
    updated_by = 'V22_MIGRATION',
    notes = 'S5 装卸区数字孪生可视化系统（只监不控）正式纳管至动态菜单'
WHERE app_code = 'DTS';

INSERT INTO iam.iam_navigation_app (
    app_code, iam_system_code, portal_module_key, source_app_code, display_name,
    nav_group, sort_order, entry_base_path, in_nav_scope, enabled, valid,
    mapping_status, approval_status, content_sha256, context_contract_max,
    last_operation_source, updated_by, notes
)
SELECT
    'DTS', 'dts', 'dts', 'DTS', '数字孪生可视化系统',
    'BUSINESS', 90, '/dts/', 1, 1, 1,
    'VERIFIED_EXISTING', 'APPROVED', repeat('0', 64), 2,
    'SYSTEM_MIGRATION', 'V22_MIGRATION', 'S5 装卸区数字孪生可视化系统（只监不控）正式纳管至动态菜单'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_navigation_app WHERE app_code = 'DTS');

-- 3. 正式初始化 DTS 根节点与 3 个核心页面菜单（幂等 UPDATE + INSERT）
INSERT INTO iam.iam_navigation_menu (
    stable_menu_key, navigation_app_code, source_app_code, source_menu_id,
    parent_stable_menu_key, hierarchy_code, original_level, normalized_level, sibling_sort_order,
    menu_name, projected_display_title, menu_kind, entry_mode, route_path, entry_path,
    icon, visible, enabled, valid, implementation_status, nav_eligible, feature_status,
    source_reference, content_sha256, last_batch_id, last_operation_source, updated_by
)
SELECT
    'APP:DTS', 'DTS', 'DTS', 'APP:DTS',
    NULL, 'DTS-00', 1, 1, 1,
    '数字孪生可视化系统', '数字孪生可视化系统', 'APP', 'NONE', '', '',
    'Monitor', 1, 1, 1, 'VERIFIED', 0, 'READY',
    'V22 DTS native onboarding', repeat('0', 64), 'V22_DTS_INIT', 'SYSTEM_MIGRATION', 'V22_MIGRATION'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_navigation_menu WHERE stable_menu_key = 'APP:DTS');

INSERT INTO iam.iam_navigation_menu (
    stable_menu_key, navigation_app_code, source_app_code, source_menu_id,
    parent_stable_menu_key, hierarchy_code, original_level, normalized_level, sibling_sort_order,
    menu_name, projected_display_title, menu_kind, entry_mode, route_path, entry_path,
    icon, visible, enabled, valid, implementation_status, nav_eligible, feature_status,
    source_reference, content_sha256, last_batch_id, last_operation_source, updated_by
)
SELECT
    'DTS:home', 'DTS', 'DTS', 'DTS:home',
    'APP:DTS', 'DTS-01', 2, 2, 1,
    '三维作业工作台', '三维作业工作台', 'PAGE', 'SPA_ROUTE', '/', '/dts/',
    'View', 1, 1, 1, 'VERIFIED', 1, 'READY',
    'V22 DTS native onboarding', repeat('0', 64), 'V22_DTS_INIT', 'SYSTEM_MIGRATION', 'V22_MIGRATION'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_navigation_menu WHERE stable_menu_key = 'DTS:home');

INSERT INTO iam.iam_navigation_menu (
    stable_menu_key, navigation_app_code, source_app_code, source_menu_id,
    parent_stable_menu_key, hierarchy_code, original_level, normalized_level, sibling_sort_order,
    menu_name, projected_display_title, menu_kind, entry_mode, route_path, entry_path,
    icon, visible, enabled, valid, implementation_status, nav_eligible, feature_status,
    source_reference, content_sha256, last_batch_id, last_operation_source, updated_by
)
SELECT
    'DTS:bigscreen', 'DTS', 'DTS', 'DTS:bigscreen',
    'APP:DTS', 'DTS-02', 2, 2, 2,
    '综合态势大屏', '综合态势大屏', 'PAGE', 'SPA_ROUTE', '/bigscreen', '/dts/bigscreen',
    'DataBoard', 1, 1, 1, 'VERIFIED', 1, 'READY',
    'V22 DTS native onboarding', repeat('0', 64), 'V22_DTS_INIT', 'SYSTEM_MIGRATION', 'V22_MIGRATION'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_navigation_menu WHERE stable_menu_key = 'DTS:bigscreen');

INSERT INTO iam.iam_navigation_menu (
    stable_menu_key, navigation_app_code, source_app_code, source_menu_id,
    parent_stable_menu_key, hierarchy_code, original_level, normalized_level, sibling_sort_order,
    menu_name, projected_display_title, menu_kind, entry_mode, route_path, entry_path,
    icon, visible, enabled, valid, implementation_status, nav_eligible, feature_status,
    source_reference, content_sha256, last_batch_id, last_operation_source, updated_by
)
SELECT
    'DTS:calibration', 'DTS', 'DTS', 'DTS:calibration',
    'APP:DTS', 'DTS-03', 2, 2, 3,
    'CAD 落位校核', 'CAD 落位校核', 'PAGE', 'SPA_ROUTE', '/calibration', '/dts/calibration',
    'Aim', 1, 1, 1, 'VERIFIED', 1, 'READY',
    'V22 DTS native onboarding', repeat('0', 64), 'V22_DTS_INIT', 'SYSTEM_MIGRATION', 'V22_MIGRATION'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_navigation_menu WHERE stable_menu_key = 'DTS:calibration');

UPDATE iam.iam_navigation_menu
SET visible = 1, enabled = 1, valid = 1,
    nav_eligible = CASE WHEN menu_kind = 'PAGE' THEN 1 ELSE 0 END,
    feature_status = 'READY',
    updated_at = CURRENT_TIMESTAMP, updated_by = 'V22_MIGRATION'
WHERE stable_menu_key IN ('APP:DTS', 'DTS:home', 'DTS:bigscreen', 'DTS:calibration');

-- 4. 补齐 DTS 只读权限目录、菜单动作与映射（遵循只监不控红线，仅注册 VIEW）
INSERT INTO iam.iam_permission (id, parent_id, node_type, permission_code, permission_name, system_code, route, icon, sort_order, status)
SELECT 'dts:scene:view', NULL, 'BUTTON', 'dts:scene:view', '查看三维作业工作台', 'dts', '/dts/', 'View', 1, 'active'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_permission WHERE id = 'dts:scene:view');

INSERT INTO iam.iam_permission (id, parent_id, node_type, permission_code, permission_name, system_code, route, icon, sort_order, status)
SELECT 'dts:bigscreen:view', NULL, 'BUTTON', 'dts:bigscreen:view', '查看综合态势大屏', 'dts', '/dts/bigscreen', 'DataBoard', 2, 'active'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_permission WHERE id = 'dts:bigscreen:view');

INSERT INTO iam.iam_permission (id, parent_id, node_type, permission_code, permission_name, system_code, route, icon, sort_order, status)
SELECT 'dts:calibration:view', NULL, 'BUTTON', 'dts:calibration:view', '查看CAD落位校核', 'dts', '/dts/calibration', 'Aim', 3, 'active'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_permission WHERE id = 'dts:calibration:view');

INSERT INTO iam.iam_menu_operation (stable_menu_key, op_code, enabled)
SELECT 'DTS:home', 'VIEW', TRUE
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_menu_operation WHERE stable_menu_key = 'DTS:home' AND op_code = 'VIEW');

INSERT INTO iam.iam_menu_operation (stable_menu_key, op_code, enabled)
SELECT 'DTS:bigscreen', 'VIEW', TRUE
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_menu_operation WHERE stable_menu_key = 'DTS:bigscreen' AND op_code = 'VIEW');

INSERT INTO iam.iam_menu_operation (stable_menu_key, op_code, enabled)
SELECT 'DTS:calibration', 'VIEW', TRUE
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_menu_operation WHERE stable_menu_key = 'DTS:calibration' AND op_code = 'VIEW');

UPDATE iam.iam_menu_operation SET enabled = TRUE
WHERE stable_menu_key IN ('DTS:home', 'DTS:bigscreen', 'DTS:calibration') AND op_code = 'VIEW';

INSERT INTO iam.iam_operation_permission_map (stable_menu_key, op_code, permission_id, mapping_status)
SELECT 'DTS:home', 'VIEW', 'dts:scene:view', 'VERIFIED'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_operation_permission_map WHERE stable_menu_key = 'DTS:home' AND op_code = 'VIEW' AND permission_id = 'dts:scene:view');

INSERT INTO iam.iam_operation_permission_map (stable_menu_key, op_code, permission_id, mapping_status)
SELECT 'DTS:bigscreen', 'VIEW', 'dts:bigscreen:view', 'VERIFIED'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_operation_permission_map WHERE stable_menu_key = 'DTS:bigscreen' AND op_code = 'VIEW' AND permission_id = 'dts:bigscreen:view');

INSERT INTO iam.iam_operation_permission_map (stable_menu_key, op_code, permission_id, mapping_status)
SELECT 'DTS:calibration', 'VIEW', 'dts:calibration:view', 'VERIFIED'
WHERE NOT EXISTS (SELECT 1 FROM iam.iam_operation_permission_map WHERE stable_menu_key = 'DTS:calibration' AND op_code = 'VIEW' AND permission_id = 'dts:calibration:view');

-- 5. 为 IAM / SYS 自身动态侧栏补齐标准图标（仅更新为空的记录，不覆盖人工定制）
UPDATE iam.iam_navigation_menu SET icon = 'UserFilled' WHERE navigation_app_code = 'IAM' AND route_path = '/system/users' AND (icon IS NULL OR icon = '');
UPDATE iam.iam_navigation_menu SET icon = 'Avatar' WHERE navigation_app_code = 'IAM' AND route_path = '/system/roles' AND (icon IS NULL OR icon = '');
UPDATE iam.iam_navigation_menu SET icon = 'Menu' WHERE navigation_app_code = 'IAM' AND route_path = '/system/menus' AND (icon IS NULL OR icon = '');
UPDATE iam.iam_navigation_menu SET icon = 'Operation' WHERE navigation_app_code = 'IAM' AND route_path = '/system/navigation-menus' AND (icon IS NULL OR icon = '');
UPDATE iam.iam_navigation_menu SET icon = 'Link' WHERE navigation_app_code = 'IAM' AND route_path = '/system/addresses' AND (icon IS NULL OR icon = '');
UPDATE iam.iam_navigation_menu SET icon = 'DataAnalysis' WHERE navigation_app_code = 'IAM' AND route_path = '/system/health' AND (icon IS NULL OR icon = '');
UPDATE iam.iam_navigation_menu SET icon = 'Setting' WHERE navigation_app_code = 'IAM' AND route_path = '/system/scope-management' AND (icon IS NULL OR icon = '');

UPDATE iam.iam_navigation_menu SET icon = 'Collection' WHERE navigation_app_code = 'SYS' AND route_path = '/maintain/dict' AND (icon IS NULL OR icon = '');
UPDATE iam.iam_navigation_menu SET icon = 'Document' WHERE navigation_app_code = 'SYS' AND route_path = '/maintain/logs' AND (icon IS NULL OR icon = '');
UPDATE iam.iam_navigation_menu SET icon = 'Setting' WHERE navigation_app_code = 'SYS' AND route_path = '/maintain/config' AND (icon IS NULL OR icon = '');

COMMIT;
