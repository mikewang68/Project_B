-- ============================================================================
-- Project B - SYS 动态 AI 密钥加密托管表 sys.sys_ai_credential（openGauss 6.0.6 兼容幂等版）
-- 目的：支持平台 L1 管理员在 SYS 动态配置 AI 大模型接口与 API 密钥（AES-256-GCM 密文落库），
--       并由各业务子系统后端通过内部专口 GET /api/v1/sys/internal/ai-runtime（仅限 X-SSO-Service-Token）
--       按 15s 轮询热同步；彻底隔离于普通 sys_config 与明文审计日志之外。
-- 安全原则：
--   1. API Key 仅以 AES-256-GCM 密文（api_key_ciphertext + api_key_iv）存储，KEK 主密钥留 K8s Secret；
--   2. 审计日志与任务哈希链严禁落明文，仅记字段名、脱敏尾号（api_key_masked/api_key_last4）与版本号；
--   3. 严格收口权限：仅 bpoc_sys_owner 拥有表，仅 bpoc_sys_runtime / bpoc_sys_app 拥有 DML，
--      显式回收 PUBLIC 与 bpoc_iam_runtime 全部权限。
-- ============================================================================

SET default_transaction_read_only = off;

DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'sys' AND c.relname = 'sys_ai_credential_rev_seq' AND c.relkind = 'S'
    ) THEN
        CREATE SEQUENCE sys.sys_ai_credential_rev_seq START WITH 2 INCREMENT BY 1;
    END IF;
END
$do$;

DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = 'sys' AND table_name = 'sys_ai_credential'
    ) THEN
        CREATE TABLE sys.sys_ai_credential (
            id                  varchar(64)  NOT NULL,
            scope_kind          varchar(32)  NOT NULL,
            project_id          varchar(64),
            region_id           varchar(64),
            subsystem_code      varchar(32),
            enabled             boolean      NOT NULL DEFAULT TRUE,
            provider            varchar(64)  NOT NULL DEFAULT 'openai-compatible',
            base_url            varchar(512),
            model               varchar(128),
            temperature         double precision,
            max_tokens          integer,
            timeout_ms          integer,
            system_prompt       text,
            api_key_ciphertext  text,
            api_key_iv          varchar(64),
            api_key_last4       varchar(16),
            api_key_masked      varchar(64),
            key_version         bigint       NOT NULL DEFAULT 1,
            updated_by          varchar(64),
            created_at          timestamp without time zone NOT NULL DEFAULT CURRENT_TIMESTAMP,
            updated_at          timestamp without time zone NOT NULL DEFAULT CURRENT_TIMESTAMP,
            CONSTRAINT pk_sys_ai_credential PRIMARY KEY (id),
            CONSTRAINT ck_sys_ai_cred_scope_kind CHECK (scope_kind IN ('GLOBAL', 'PROJECT', 'REGION_SYSTEM')),
            CONSTRAINT ck_sys_ai_cred_project CHECK (project_id IS NULL OR project_id ~ '^[A-Za-z0-9_-]{1,64}$'),
            CONSTRAINT ck_sys_ai_cred_region CHECK (region_id IS NULL OR region_id ~ '^[A-Za-z0-9_-]{1,64}$'),
            CONSTRAINT ck_sys_ai_cred_subsys CHECK (subsystem_code IS NULL OR subsystem_code ~ '^[A-Za-z0-9_-]{1,32}$')
        );
    END IF;
END
$do$;

CREATE UNIQUE INDEX IF NOT EXISTS uk_sys_ai_cred_scope
    ON sys.sys_ai_credential (
        scope_kind,
        COALESCE(project_id, ''),
        COALESCE(region_id, ''),
        COALESCE(subsystem_code, '')
    );

COMMENT ON TABLE sys.sys_ai_credential IS 'SYS 动态 AI 模型与加密密钥托管表（AES-256-GCM 密文存储，支持 GLOBAL/PROJECT/REGION_SYSTEM 分层覆盖，供子系统内部专口热同步）';
COMMENT ON COLUMN sys.sys_ai_credential.api_key_ciphertext IS 'Base64 编码的 AES-256-GCM 密文（含 128-bit 认证标签，AAD 绑定作用域），严禁明文存储';
COMMENT ON COLUMN sys.sys_ai_credential.api_key_iv IS 'Base64 编码的 12 字节随机 GCM IV（每次更新重新生成）';
COMMENT ON COLUMN sys.sys_ai_credential.key_version IS '全局单调递增修订号（用于子系统 15s sinceVersion 增量热更新）';

-- 幂等预置 GLOBAL 默认行（指向集群内通用模型代理占位，不含任何密钥明文）
INSERT INTO sys.sys_ai_credential (
    id, scope_kind, project_id, region_id, subsystem_code,
    enabled, provider, base_url, model, temperature, max_tokens, timeout_ms,
    system_prompt, api_key_ciphertext, api_key_iv, api_key_last4, api_key_masked,
    key_version, updated_by, created_at, updated_at
)
SELECT
    'ai-cred-global',
    'GLOBAL',
    NULL,
    NULL,
    NULL,
    TRUE,
    'openai-compatible',
    'http://wms-agent-model-proxy.bpoc-cloud.svc.cluster.local:18047/v1',
    'Qwen3.8-27B',
    0.2,
    1000,
    55000,
    NULL,
    NULL,
    NULL,
    NULL,
    NULL,
    1,
    'system-seed',
    CURRENT_TIMESTAMP,
    CURRENT_TIMESTAMP
WHERE NOT EXISTS (
    SELECT 1 FROM sys.sys_ai_credential WHERE scope_kind = 'GLOBAL'
);

-- 属主与最小权限收敛（严禁 bpoc_iam_runtime 或 PUBLIC 读取密文表）
DO $do$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bpoc_sys_owner') THEN
        EXECUTE 'ALTER TABLE sys.sys_ai_credential OWNER TO bpoc_sys_owner';
        EXECUTE 'ALTER SEQUENCE sys.sys_ai_credential_rev_seq OWNER TO bpoc_sys_owner';
    END IF;
    EXECUTE 'REVOKE ALL ON TABLE sys.sys_ai_credential FROM PUBLIC';
    EXECUTE 'REVOKE ALL ON SEQUENCE sys.sys_ai_credential_rev_seq FROM PUBLIC';
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bpoc_iam_runtime') THEN
        EXECUTE 'REVOKE ALL ON TABLE sys.sys_ai_credential FROM bpoc_iam_runtime';
        EXECUTE 'REVOKE ALL ON SEQUENCE sys.sys_ai_credential_rev_seq FROM bpoc_iam_runtime';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bpoc_sys_runtime') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE sys.sys_ai_credential TO bpoc_sys_runtime';
        EXECUTE 'GRANT USAGE, SELECT ON SEQUENCE sys.sys_ai_credential_rev_seq TO bpoc_sys_runtime';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bpoc_sys_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE sys.sys_ai_credential TO bpoc_sys_app';
        EXECUTE 'GRANT USAGE, SELECT ON SEQUENCE sys.sys_ai_credential_rev_seq TO bpoc_sys_app';
    END IF;
END
$do$;
