# SYS TaskID 操作日志汇聚 MVP 上线与回滚归档（2026-12-25）

## 1. 本次上线内容

对应第 26 次组会纪要 P50/P51/P71 与源头《远程返回的技术规格.docx》`1.6`（TaskID 定义）、`2.6`（幂等一致性）、`★2.5.2`（审计日志防篡改）：
**SYS 汇聚表 + 服务端写入/按 TaskID 查询与 CSV 导出接口 + 操作日志页 TaskID 时间轴查询与 DTS 三维回放免登深链**。

> 边界说明：本轮交付 **SYS 侧 TaskID 日志汇聚与检索**；DTS 三维纯动画回放**播放器**、DTS 自身交互埋点与各业务方业务埋点接入属于后续梯队，按契约逐步接入。

### 1.1 数据库（整合库 `bpoc_integrated_v10` 已生效）
- DDL 文件：`SYS/backend/db/v23/002-task-event-log-ddl.sql`（openGauss 6.0.6 兼容、幂等）。
- 正式表：`sys.sys_task_event_log`，属主 `bpoc_sys_owner`。
- 防篡改（`★2.5.2`）：
  - 应用账号 `bpoc_sys_app` 已 `REVOKE UPDATE, DELETE, TRUNCATE`，仅保留 `INSERT, SELECT`；
  - 触发器 `trg_task_event_immutable`（函数 `sys.reject_task_event_mutation()`）拦截任何 `UPDATE/DELETE`；
  - 每行含 `prev_hash` + `record_hash`（SHA-256 链式摘要，`client_event_id` 全局唯一幂等去重）。
- 当前正式表数据性质：**仅包含 SYS 自身真实参数修改审计自动桥接产生的审计记录（任务号 `SYS-CFG-<yyyyMMdd>`），零伪造测试数据**。
  测试期所有端到端写入测试均在隔离表 `sys_task_event_log_smoke` + 独立标签临时 Pod 上执行，测试结束后**冒烟表、临时 ConfigMap、临时 Pod 已全部删除**（实测 `SMOKE_TABLES_LEFT=0`）。

### 1.2 后端（`SYS/backend`）
- 新增包 `com.bdemo.sys.log.task`：
  - `TaskEventLogService`：
    - `ingestBatch()`：批量接收写入，`client_event_id` “先查存在性 + 捕获 `DuplicateKeyException`” 双保险幂等去重（不用 `ON CONFLICT`）；自动计算 `prev_hash`/`record_hash`；
    - `params` 深度脱敏：键名含 `password`/`token`/`secret`/`apikey` 等敏感子串一律剔除，字符串值超 500 字截断；
    - `queryTimeline()` / `queryTasks()`：非 global 登录会话强制叠加 `UserContext` 的 `projectId`/`regionId`/`subsystemCode` 范围过滤（服务端强制，前端传参不能越权放大范围）；
    - `recordSysConfigAudit()`：供参数审计桥接调用。
  - `TaskEventLogController`（挂载在 `/logs/task-events`，天然匹配 `ContextActionInterceptor` 的 `SYS:logs` 菜单白名单）：
    - `POST /api/v1/sys/logs/task-events`：上报接口，支持 `X-SSO-Service-Token` 机器令牌或已登录会话（非全局登录用户强制绑定其自身 `subsystemCode`）；未带凭据返回 **401**；
    - `GET /api/v1/sys/logs/task-events/tasks`：任务索引聚合查询（`stepCount`/`startedAt`/`lastEventAt`/`hasException` 等）；
    - `GET /api/v1/sys/logs/task-events/tasks/{taskId}/timeline`：按时间升序返回全流程步骤；
    - `GET /api/v1/sys/logs/task-events/tasks/{taskId}/export`：导出 UTF-8 BOM CSV（带公式注入 `= + - @` 前缀转义），并写入导出操作审计 `sys_operation_log`；
    - 读取权限：登录会话需 `sys:log:list:view` 或超管；机器调用需有效 `X-SSO-Service-Token`。
- `SecurityConfig.java`：Spring Security URL 白名单增加 `/logs/task-events`、`/logs/task-events/**`（鉴权由 Controller 内部严格区分服务令牌与登录会话权限执行，未带凭据仍 401）。
- `ConfigController.java`：SYS 自身参数变更（`add` / `override` / `edit` / `delete` / `group-save`）在写 `sys_operation_log` 的同时，**自动桥接写入 `sys_task_event_log`**（`actionType=BIZ_STEP`、`taskId=SYS-CFG-<日期>`、继承 trace/session 标识、自动脱敏），使 `★2.5.2` 参数修改审计在平台上开箱即可演示全流程追溯；桥接异常被隔离捕获，不影响参数主事务。`group-save` 摘要含本次更新的具体参数键列表（超 160 字截断）。

### 1.3 前端（`SYS/src`）
- 在现有路由 `maintain/logs`（菜单 `SYS:logs`）`LogView.vue` 顶部新增「**按 TaskID 全流程追溯与纯动画复现联查**」卡片与右侧时间轴抽屉（**不新增路由菜单**，避免侧栏路由白名单与菜单权限拦截）：
  - 支持按 `TaskID`、项目、子系统（PSMS/WMS/SCS/EHMS/DTS）检索，及「拉取可回放任务列表」一键浏览索引；
  - 时间轴展示步骤总数、正常/含异常标识、时间跨度、数据源、动作类型中文标签（业务步骤/界面点击/异常告警/权限认证）与状态色；
  - 「去 DTS 三维回放」按钮：`src/sys/taskTimeline.ts` 的 `buildDtsReplaySsoUrl()` 生成统一 SSO 免登深链 `https://dts.bpoc.internal/sso/start?page=DTS:home&next=/dts/?taskId=...&replay=1&projectId=...`（同源相对 `next`，不携带 token/password 参数；DTS 播放器上线后即可直接消费）；
  - 「导出 CSV」按钮：调后端 CSV 接口下载，带操作审计。
- 新增 `src/sys/taskTimeline.ts` 纯函数模块与单测 `SYS/tests/taskTimeline.test.mjs`（5 项，连同 `configGrouping.test.mjs` 共 10/10 PASS），`types.ts`/`api/sys.ts` 补充 `TaskEventItem`、`TaskSummaryItem` 与接口封装。

## 2. Harbor 只读约束下的上线方式（与 params-mvp 同一套无损补丁机制）

- **Harbor 保持只读未解锁**，线上基础镜像 `/app/sys-backend.jar` 未改，`readOnlyRootFilesystem` 未改。
- `Deployment/sys` 仍以 `/bin/sh /etc/sys-patch/run-mvp.sh` 启动：用 `ConfigMap/sys-param-mvp-code` 中的 `patcher.jar`（`ZipPatcher`）把 `patch-classes.zip` 合成到 Pod 本地 `/tmp/sys-backend-patched.jar` 后 `exec java -jar`（`maxUnavailable=1, maxSurge=0` 滚动）。
- 本目录归档的 `cm-sys-param-mvp-code.json` 即**线上当前生效的完整 ConfigMap 快照**（含 `patch-classes.zip` / `patcher.jar` / `run-mvp.sh` 的 base64 `binaryData`），其 `patch-classes.zip` 含 10 个类文件 + `log/task/`、`log/task/dto/` 两个目录条目（覆盖参数 MVP + TaskID 日志全部改动类）。
  - 其中 `ConfigController.class`（含 `group-save` 摘要参数键优化）SHA-256 = `db7101966eee9601227107a18b36b3a48b306d0ef9bd70e048527e4215344ab9`（13387 字节），已在两个 SYS Pod 启动日志中确认 `[ZipPatcher] applied 10 entries`。
- `cm-sys-web-mvp-assets.json`、`deploy-sys.json`、`deploy-sys-web.json` 为本次上线后从集群实时导出并剥离服务端运行时字段（uid/resourceVersion/managedFields/status 等）的归档清单。
- 前端入口链（已核验）：`/maintain/logs` 返回 `index-DvuQX-d8.js` → 引用 `LogView-O-BBm75e.js`（含「按 TaskID 全流程追溯」卡片）。
- **`sys-browser-fixed` 纪律**：每次 `Deployment/sys` 滚动后必须重钉 `Endpoints/sys-browser-fixed` 指向 Ready 且在 `bpoc-node4` 的 SYS Pod（本次最后钉在 `sys-fc9b6864c-8trfh` / `10.244.108.102:20982`）。
- **防回退提醒**：后续若有人用干净镜像 YAML 直接 `apply` 覆盖 `Deployment/sys` 而不保留 `/etc/sys-patch`（`sys-mvp-code`）挂载与 `run-mvp.sh` 启动命令，参数 MVP 与 TaskID 日志接口都会退回旧版；Harbor 开放写入窗口后应打正式镜像合并。

## 3. 回滚方式

1. 回滚本次 `group-save` 摘要热更（仅退回摘要文本，保留 TaskID 日志全部功能）：
   - 用节点4 备份目录 `/var/lib/pgsql/backups/sys_tasklog_group_save_hotfix_20261225_111128/` 中的 `cm-sys-param-mvp-code.json` 或 `patch-classes.zip.orig` 恢复 `ConfigMap/sys-param-mvp-code` 的 `patch-classes.zip`；
   - `kubectl --kubeconfig /etc/kubernetes/admin.conf -n bpoc-cloud rollout restart deploy/sys` 并等 `rollout status` 完成；
   - **重钉 `Endpoints/sys-browser-fixed`** 到新 Ready 的 node4 SYS Pod。
2. 完整回滚 TaskID 日志后端改动（同时会退回参数 MVP 增量，谨慎）：恢复 `/var/lib/pgsql/backups/sys_tasklog_mvp_k8s_20261225_105150/` 备份前的部署；或移除 `Deployment/sys` 的 `sys-mvp-code` 挂载与 `command` 覆盖恢复原镜像启动后重钉 `sys-browser-fixed`。
3. 前端回滚：`kubectl --kubeconfig /etc/kubernetes/admin.conf -n bpoc-cloud rollout undo deploy/sys-web`（不影响后端接口）。
4. 数据库表 `sys.sys_task_event_log` 为不可篡改审计表，**上线运行后严禁 DROP/TRUNCATE/DELETE**；如业务确认废弃，只能由属主管理员按合规审批处置。

## 4. 验证证据汇总（2026-12-25）

- **后端单元与安全链测试（node6 实验室服务器 JDK 17 + Maven 3.9.16 离线仓库）**：**59/59 PASS**（新增 `TaskEventLogServiceTest` 5 项、`TaskEventLogSecurityChainTest` 1 项及参数桥接测试，连同原有参数 MVP 与回归测试全部通过；0 Failures / 0 Errors）。
- **隔离表端到端冒烟（已完成并清理）**：在隔离表 `sys_task_event_log_smoke` + 临时 Pod 实测：无 Token 写/读 401、批量写入 5 步成功、重复上报 `inserted=0, duplicated=5` 幂等去重、敏感字段脱敏不泄漏、任务索引聚合、CSV 导出正常、防篡改触发器拦截 UPDATE/DELETE；测后冒烟表/ConfigMap/Pod 全部清理（终检 `SMOKE_TABLES_LEFT=0`）。
- **前端测试**：`node --test tests/taskTimeline.test.mjs tests/configGrouping.test.mjs` **10/10 PASS**；`npm run typecheck`（`vue-tsc --noEmit`）与 `vite build` 0 报错。
- **真实浏览器 E2E（本机 Edge + 内网 SOCKS5 隧道 `127.0.0.1:13480`，统一门户 SSO 免登，0 个非 200 接口）**：
  - 在「系统配置」UI 创建并修改演示参数 `wms.traceBridgeDemo`（100 → 150 保存本组），随后在「操作日志」页检索 `SYS-CFG-20261225` 拉出时间轴抽屉、步骤卡片渲染、「去 DTS 三维回放」「导出 CSV」按钮均在，并通过 UI 按钮真实下载 CSV（`Task轨迹_SYS-CFG-20261225.csv`，含 `wms.traceBridgeDemo` 行）；
  - `group-save` 热更后最新一步摘要实测为 **`保存「仓储参数(WMS)」分组参数，更新 1 项：wms.traceBridgeDemo`**（参数键已带）；
  - 测试后演示参数已通过正式 API 删除，实测 `sys_config` 中 `wms.traceBridgeDemo` 残留 **0**（`DEMO_CONFIG_LEFT|0`）；`sys_task_event_log` 中保留的 9 行全部是真实发生的参数新增/修改/删除审计事件（不可篡改审计链要求保留，非脏数据）。
- **数据库只读终检（整合库主节点，`IS_STANDBY=f`）**：
  - `has_table_privilege('bpoc_sys_app', 'sys.sys_task_event_log', INSERT/SELECT/UPDATE/DELETE)` = `t | t | f | f`；
  - 防篡改触发器数量 `1`，表属主 `bpoc_sys_owner`。
- **集群与红线核验**：
  - HAProxy VIP 经服务令牌访问 `/api/v1/sys/logs/task-events/tasks` 返回 `{"code":0,...}`，匿名访问返回 **401**；
  - `dts-api-0`、`dts-api-1` Pod UID 全程未变（未触碰 `dts-api` 与 RWO PVC），Harbor 保持只读。
