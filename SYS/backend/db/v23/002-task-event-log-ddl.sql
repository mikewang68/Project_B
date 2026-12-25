-- ============================================================================
-- Project B - SYS 统一任务操作日志表 sys.sys_task_event_log（openGauss 6.0.6 兼容幂等版）
-- 依据：第26次组会纪要 P50/P51/P71（全系统操作日志按 TaskID 入库查询与纯动画复现）
--       源头《远程返回的技术规格.docx》1.6 TaskID 定义、2.6 数据一致性、★2.5.2 审计日志防篡改
-- 执行人：请周绪敬（DBA）或有 sys schema 建表权限的管理员执行（业务账号 bpoc_sys_app 禁 DDL）
-- 特性：
--   1. 纯 openGauss 兼容语法，不使用 ON CONFLICT、不使用 ADD COLUMN IF NOT EXISTS（用 DO 幂等块判断）；
--   2. 只追加审计语义：对应用账号 REVOKE UPDATE, DELETE，并加防篡改触发器（满足 ★2.5.2）；
--   3. 哈希防篡改链：prev_hash + record_hash（SHA-256，64 位十六进制）便于完整性校验；
--   4. 幂等去重：client_event_id 全局唯一，重复上报自动忽略（对应 2.6“同一业务事件只允许一条记录”）。
-- 回滚方式（仅在确认未上线使用后执行）：
--   DROP TRIGGER IF EXISTS trg_task_event_immutable ON sys.sys_task_event_log;
--   DROP TABLE IF EXISTS sys.sys_task_event_log;
-- ============================================================================

SET default_transaction_read_only = off;

CREATE OR REPLACE FUNCTION sys.reject_task_event_mutation()
RETURNS trigger AS $func$
BEGIN
    RAISE EXCEPTION 'sys_task_event_log is append-only (READONLY_AUDIT_LOG)';
    RETURN NULL;
END;
$func$ LANGUAGE plpgsql;

DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = 'sys' AND table_name = 'sys_task_event_log'
    ) THEN
        CREATE TABLE sys.sys_task_event_log (
            id                  varchar(64)  NOT NULL,
            client_event_id     varchar(128) NOT NULL,
            task_id             varchar(128),
            root_task_id        varchar(128),
            trace_id            varchar(128),
            session_id          varchar(128),
            event_time          timestamp without time zone NOT NULL,
            received_at         timestamp without time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
            actor_user_id       varchar(64),
            username            varchar(64),
            role_code           varchar(64),
            project_id          varchar(64),
            region_id           varchar(64),
            subsystem_code      varchar(32)  NOT NULL,
            action_type         varchar(16)  NOT NULL,
            action_code         varchar(64)  NOT NULL,
            menu_key            varchar(128),
            step_seq            integer,
            object_type         varchar(64),
            object_id           varchar(128),
            device_code         varchar(64),
            location_code       varchar(64),
            target_location_code varchar(64),
            cargo_info          varchar(255),
            status_code         varchar(32)  DEFAULT 'SUCCESS',
            outcome_summary     varchar(512),
            duration_ms         integer,
            params_json         text,
            source_kind         varchar(32)  DEFAULT 'BIZ_BACKEND',
            prev_hash           varchar(64),
            record_hash         varchar(64),
            CONSTRAINT pk_sys_task_event_log PRIMARY KEY (id),
            CONSTRAINT uk_sys_task_event_client_id UNIQUE (client_event_id),
            CONSTRAINT ck_task_event_type CHECK (action_type IN ('CLICK', 'BIZ_STEP', 'EXCEPTION', 'AUTH')),
            CONSTRAINT ck_task_event_project CHECK (project_id IS NULL OR project_id ~ '^[A-Za-z0-9_-]{1,64}$'),
            CONSTRAINT ck_task_event_region CHECK (region_id IS NULL OR region_id ~ '^[A-Za-z0-9_-]{1,64}$'),
            CONSTRAINT ck_task_event_subsys CHECK (subsystem_code ~ '^[A-Za-z0-9_-]{1,32}$')
        );
    END IF;
END
$do$;

CREATE INDEX IF NOT EXISTS ix_task_event_task_time
    ON sys.sys_task_event_log (task_id, event_time, step_seq);

CREATE INDEX IF NOT EXISTS ix_task_event_proj_time
    ON sys.sys_task_event_log (project_id, event_time);

CREATE INDEX IF NOT EXISTS ix_task_event_subsys_time
    ON sys.sys_task_event_log (subsystem_code, event_time);

CREATE INDEX IF NOT EXISTS ix_task_event_device_time
    ON sys.sys_task_event_log (device_code, event_time);

COMMENT ON TABLE sys.sys_task_event_log IS '五大业务子系统操作与任务步骤事件日志（按 TaskID 索引，支撑全流程查询与三维纯动画复现；只追加不可改删）';
COMMENT ON COLUMN sys.sys_task_event_log.task_id IS '作业任务 TaskID（源头规格书 1.6 跨模块主键，如 PSMS 单号 TL-GY000001）；无作业单上下文的纯界面点击可为空，此时用 session_id+trace_id 串联';
COMMENT ON COLUMN sys.sys_task_event_log.action_type IS 'CLICK=前端关键界面点击/交互；BIZ_STEP=后端业务状态变更成功；EXCEPTION=异常/告警/搁置事件；AUTH=登录/授权/切换上下文';
COMMENT ON COLUMN sys.sys_task_event_log.params_json IS '白名单脱敏 JSON（严禁写入密码、Token、API Key、Cookie 或敏感个人信息）';
COMMENT ON COLUMN sys.sys_task_event_log.source_kind IS '数据来源标识：BIZ_BACKEND / UI_REPORT / DTS_GATEWAY / SAMPLE_REPLAY（回放样例包标识）';

-- 权限收敛（★2.5.2 日志写入后不可修改）：应用账号仅可写入与查询，禁止 UPDATE/DELETE
DO $do$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bpoc_sys_app') THEN
        EXECUTE 'REVOKE UPDATE, DELETE, TRUNCATE ON sys.sys_task_event_log FROM bpoc_sys_app';
        EXECUTE 'GRANT SELECT, INSERT ON sys.sys_task_event_log TO bpoc_sys_app';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'bpoc_iam_runtime') THEN
        EXECUTE 'REVOKE UPDATE, DELETE ON sys.sys_task_event_log FROM bpoc_iam_runtime';
        EXECUTE 'GRANT SELECT, INSERT ON sys.sys_task_event_log TO bpoc_iam_runtime';
    END IF;
END
$do$;

DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_trigger t
        JOIN pg_class c ON c.oid = t.tgrelid
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'sys' AND c.relname = 'sys_task_event_log' AND t.tgname = 'trg_task_event_immutable'
    ) THEN
        CREATE TRIGGER trg_task_event_immutable
        BEFORE UPDATE OR DELETE ON sys.sys_task_event_log
        FOR EACH ROW EXECUTE PROCEDURE sys.reject_task_event_mutation();
    END IF;
END
$do$;

-- 执行后自检 SQL（只读验证）：
-- SELECT count(*) FROM sys.sys_task_event_log;
-- SELECT tgname FROM pg_trigger WHERE tgname = 'trg_task_event_immutable';
-- SELECT has_table_privilege('bpoc_sys_app', 'sys.sys_task_event_log', 'INSERT') AS can_insert,
--        has_table_privilege('bpoc_sys_app', 'sys.sys_task_event_log', 'SELECT') AS can_select,
--        has_table_privilege('bpoc_sys_app', 'sys.sys_task_event_log', 'UPDATE') AS can_update;  -- 预期 t, t, f

-- 确保表属主为 sys schema 属主 bpoc_sys_owner（若已由 DBA 以属主身份建表则幂等无副作用）
ALTER TABLE IF EXISTS sys.sys_task_event_log OWNER TO bpoc_sys_owner;
REVOKE ALL ON sys.sys_task_event_log FROM PUBLIC;
