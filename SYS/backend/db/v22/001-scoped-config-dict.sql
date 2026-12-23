-- ============================================================================
-- Project B V2.2 增量迁移 001（SYS）：支持分层动态系统配置（GLOBAL / PROJECT / REGION_SYSTEM）
-- 补齐运行监测默认配置与一线人员工种字典，支撑 Project C 动态覆盖与等保安全策略联动
-- 适用于 openGauss 6.0.x（PG 兼容），幂等可重入（不使用 ON CONFLICT）
-- ============================================================================
BEGIN;

SET LOCAL search_path TO sys, public;

-- 0. 前置列自举（幂等，兼容尚未执行 004-resource-ownership.sql / v21/001-region-scope.sql 的实例；字典沿用 GLOBAL 共享模式）
-- 注：openGauss 6.0.x 不支持 ALTER TABLE ... ADD COLUMN IF NOT EXISTS 语法，统一使用 PL/pgSQL DO 块显式判断 information_schema.columns
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_config' AND column_name='owner_app_code') THEN
    ALTER TABLE sys.sys_config ADD COLUMN owner_app_code VARCHAR(16) NOT NULL DEFAULT 'GLOBAL';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_dict_type' AND column_name='owner_app_code') THEN
    ALTER TABLE sys.sys_dict_type ADD COLUMN owner_app_code VARCHAR(16) NOT NULL DEFAULT 'GLOBAL';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_dict_item' AND column_name='owner_app_code') THEN
    ALTER TABLE sys.sys_dict_item ADD COLUMN owner_app_code VARCHAR(16) NOT NULL DEFAULT 'GLOBAL';
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_config' AND column_name='project_id') THEN
    ALTER TABLE sys.sys_config ADD COLUMN project_id VARCHAR(64);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_config' AND column_name='region_id') THEN
    ALTER TABLE sys.sys_config ADD COLUMN region_id VARCHAR(64);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_config' AND column_name='subsystem_code') THEN
    ALTER TABLE sys.sys_config ADD COLUMN subsystem_code VARCHAR(32);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_config' AND column_name='scope_kind') THEN
    ALTER TABLE sys.sys_config ADD COLUMN scope_kind VARCHAR(24) NOT NULL DEFAULT 'LEGACY';
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_dict_type' AND column_name='project_id') THEN
    ALTER TABLE sys.sys_dict_type ADD COLUMN project_id VARCHAR(64);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_dict_type' AND column_name='region_id') THEN
    ALTER TABLE sys.sys_dict_type ADD COLUMN region_id VARCHAR(64);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_dict_type' AND column_name='subsystem_code') THEN
    ALTER TABLE sys.sys_dict_type ADD COLUMN subsystem_code VARCHAR(32);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_dict_type' AND column_name='scope_kind') THEN
    ALTER TABLE sys.sys_dict_type ADD COLUMN scope_kind VARCHAR(24) NOT NULL DEFAULT 'LEGACY';
  END IF;

  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_dict_item' AND column_name='project_id') THEN
    ALTER TABLE sys.sys_dict_item ADD COLUMN project_id VARCHAR(64);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_dict_item' AND column_name='region_id') THEN
    ALTER TABLE sys.sys_dict_item ADD COLUMN region_id VARCHAR(64);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_dict_item' AND column_name='subsystem_code') THEN
    ALTER TABLE sys.sys_dict_item ADD COLUMN subsystem_code VARCHAR(32);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='sys' AND table_name='sys_dict_item' AND column_name='scope_kind') THEN
    ALTER TABLE sys.sys_dict_item ADD COLUMN scope_kind VARCHAR(24) NOT NULL DEFAULT 'LEGACY';
  END IF;
END $$;

-- 1. 放宽 sys_config / sys_dict_type / sys_dict_item 的 global_only 约束（同时清理早期草稿或列级约束命名变体，保证幂等）
ALTER TABLE sys.sys_config DROP CONSTRAINT IF EXISTS ck_v21_sys_config_global_only;
ALTER TABLE sys.sys_config DROP CONSTRAINT IF EXISTS ck_v22_sys_config_scope_shape;
ALTER TABLE sys.sys_config ADD CONSTRAINT ck_v22_sys_config_scope_shape CHECK (
    scope_kind = 'LEGACY'
    OR (scope_kind = 'GLOBAL' AND project_id IS NULL AND region_id IS NULL AND subsystem_code IS NULL)
    OR (scope_kind = 'PROJECT' AND project_id IS NOT NULL AND region_id IS NULL)
    OR (scope_kind IN ('REGION_SYSTEM', 'PROJECT_REGION_SHARED') AND project_id IS NOT NULL AND region_id IS NOT NULL AND subsystem_code IS NOT NULL)
);

ALTER TABLE sys.sys_dict_type DROP CONSTRAINT IF EXISTS ck_v21_sys_dict_type_global_only;
ALTER TABLE sys.sys_dict_type DROP CONSTRAINT IF EXISTS ck_v22_sys_dict_type_scope_shape;
ALTER TABLE sys.sys_dict_type ADD CONSTRAINT ck_v22_sys_dict_type_scope_shape CHECK (
    scope_kind = 'LEGACY'
    OR (scope_kind = 'GLOBAL' AND project_id IS NULL AND region_id IS NULL AND subsystem_code IS NULL)
    OR (scope_kind = 'PROJECT' AND project_id IS NOT NULL AND region_id IS NULL)
    OR (scope_kind IN ('REGION_SYSTEM', 'PROJECT_REGION_SHARED') AND project_id IS NOT NULL AND region_id IS NOT NULL AND subsystem_code IS NOT NULL)
);

ALTER TABLE sys.sys_dict_item DROP CONSTRAINT IF EXISTS ck_v21_sys_dict_item_global_only;
ALTER TABLE sys.sys_dict_item DROP CONSTRAINT IF EXISTS ck_v22_sys_dict_item_scope_shape;
ALTER TABLE sys.sys_dict_item ADD CONSTRAINT ck_v22_sys_dict_item_scope_shape CHECK (
    scope_kind = 'LEGACY'
    OR (scope_kind = 'GLOBAL' AND project_id IS NULL AND region_id IS NULL AND subsystem_code IS NULL)
    OR (scope_kind = 'PROJECT' AND project_id IS NOT NULL AND region_id IS NULL)
    OR (scope_kind IN ('REGION_SYSTEM', 'PROJECT_REGION_SHARED') AND project_id IS NOT NULL AND region_id IS NOT NULL AND subsystem_code IS NOT NULL)
);

-- 2. 将 sys_config 单列唯一索引升级为含作用域的复合唯一索引，允许不同项目/区域覆盖同一 config_key
DROP INDEX IF EXISTS sys.uk_sys_config_key;
CREATE UNIQUE INDEX IF NOT EXISTS uk_sys_config_key_scope
    ON sys.sys_config (
        config_key,
        scope_kind,
        COALESCE(project_id, ''),
        COALESCE(region_id, ''),
        COALESCE(subsystem_code, '')
    );

-- 3. 幂等补齐「运行监测」四项核心配置
INSERT INTO sys.sys_config (id, config_key, config_name, config_value, config_type, config_group, options_json, unit, remark, sort_order, editable, owner_app_code, scope_kind)
SELECT 'cfg-monitor-heartbeat','monitor.heartbeat.intervalMs','心跳检测周期','5000','number','运行监测',NULL,'ms','设备/组件心跳检测周期',11,1,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_config WHERE config_key = 'monitor.heartbeat.intervalMs' AND scope_kind IN ('GLOBAL','LEGACY'));

INSERT INTO sys.sys_config (id, config_key, config_name, config_value, config_type, config_group, options_json, unit, remark, sort_order, editable, owner_app_code, scope_kind)
SELECT 'cfg-monitor-refresh','monitor.refresh.intervalMs','页面动态刷新周期','15000','number','运行监测',NULL,'ms','前端页面/看板动态刷新周期',12,1,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_config WHERE config_key = 'monitor.refresh.intervalMs' AND scope_kind IN ('GLOBAL','LEGACY'));

INSERT INTO sys.sys_config (id, config_key, config_name, config_value, config_type, config_group, options_json, unit, remark, sort_order, editable, owner_app_code, scope_kind)
SELECT 'cfg-monitor-offline','monitor.device.offlineTimeoutMs','设备离线判定阈值','30000','number','运行监测',NULL,'ms','超过该时长未收到心跳判定离线',13,1,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_config WHERE config_key = 'monitor.device.offlineTimeoutMs' AND scope_kind IN ('GLOBAL','LEGACY'));

INSERT INTO sys.sys_config (id, config_key, config_name, config_value, config_type, config_group, options_json, unit, remark, sort_order, editable, owner_app_code, scope_kind)
SELECT 'cfg-monitor-slow','monitor.request.slowThresholdMs','慢请求告警阈值','3000','number','运行监测',NULL,'ms','接口响应超过该时长记为慢请求',14,1,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_config WHERE config_key = 'monitor.request.slowThresholdMs' AND scope_kind IN ('GLOBAL','LEGACY'));

-- 4. 幂等补齐「一线人员工种」标准字典（供 IAM 人员扩展档案与 PSMS 工单派发共享）
INSERT INTO sys.sys_dict_type (id, dict_code, dict_name, remark, status, sort_order, deleted, owner_app_code, scope_kind)
SELECT 'dt-personnel_job_type','personnel_job_type','一线人员工种','供 IAM 人员档案、PSMS 工单派发及移动端使用','active',6,0,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_dict_type WHERE dict_code = 'personnel_job_type' AND deleted = 0);

INSERT INTO sys.sys_dict_item (id, type_code, item_value, item_label, tag_type, sort_order, status, remark, deleted, owner_app_code, scope_kind)
SELECT 'di-job-gantry','personnel_job_type','GANTRY_DRIVER','门吊司机','primary',1,'active','货场室外龙门吊作业司机',0,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_dict_item WHERE type_code = 'personnel_job_type' AND item_value = 'GANTRY_DRIVER' AND deleted = 0);

INSERT INTO sys.sys_dict_item (id, type_code, item_value, item_label, tag_type, sort_order, status, remark, deleted, owner_app_code, scope_kind)
SELECT 'di-job-bridge','personnel_job_type','BRIDGE_CRANE_DRIVER','桥吊司机','primary',2,'active','钢筋库室内桥式起重机司机',0,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_dict_item WHERE type_code = 'personnel_job_type' AND item_value = 'BRIDGE_CRANE_DRIVER' AND deleted = 0);

INSERT INTO sys.sys_dict_item (id, type_code, item_value, item_label, tag_type, sort_order, status, remark, deleted, owner_app_code, scope_kind)
SELECT 'di-job-tipper','personnel_job_type','TIPPER_OPERATOR','翻箱机操作员','success',3,'active','散料区移动式翻箱机与卸料室操作员',0,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_dict_item WHERE type_code = 'personnel_job_type' AND item_value = 'TIPPER_OPERATOR' AND deleted = 0);

INSERT INTO sys.sys_dict_item (id, type_code, item_value, item_label, tag_type, sort_order, status, remark, deleted, owner_app_code, scope_kind)
SELECT 'di-job-weigh','personnel_job_type','WEIGHBRIDGE_CLERK','司磅员','info',4,'active','汽车衡与轨道衡计量复磅员',0,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_dict_item WHERE type_code = 'personnel_job_type' AND item_value = 'WEIGHBRIDGE_CLERK' AND deleted = 0);

INSERT INTO sys.sys_dict_item (id, type_code, item_value, item_label, tag_type, sort_order, status, remark, deleted, owner_app_code, scope_kind)
SELECT 'di-job-safety','personnel_job_type','SAFETY_OFFICER','安全巡检员','warning',5,'active','现场电子围栏与清场安全员',0,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_dict_item WHERE type_code = 'personnel_job_type' AND item_value = 'SAFETY_OFFICER' AND deleted = 0);

INSERT INTO sys.sys_dict_item (id, type_code, item_value, item_label, tag_type, sort_order, status, remark, deleted, owner_app_code, scope_kind)
SELECT 'di-job-dispatch','personnel_job_type','DISPATCHER','现场调度员','danger',6,'active','工艺工单统筹派发与异常协调',0,'SYS','GLOBAL'
WHERE NOT EXISTS (SELECT 1 FROM sys.sys_dict_item WHERE type_code = 'personnel_job_type' AND item_value = 'DISPATCHER' AND deleted = 0);

COMMIT;
