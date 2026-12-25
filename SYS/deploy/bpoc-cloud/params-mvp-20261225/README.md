# SYS 五大业务系统统一参数配置 MVP 上线与回滚归档（2026-12-25）

## 1. 本次上线内容

### 后端（`SYS/backend`）
- `ConfigService.java`：
  - 新增 `subsystemEffectiveBundle(projectId, regionId, subsystemCode)` 与 `configVersion`（基于合并参数 `max(updated_at)` epoch ms），业务子系统通过 `subsystemCode` 拉取时按归属前缀 + 公共前缀（`monitor.` / `video.` / `ai.llm.` / `public.`）过滤，**剔除 `security.*` 与 `session.*`**，杜绝跨子系统参数串台。
  - `PROJECT` 级覆盖行若显式携带 `subsystem_code`，在合并时按查询的 `subsystemCode` 严格隔离；原有 `subsystem_code=NULL` 的通用项目行行为完全不变（**SCS 现有 `monitor.*` 拉取零改动回归通过**）。
  - 新增 `textarea` 类型（最多 4000 字符，供大模型提示词模板）；增加明文密钥硬防呆（拒绝键名含 `password`、或以 `apiKey`/`secretKey`/`accessKey` 结尾的非 `Ref` 键；拒绝在 `*apiKeyRef` 值里填入 `sk-...` 等密钥本体）。
  - 新增 `updateItemValueById(id, value)`；`upsertOverride` 支持“直接在 PROJECT 层新建的专属行”原地更新（不再报 404 `基础全局配置项不存在`）。
- `ConfigController.java`：
  - 新增 `GET /configs/business-params`（业务子系统只读拉取专口，支持登录会话或 `X-SSO-Service-Token`）；
  - 新增 `PUT /configs/item/{id}`（按行 ID 修改值，写操作仍要求 `@RequirePerm("sys:config:list:edit")` + 登录会话 CSRF）；
  - 保持原 `GET /configs/effective` 签名与默认返回完全兼容；
  - 删除审计日志增强：删除前读取参数键/中文名写入 `sys_operation_log`（不再只记随机 `cfg-` ID）。
- `SecurityConfig.java`：URL 白名单加入 `/configs/business-params`（否则 Spring Security 在进 Controller 前就会返回 401）。
- 参数种子 SQL：`SYS/backend/db/v23/001-business-parameters-seed.sql`（25 项标准参数，幂等 `INSERT ... WHERE NOT EXISTS`，不覆盖已有值，`owner_app_code` 保持 `'SYS'`）。
  - **已在线上整合库执行结果**：首次插入 23 项 + 后续补入 PSMS/EHMS 2 项，加上原有 18 行共 43 项 GLOBAL/PROJECT_C 参数（数据库现总计 43 行 `GLOBAL/PROJECT`，另有 1 行历史业务行共 44 行，实测无临时测试残留）。

### 前端（`SYS/src`）
- 在现有路由 `maintain/config`（菜单 `SYS:config`）内部升级 `ConfigView.vue`：
  - 新增“全部参数 / WMS 仓储 / SCS 安全 / PSMS 工艺 / EHMS 设备健康 / DTS 数字孪生 / 视频监控 / 大模型参数 / 平台基础与监测”分类 Tab 与关键字搜索；
  - 支持整数 min/max/precision 约束、下拉枚举、`string`/`textarea` 长提示词编辑；
  - 草稿按行 `id` 隔离（防止同 key 不同作用域覆盖行互相覆盖草稿），保存前全量本地预校验避免“半保存”；直接创建的 PROJECT 行用 `PUT /configs/item/{id}` 原地保存；
  - 支持一键“补全本类标准参数”（只补缺，不覆盖已有值）。
- 新增纯逻辑模块 `src/sys/configGrouping.ts` 与 node 单测 `SYS/tests/configGrouping.test.mjs`（5/5 PASS）。

### 顺带按雷文 2026-12-25 现场指令调整
- 雷文反馈：“`session.single` 互踢在开发阶段很不合理，其他负责人也需要测试，不能把他们踢掉。”
  - 已将整合库 `sys.sys_config` 中 `session.single` 从 `true` 改为 **`false`**（其余 `session.timeout=120`、`security.loginFailLock=5` 保留）。
  - 改前备份位于 node4 `/var/lib/pgsql/backups/session_single_off_20261225_101525/before.txt`。
  - 实测：两个独立客户端先后登录 `leiwen_platform_admin`，**两个会话 `/auth/me` 均 200 共存，不再互踢**（注意：主动点“退出登录”仍按设计注销该账号全部会话）。
  - 如未来交付现场需恢复单会话互踢：将该行 `config_value` 改回 `'true'` 即可（IAM `SecurityPolicyService` 约 30 秒缓存刷新后自动生效，无需重启）。

## 2. Harbor 只读约束下的无损上线方式（不碰 Harbor、不改只读根文件系统）

由于当前 Harbor `readonly.enabled=true`（不解锁只读），而 `sys` 镜像为 `readOnlyRootFilesystem: true` 且 fat jar 33MB 无法放入 1MiB ConfigMap，采用**精确类补丁 + 启动时合成 jar 到 Pod `/tmp`** 的方式上线：

- `ConfigMap/sys-param-mvp-code`（`binaryData`）：
  - `patcher.jar`：纯 JDK `java.util.zip` 实现的 `ZipPatcher`（源码见本目录 `ZipPatcher.java`，在 JDK 17 下编译；**绝不使用 zipfs**，因为 JDK 17 zipfs 对 fat jar 目录条目会抛 `ReadOnlyFileSystemException`，且嵌套 `BOOT-INF/lib/*.jar` 需保持 `STORED`）；
  - `patch-classes.zip`：仅包含基于线上运行中 jar 同源代码编译出的变更类（`ConfigService*`、`ConfigController`、`SecurityConfig`），约 25KB；
  - `run-mvp.sh`：启动脚本，合成 `/tmp/sys-backend-patched.jar` 后 `exec java -jar`。
- `Deployment/sys`：保持原镜像 `93642559...` 不变，`containers[0].command` 设为 `["/bin/sh", "/etc/sys-patch/run-mvp.sh"]`，挂载 `sys-param-mvp-code` 到 `/etc/sys-patch`；保留 `ports: [{name: http, containerPort: 20982}]` 与原有 env。
- `ConfigMap/sys-web-mvp-assets` + `Deployment/sys-web`：仅挂载新增/变更的 18 个 JS/CSS 资产（新旧并存约 166KB）、`index.html` 和 `default.conf`（`@sys_spa` 用 `rewrite ^ /index.html break; root /etc/sys-web-assets;` 返回新入口，其余大库从原镜像目录读取）。
- **`sys-browser-fixed` 纪律**：每次 `Deployment/sys` 滚动重启后，**必须把 `Endpoints/sys-browser-fixed` 重钉到新 Ready 且在 node4 的 SYS Pod IP**（本次最后钉在 `sys-7bd558db6c-z95tn` / `10.244.108.108:20982`）。SCS 等后端服务走 `Service/sys:20982`（两个 SYS Pod 均已新版，无需钉）。

## 3. 回滚方式

- 后端回滚（恢复原镜像原生启动，完全无损）：`kubectl -n bpoc-cloud rollout undo deploy/sys`（或把 `containers[0].command` 移除并移除 `sys-mvp-code` 挂载），完成后**立即重钉 `sys-browser-fixed`**。
- 前端回滚：`kubectl -n bpoc-cloud rollout undo deploy/sys-web`。
- 参数种子回滚（如确需移除预置键）：`DELETE FROM sys.sys_config WHERE id LIKE 'cfg-biz-0%' AND scope_kind='GLOBAL';`（注意只会删未改 id 的预置行，不影响用户自建参数）。

## 4. 实测验证证据

- 单元/集成测试（node6 实验室服务器 JDK 17 离线 Maven）：**53/53 PASS**（含 `SysParamMvpV23Test` 9 项、`BusinessParamsSecurityChainTest` 真实 Spring Security 链测试、`ConfigControllerAuditContractTest` 审计契约测试及全部原有测试）。
- 真实浏览器端到端（Edge + SOCKS5 隧道 + 统一门户 SSO 免登进入 SYS）：
  - 零密码进入 `/maintain/config`，五大业务系统 Tab、提示词 `textarea` 全部渲染正常；
  - 在 `PROJECT_B` + `WMS` 下新建临时参数 `wms.e2eMvpTempParam=TEMP_INIT_777`：带 `subsystemCode=WMS` 查询返回 `777`，带 `subsystemCode=SCS` 查询返回 `null`（**子系统隔离实测通过**）；
  - 改为 `TEMP_CHANGED_888` 点保存 → 库表变为 `888`，SCS 仍 `null`（**原地保存与隔离通过**）；
  - UI 点“恢复继承/删除” → 临时参数从库表彻底删除（`E2E_LEFTOVER_COUNT=0`），全程 `non200SysApi=[]`（0 个失败接口）；
  - `sys_operation_log` 完整记录 `add` / `edit` / `delete` 三种审计（均含参数键 `wms.e2eMvpTempParam` 和中文说明、`result=success`、`duration_ms` 约 100ms）。
- SCS 老接口回归：`PROJECT_B/SHEN_TIE` `monitor.heartbeat.intervalMs=5000`，`PROJECT_C/C_AREA_1` 覆盖值 `8000/20000/45000/1500` 均保持不变；无令牌调用 `business-params` 返回 401。
- 集群红线：`dts-api-0/1` 容器 ID 完全未变（RWO 卷未触碰），Harbor 保持只读。
