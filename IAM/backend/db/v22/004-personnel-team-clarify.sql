-- ============================================================================
-- Project B V2.2 增量迁移 004（IAM）：澄清作业区与组织班组分离语义，并为班组派单筛选补充组合索引
-- 背景：PSMS 派单确认（2026-12-23）指出原 work_area 注释「所属作业区或班组」存在歧义，一个作业区下可有多个班组。
-- 口径：workArea 专指作业区；班组使用 iam_user.group_code / group_name（由 iam_org 四级 group 节点维护），
--       目录 GET /api/v1/iam/directory/personnel 与移动端 personnelProfile 同步返回 teamId(=group_code) 与 teamName(=group_name)。
-- 兼容性：本脚本不新增/修改任何列类型或数据（0 业务数据写入），仅幂等更新注释与新增可选索引；未执行亦可正常读取 teamId/teamName。
-- 适用引擎：PostgreSQL 17 / openGauss 6.0.x（PG 兼容），幂等可重入
-- ============================================================================
BEGIN;

COMMENT ON COLUMN iam.iam_user.work_area IS '所属作业区（独立于组织班组，如 粉煤灰卸料区/钢筋库交接区；班组请使用 teamId/teamName）';
COMMENT ON COLUMN iam.iam_user.group_code IS '所属班组编码（对应 iam_org 四级 group 节点 org_code，接口以 teamId 返回）';
COMMENT ON COLUMN iam.iam_user.group_name IS '所属班组名称（对应 iam_org 四级 group 节点名称，接口以 teamName 返回）';

CREATE INDEX IF NOT EXISTS ix_v22_iam_user_team_dispatch
    ON iam.iam_user (project_id, region_id, group_code, job_type, duty_status, dispatchable)
    WHERE deleted = 0 AND status = 'active';

COMMIT;
