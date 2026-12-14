-- ============================================================================
-- Project B V2.2 增量迁移 002：统一人员业务档案扩展（承接 PSMS 工单派发到人 + 安卓移动端 APP 闭环）
-- 目标库：IAM openGauss 6.0.x（PG 兼容），幂等可重入（兼容 openGauss 无 ADD COLUMN IF NOT EXISTS）
-- 原则：不改变现有 iam_user 字符串主键、密码哈希与历史账号语义，仅追加可空/默认扩展列
-- ============================================================================
BEGIN;

SET LOCAL search_path TO iam, public;

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='iam' AND table_name='iam_user' AND column_name='employee_no') THEN
    ALTER TABLE iam.iam_user ADD COLUMN employee_no VARCHAR(64);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='iam' AND table_name='iam_user' AND column_name='job_type') THEN
    ALTER TABLE iam.iam_user ADD COLUMN job_type VARCHAR(64);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='iam' AND table_name='iam_user' AND column_name='work_area') THEN
    ALTER TABLE iam.iam_user ADD COLUMN work_area VARCHAR(128);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='iam' AND table_name='iam_user' AND column_name='qualification_no') THEN
    ALTER TABLE iam.iam_user ADD COLUMN qualification_no VARCHAR(128);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='iam' AND table_name='iam_user' AND column_name='qualification_expire_at') THEN
    ALTER TABLE iam.iam_user ADD COLUMN qualification_expire_at DATE;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='iam' AND table_name='iam_user' AND column_name='duty_status') THEN
    ALTER TABLE iam.iam_user ADD COLUMN duty_status VARCHAR(24) NOT NULL DEFAULT 'ON_DUTY';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='iam' AND table_name='iam_user' AND column_name='dispatchable') THEN
    ALTER TABLE iam.iam_user ADD COLUMN dispatchable BOOLEAN NOT NULL DEFAULT FALSE;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='iam' AND table_name='iam_user' AND column_name='mobile_device_id') THEN
    ALTER TABLE iam.iam_user ADD COLUMN mobile_device_id VARCHAR(128);
  END IF;
END $$;

ALTER TABLE iam.iam_user DROP CONSTRAINT IF EXISTS ck_v22_iam_user_duty_status;
ALTER TABLE iam.iam_user ADD CONSTRAINT ck_v22_iam_user_duty_status
    CHECK (duty_status IN ('ON_DUTY', 'OFF_DUTY', 'LEAVE', 'SUSPENDED'));

CREATE UNIQUE INDEX IF NOT EXISTS uk_v22_iam_user_employee_no
    ON iam.iam_user (employee_no)
    WHERE deleted = 0 AND employee_no IS NOT NULL;

CREATE INDEX IF NOT EXISTS ix_v22_iam_user_dispatch_scope
    ON iam.iam_user (project_id, region_id, subsystem_code, dispatchable, duty_status)
    WHERE deleted = 0 AND status = 'active';

COMMENT ON COLUMN iam.iam_user.employee_no IS '人员工号（现场唯一，支持移动端工号登录与派单回执）';
COMMENT ON COLUMN iam.iam_user.job_type IS '一线岗位/工种类别（关联 SYS 字典 personnel_job_type）';
COMMENT ON COLUMN iam.iam_user.work_area IS '所属作业区或班组（如 粉煤灰卸料区/钢筋库A跨）';
COMMENT ON COLUMN iam.iam_user.qualification_no IS '特种设备作业证或安全资格证号';
COMMENT ON COLUMN iam.iam_user.qualification_expire_at IS '作业资质有效期';
COMMENT ON COLUMN iam.iam_user.duty_status IS '在岗状态：ON_DUTY/OFF_DUTY/LEAVE/SUSPENDED';
COMMENT ON COLUMN iam.iam_user.dispatchable IS '是否纳入 PSMS 一线可派单人员池';
COMMENT ON COLUMN iam.iam_user.mobile_device_id IS '最近绑定的安卓移动端终端标识';

COMMIT;
