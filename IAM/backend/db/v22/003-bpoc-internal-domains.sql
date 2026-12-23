-- ============================================================================
-- Project B V2.2 增量迁移 003：将 IAM 导航应用访问域名从历史域名统一迁移至 bpoc 云底座 *.bpoc.internal
-- 目标库：bn4 PostgreSQL 17.12 (iam_identity_dev, schema: iam)，同时兼容 openGauss 6.0.x
-- 幂等可重入：仅更新 domain_name / public_scheme / public_port / module_path，不改账号、角色、权限或既有业务数据
-- 依据：《B项目服务器详细技术信息》§3.2 域名路由与后端服务映射（2026-12-22 交接基线）
-- ============================================================================
BEGIN;

SET LOCAL search_path TO iam, public;

-- 1. 更新已正式分配 *.bpoc.internal 域名的业务与身份系统
UPDATE iam.iam_navigation_app
SET domain_name = 'iam.bpoc.internal',
    public_scheme = 'https',
    public_port = 443,
    module_path = '/',
    address_version = GREATEST(address_version, 1) + 1,
    updated_at = CURRENT_TIMESTAMP,
    updated_by = 'V22_BPOC_ROUTE_MIGRATION'
WHERE app_code = 'IAM'
  AND (domain_name IS DISTINCT FROM 'iam.bpoc.internal' OR module_path IS DISTINCT FROM '/' OR public_scheme IS DISTINCT FROM 'https');

UPDATE iam.iam_navigation_app
SET domain_name = 'wms.bpoc.internal',
    public_scheme = 'https',
    public_port = 443,
    module_path = '/',
    address_version = GREATEST(address_version, 1) + 1,
    updated_at = CURRENT_TIMESTAMP,
    updated_by = 'V22_BPOC_ROUTE_MIGRATION'
WHERE app_code = 'WMS'
  AND (domain_name IS DISTINCT FROM 'wms.bpoc.internal' OR module_path IS DISTINCT FROM '/' OR public_scheme IS DISTINCT FROM 'https');

UPDATE iam.iam_navigation_app
SET domain_name = 'psms.bpoc.internal',
    public_scheme = 'https',
    public_port = 443,
    module_path = '/production-dispatch/',
    address_version = GREATEST(address_version, 1) + 1,
    updated_at = CURRENT_TIMESTAMP,
    updated_by = 'V22_BPOC_ROUTE_MIGRATION'
WHERE app_code = 'PSMS'
  AND (domain_name IS DISTINCT FROM 'psms.bpoc.internal' OR module_path IS DISTINCT FROM '/production-dispatch/' OR public_scheme IS DISTINCT FROM 'https');

UPDATE iam.iam_navigation_app
SET domain_name = 'dts.bpoc.internal',
    public_scheme = 'https',
    public_port = 443,
    module_path = '/dts/',
    address_version = GREATEST(address_version, 1) + 1,
    updated_at = CURRENT_TIMESTAMP,
    updated_by = 'V22_BPOC_ROUTE_MIGRATION'
WHERE app_code = 'DTS'
  AND (domain_name IS DISTINCT FROM 'dts.bpoc.internal' OR module_path IS DISTINCT FROM '/dts/' OR public_scheme IS DISTINCT FROM 'https');

UPDATE iam.iam_navigation_app
SET domain_name = 'ehms.bpoc.internal',
    public_scheme = 'https',
    public_port = 443,
    module_path = '/ehm/',
    address_version = GREATEST(address_version, 1) + 1,
    updated_at = CURRENT_TIMESTAMP,
    updated_by = 'V22_BPOC_ROUTE_MIGRATION'
WHERE app_code = 'EHMS'
  AND (domain_name IS DISTINCT FROM 'ehms.bpoc.internal' OR module_path IS DISTINCT FROM '/ehm/' OR public_scheme IS DISTINCT FROM 'https');

UPDATE iam.iam_navigation_app
SET domain_name = 'scs.bpoc.internal',
    public_scheme = 'https',
    public_port = 443,
    module_path = '/',
    address_version = GREATEST(address_version, 1) + 1,
    updated_at = CURRENT_TIMESTAMP,
    updated_by = 'V22_BPOC_ROUTE_MIGRATION'
WHERE app_code = 'SCS'
  AND (domain_name IS DISTINCT FROM 'scs.bpoc.internal' OR module_path IS DISTINCT FROM '/' OR public_scheme IS DISTINCT FROM 'https');

-- 2. SYS / EMCS 预设 *.bpoc.internal 域名（待组长在 HAProxy/DNS 正式开通 sys.bpoc.internal / emcs.bpoc.internal 后生效；若改用子路径可在 IAM「系统访问地址」页面在线发布变更）
UPDATE iam.iam_navigation_app
SET domain_name = 'sys.bpoc.internal',
    public_scheme = 'https',
    public_port = 443,
    module_path = '/',
    address_version = GREATEST(address_version, 1) + 1,
    updated_at = CURRENT_TIMESTAMP,
    updated_by = 'V22_BPOC_ROUTE_MIGRATION'
WHERE app_code = 'SYS'
  AND (domain_name IS DISTINCT FROM 'sys.bpoc.internal' OR module_path IS DISTINCT FROM '/' OR public_scheme IS DISTINCT FROM 'https');

UPDATE iam.iam_navigation_app
SET domain_name = 'emcs.bpoc.internal',
    public_scheme = 'https',
    public_port = 443,
    module_path = '/',
    address_version = GREATEST(address_version, 1) + 1,
    updated_at = CURRENT_TIMESTAMP,
    updated_by = 'V22_BPOC_ROUTE_MIGRATION'
WHERE app_code = 'EMCS'
  AND (domain_name IS DISTINCT FROM 'emcs.bpoc.internal' OR module_path IS DISTINCT FROM '/' OR public_scheme IS DISTINCT FROM 'https');

-- 注：遵循 SSO_PROTOCOL 约束，本脚本不自动开启 sso_enabled；
-- 待目标系统后端 + 边缘桥（EdgeBridge）同步就绪后，按单系统逐个执行：
--   UPDATE iam.iam_navigation_app SET sso_enabled = TRUE WHERE app_code = '<APP_CODE>';

COMMIT;
