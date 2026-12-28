# WMS 2026-12-28 接入 SYS 动态 AI 密钥热同步与操作员权限闭环发布单

## 变更概述

1. **接入 SYS 动态 AI 密钥内部同步专口（15 秒轮询 + 刷新即时同步）**
   - `SysClient.java` 新增 `AiRuntime` 轮询与 `refreshAiRuntimeIfStale()`（2 秒防抖），调用 `GET /api/v1/sys/internal/ai-runtime?projectId=PROJECT_B&regionId=SHEN_TIE&subsystemCode=WMS&sinceVersion=<v>`，仅携带 `X-SSO-Service-Token`（不带 `Authorization` 或 `Cookie`）；`changed=false` 时复用已同步密钥，SYS 暂不可达时保持缓存（`CACHE`）不中断服务。
   - `AgentModelClient.java` 改为动态读取 `SysClient.aiRuntime()`，`version` 变化时自动重置熔断器并无重启切换密钥/模型/地址/超时；SYS 未配置或启动期不可达时自动回退至环境变量兜底（`ENV`）。
   - `AgentController.java` 的 `GET /api/v1/agent/status` 与 `GET /api/v1/agent/config` 返回实时 `source`、`version`、`updatedAt` 及脱敏尾号。
   - `AgentView.vue` 将模型服务来源标签更新为 `SYS 动态托管 · vN` / `SYS 缓存兜底 · vN` / `环境变量兜底`，点击右上角「刷新」可立即同步最新 SYS 配置。
2. **修复 `leiwen_wms_operator` 本地角色缺失 `agent:read` 权限**
   - 在整合库 `bpoc_integrated_v10` 为本地角色 `LW_WMS_OPERATOR`（`role_id=7`）补齐 `agent:read`（`permission_id=17`，不授 `agent:manage`），与 IAM 授予的 `WMS:warehouse-agent`（`VIEW`、`ADD`）完全对齐：操作员可查看智能体状态并发起对话，仍不可管理定时巡检或邮件重试。

## 镜像摘要（不可变 Digest）

- `wms` / `wms-sso-api`：`harbor.bpoc.internal/bpoc/wms-unified@sha256:0db4afb75738039140adb2cc2c69180c20d715fcbde1313890b1aec691210cca`
- `wms-web`：`harbor.bpoc.internal/bpoc/wms-web@sha256:7bb602ad418c669df22b654c576bf3e1e2ce7f18c2277fdb0a93acaf18ccb20f`（基于 `b2daa7a` 构建，完整保留筒仓/钢材设备健康演示与本次智能体 SYS 热同步界面）

## 回退命令

```bash
kubectl -n bpoc-cloud patch deploy wms --type=json --patch-file rollback-wms.json
kubectl -n bpoc-cloud patch deploy wms-sso-api --type=json --patch-file rollback-wms-sso-api.json
kubectl -n bpoc-cloud patch deploy wms-web --type=json --patch-file rollback-wms-web.json
```
