# 04-DTS-数字孪生-回传单

> 对应任务书：`04-DTS-数字孪生.md`（数字孪生系统 DTS ↔ 工艺管理系统 S1 / PSMS）
> 依据：《需求部分-v1.0》 · SYS-I-10/14 · GYE053、GYE073
> 交付方：数字孪生系统（DTS / S5）负责人 雷文
> 接收方：工艺管理系统（PSMS / S1）负责人 李润泽
> 生成日期：2026-12-22

---

## 一、接口编号与结论

> 说明：严格遵守任务书“仅有模拟响应或 HTTP 成功码时不得标为双端通过”的红线，当前 S1 跨机联调只读网关地址与 `GY_DTS_READ_TOKEN` 尚未下发，本侧已完成全部正式源码开发、配置样例、自动化契约测试及全栈无头浏览器端到端自测，现统一标注为 **`本侧测试通过`**，待双方接入同一隔离环境后执行双端真实联调并升级结论。

| 接口编号 | 对应规范/方向 | 本侧结论 | 简要说明 |
| --- | --- | --- | --- |
| **EXT_PSMS_PLN** | SYS-I-10 · GYE053 · DTS → S1 `GET /api/v1/process/plans` | **本侧测试通过** | 已完成独立只读适配器、服务端 Bearer 凭据透传、`?taskId=` 透传、与执行接口外层 `revision` 强一致校验及按 `taskId` 合并；待接入 S1 实测地址双端验证。 |
| **EXT_PSMS_PRC** | SYS-I-10 · GYE053 · DTS → S1 `GET /api/v1/process/executions` | **本侧测试通过** | 已完成工序记录读取、在途/已归档按 `status` 分栏、工艺完成量/仓储收货量/工序百分比三项独立展示、空字段诚实标“暂无数据”、3 秒自动轮询、防旧请求覆盖及不可达保留上次完整快照（禁切模拟值）。 |
| **EXT_PSMS_LNK** | SYS-I-14 · GYE073 · DTS → S1 任务深链跳转 | **本侧测试通过** | 已按 `{工艺页面基址}/process/records?taskId=<编码后真实ID>&from=dts` 实现新标签页隔离跳转（`target="_blank" rel="noopener noreferrer"`），无有效 `taskId` 禁止静默跳转，URL 严格零令牌。 |
| **EXT_BIZ_LNK** | SYS-I-14 · GYE073 · DTS → S1 工艺异常 / S2 仓储异常分流跳转 | **本侧测试通过** | 工艺异常按 `{工艺页面基址}/process/exceptions?exceptionId=<编码后真实ID>&from=dts` 新标签页跳转；仓储异常按归属分流转仓储系统，绝不拼工艺链接；多异常逐条展示各自异常号。 |

---

## 二、本侧版本、改动文件、运行及测试命令、实际结果、关闭开关或回滚步骤

### 2.1 本侧代码版本与改动文件

- **本侧代码库与版本**：`D:/智慧仓储项目/dt-system`（DTS S5 V6.2 基线 + PSMS 只读标准对接合入，未改动 S1/S2/S3/S4 源码，未直连工艺库，保留原有三维场景、样式及 S2/S3/S4 入口）
- **新增文件**：
  1. `deploy/psms_readonly_adapter.py`：S1 工艺只读适配器（限定两条 GET 路径、服务端读取环境变量与 `GY_DTS_READ_TOKEN`、外层 `revision` 一致性校核与重试、按 `taskId` 合并、异常归属识别、上次完整快照保留、项目/区域校验及 `5193` 副本端口拦截）
  2. `deploy/dts-readonly.env.example`：服务端环境变量脱敏配置样例（不含任何真实令牌或密码）
  3. `deploy/test_psms_readonly_adapter.py`：后端契约与全场景自动化测试（9 项用例）
  4. `apps/admin/src/services/psmsProcessClient.ts`：前端只读轮询客户端、纯函数合并器、乱序防覆盖、精准深链构造及仓储异常隔离模块
  5. `apps/admin/src/components/PsmsProcessProgressPanel.vue`：可独立迁移的“作业进度”Vue 3 组件（在途/已归档分栏、三项进度分列、诚实空值、数据过期横幅、工艺/仓储异常分流跳转）
  6. `apps/admin/tests/psmsProcessClient.test.mjs`：前端客户端契约单测（Node v24 原生执行，5 项用例）
  7. `apps/admin/tests/e2e_psms_progress.cjs`：全栈无头浏览器端到端验证脚本（Mock S1 + 真实 `dts_readonly_server.py` + 生产构建 `dist` + Headless Edge）
- **修改文件**：
  1. `deploy/dts_readonly_server.py`：接入 `PsmsReadonlyAdapter`，新增 `GET /api/v1/dts/process/plans`、`/api/v1/dts/process/executions`、`/api/v1/dts/process/progress`，保持所有非 GET 返回 `405 READONLY_SYSTEM`
  2. `apps/admin/src/services/dtsDataService.ts`：将 `buildPsmsTaskUrl` / `buildPsmsExceptionUrl` / `buildPsmsAlertUrl` 统一对齐至 `/process/records?taskId=...&from=dts` 与 `/process/exceptions?exceptionId=...&from=dts`
  3. `apps/admin/src/views/HomeView.vue`：在“作业进度”面板（右下角 `phase6-panel` 与左侧 `F-D07 真实节点`）合入 `PsmsProcessProgressPanel` 与 `PsmsProcessPoller` 生命周期（挂载自启、区域切换原子清空、卸载停止轮询，不推断未绑定设备位置）
  4. `apps/admin/.env.example`：补充 `VITE_URL_S1` 与 `VITE_PSMS_REFRESH_MS` 示例（显式注明严禁在前端写入服务凭据）
  5. `apps/admin/package.json`：新增 `"test": "node --test tests/psmsProcessClient.test.mjs"` 脚本
- **数据库迁移**：无需新增或变更任何数据库表结构（零 DDL 迁移）。

### 2.2 运行及测试命令与实际结果

| 验证项 | 执行命令 | 实际结果 |
| --- | --- | --- |
| Python 语法检查 | `python -m py_compile deploy/psms_readonly_adapter.py deploy/dts_readonly_server.py` | **PASS**（退出码 0） |
| 后端契约与全场景集成测试 | `python -m unittest discover -s deploy -p "test_psms_readonly_adapter.py" -v` | **9/9 PASS**（耗时 4.03s，覆盖 Bearer 鉴权、零令牌泄露、405 防写、新单→推进→挂起→归档、revision 瞬时/持续不一致、空列表、403、超时、WMS 异常隔离、区域隔离、5193 防护、开关关闭） |
| 前端客户端契约单测 | `cd apps/admin && pnpm test` | **5/5 PASS**（耗时 154ms，覆盖 taskId 合并、revision 拒合、精准深链与 WMS 隔离、乱序旧请求丢弃、卸载 abort 停轮询、403/超时保留快照） |
| TypeScript 全量类型检查 | `cd apps/admin && pnpm typecheck` | **PASS**（0 错误） |
| 前端生产构建 | `cd apps/admin && pnpm build` | **PASS**（`vue-tsc -b && vite build`，3716 模块打包通过，0 报错） |
| 全栈无头浏览器端到端自测 | `cd apps/admin && node tests/e2e_psms_progress.cjs` | **5/5 CHECKS PASS**（`browserReqs=477`，`s1GETs=14`，`s1Writes=0`，`tokenLeaks=0`；实测 rev 62→63→64 无刷自动更新、工艺/仓储异常深链分流、403 过期横幅保留 rev:64 快照且零回退模拟值） |

### 2.3 关闭开关与回滚步骤

- **一键关闭开关（推荐，无需回滚代码）**：在服务端受限 env 中设置 `DTS_PSMS_ENABLED=0` 并重启 `dts_readonly_server.py`。关闭后 `/api/v1/dts/process/*` 立即返回 `enabled: false, errorCode: "PSMS_DISABLED"`，停止向 S1 发起任何上游请求，不影响三维场景、F-D06 模拟演示及 S2/S3/S4 数据入口。
- **代码回滚步骤**：恢复 `deploy/dts_readonly_server.py`、`apps/admin/src/views/HomeView.vue`、`apps/admin/src/services/dtsDataService.ts` 至本次合入前版本，移除上述新增文件并重新执行 `pnpm build` 即可无损回滚（无数据库迁移回滚项）。

---

## 三、调用方向、可达测试地址或配置名、方法或主题、认证申请方式与授权范围

### 3.1 正式页面入口与刷新频率（给 S1 配合项）

- **DTS 正式页面入口**：`{DTS站点基址}/dts/`（同源路径部署；支持 `?mode=realtime_readonly&panel=stock` 直开右侧“作业进度”面板，或 `?taskId=<工单号>` 定位对应工单）。
- **本侧采用刷新间隔**：默认 **`3000 ms`（3 秒）**，由服务端 `DTS_PSMS_REFRESH_MS` 统一下发给前端（前端可选配 `VITE_PSMS_REFRESH_MS` 覆盖，联调确认后可零代码调整）。

### 3.2 调用方向、端点与配置名

| 接口编号 | 调用方向 | 方法 | 服务端配置名 / 路径 | 说明 |
| --- | --- | --- | --- | --- |
| EXT_PSMS_PLN | DTS 后端 → S1 后端 | `GET` | `{DTS_PSMS_BASE_URL}{DTS_PSMS_PLANS_PATH}`（默认 `/api/v1/process/plans`，支持 `?taskId=`） | 禁止使用 5193 孪生副本端口；跨机使用双方批准的 S1 联调地址 |
| EXT_PSMS_PRC | DTS 后端 → S1 后端 | `GET` | `{DTS_PSMS_BASE_URL}{DTS_PSMS_EXECUTIONS_PATH}`（默认 `/api/v1/process/executions`，支持 `?taskId=`） | 绝不调用 `POST /process-data` 或任何写接口 |
| DTS 内部只读聚合 | 浏览器 → DTS 后端 | `GET` | `/api/v1/dts/process/progress`（另提供只读代理 `/plans`、`/executions`，支持 `?regionId=&projectId=&taskId=`） | 浏览器经 DTS 自有会话访问，严禁返回或传递 `GY_DTS_READ_TOKEN`；非 GET 一律 `405` |
| EXT_PSMS_LNK | 浏览器新标签页 → S1 前端 | `GET`（导航） | `{DTS_PSMS_PAGE_BASE_URL}/process/records?taskId=<encoded>&from=dts` | `target="_blank" rel="noopener noreferrer"`，S1 自行执行身份鉴权 |
| EXT_BIZ_LNK | 浏览器新标签页 → S1/S2 前端 | `GET`（导航） | 工艺异常：`{DTS_PSMS_PAGE_BASE_URL}/process/exceptions?exceptionId=<encoded>&from=dts`；仓储异常：`{VITE_URL_S2}?exceptionId=<encoded>&locationCode=<encoded>&from=dts` | 严格按异常归属分流，仓储异常不拼工艺链接 |

### 3.3 认证申请方式与授权范围

- **DTS → S1 服务端认证**：由 S1（李润泽侧）签发隔离环境专用只读服务凭据，线下受限通道交付 DTS 负责人写入服务端 env 变量 `GY_DTS_READ_TOKEN`（`chmod 600`，严禁入库/入日志/发浏览器）。DTS 后端通过 `Authorization: Bearer <GY_DTS_READ_TOKEN>` 访问上述两条 GET 接口。
- **浏览器 → DTS 认证与授权范围**：沿用 DTS 所属统一门户/IAM 会话权限（服务端支持 `DTS_REQUIRE_CLIENT_AUTH=1` 强制校验身份头/Cookie）；强制校验 `DTS_PROJECT_ID=PROJECT_B` 与 `DTS_ALLOWED_REGIONS=SHEN_TIE,XIZANG_TIE,WUHAN_TIE`，非授权项目/区域返回 `403`，非基线隔离区返回空集不串数。

---

## 四、请求与响应样例、字段类型与必填项、时间单位、枚举、错误码、重复及超时处理

### 4.1 脱敏请求与响应样例

#### (1) `EXT_PSMS_PLN` — `GET /api/v1/process/plans`（DTS 代理 `/api/v1/dts/process/plans?regionId=SHEN_TIE`）

```json
{
  "ok": true,
  "enabled": true,
  "regionId": "SHEN_TIE",
  "regionIsolated": false,
  "upstreamStatus": 200,
  "revision": 62,
  "stale": false,
  "lastSuccessAt": "2026-12-22T09:20:03+08:00",
  "refreshIntervalMs": 3000,
  "psmsPageBaseUrl": "https://psms.bpoc.internal",
  "data": [
    {
      "taskId": "TL-GY000101",
      "planId": "PLN-A",
      "version": "v2.3",
      "lineId": "L-01",
      "route": "货3线->07跨钢筋库",
      "cargo": "螺纹钢",
      "spec": "HRB400E Φ20",
      "plannedQty": 20,
      "unit": "捆",
      "area": "钢材区",
      "startAt": "2026-12-22T09:00:00+08:00",
      "endAt": "2026-12-22T11:30:00+08:00"
    }
  ]
}
```

#### (2) `EXT_PSMS_PRC` — `GET /api/v1/process/executions`（DTS 代理 `/api/v1/dts/process/executions?regionId=SHEN_TIE`）

```json
{
  "ok": true,
  "enabled": true,
  "regionId": "SHEN_TIE",
  "regionIsolated": false,
  "upstreamStatus": 200,
  "revision": 62,
  "stale": false,
  "lastSuccessAt": "2026-12-22T09:20:03+08:00",
  "refreshIntervalMs": 3000,
  "psmsPageBaseUrl": "https://psms.bpoc.internal",
  "data": [
    {
      "taskId": "TL-GY000101",
      "version": 16,
      "stage": "结果反馈",
      "step": 4,
      "node": "仓储实收",
      "status": "等待仓储",
      "progress": 64,
      "completedQty": 12,
      "receivedQty": 5,
      "unit": "捆",
      "device": "CR-02",
      "workPosition": "07跨交接区",
      "location": "钢材库07跨",
      "track": "货3线",
      "storage": "REBAR-BAY-07",
      "waitReason": "等待仓储实收回执，已收 5 捆",
      "blocked": false,
      "exceptionId": null,
      "exception": null,
      "updatedAt": "2026-12-22T09:20:00+08:00"
    }
  ]
}
```

#### (3) DTS 一致性合并快照响应 — `GET /api/v1/dts/process/progress?regionId=SHEN_TIE`

```json
{
  "ok": true,
  "enabled": true,
  "source": "LIVE_S1_PSMS",
  "projectId": "PROJECT_B",
  "regionId": "SHEN_TIE",
  "regionIsolated": false,
  "revision": 62,
  "stale": false,
  "lastSuccessAt": "2026-12-22T09:20:03+08:00",
  "refreshIntervalMs": 3000,
  "psmsPageBaseUrl": "https://psms.bpoc.internal",
  "upstreamStatus": 200,
  "attempts": 1,
  "errorCode": "",
  "errorMessage": "",
  "counts": { "total": 1, "active": 1, "archived": 0, "blocked": 0, "withException": 0 },
  "items": [
    {
      "taskId": "TL-GY000101",
      "hasPlan": true,
      "hasExecution": true,
      "planId": "PLN-A",
      "planVersion": "v2.3",
      "executionVersion": 16,
      "cargo": "螺纹钢",
      "spec": "HRB400E Φ20",
      "plannedQty": 20,
      "stage": "结果反馈",
      "step": 4,
      "node": "仓储实收",
      "status": "等待仓储",
      "isArchived": false,
      "progress": 64,
      "completedQty": 12,
      "receivedQty": 5,
      "unit": "捆",
      "device": "CR-02",
      "workPosition": "07跨交接区",
      "location": "钢材库07跨",
      "track": "货3线",
      "storage": "REBAR-BAY-07",
      "waitReason": "等待仓储实收回执，已收 5 捆",
      "blocked": false,
      "exceptionId": null,
      "exception": null,
      "exceptionOwner": null,
      "updatedAt": "2026-12-22T09:20:00+08:00"
    }
  ]
}
```

#### (4) 跳转 URL 脱敏样例（`EXT_PSMS_LNK` / `EXT_BIZ_LNK`）

- **任务跳转**：`https://psms.bpoc.internal/process/records?taskId=TL-GY000101&from=dts`
- **工艺异常跳转**：`https://psms.bpoc.internal/process/exceptions?exceptionId=YC-TEST-01&from=dts`
- **仓储异常分流跳转（不拼工艺链接）**：`https://wms.bpoc.internal/?exceptionId=WMS-EX-09&locationCode=REBAR-BAY-07&taskId=TL-GY000102&from=dts`

### 4.2 字段类型、必填项、时间单位、枚举与错误码

- **外层必填字段**：`revision`（`integer`，非布尔，两接口必须相等方合并）、`data`（`array`）。
- **计划侧字段（`plans`）**：`taskId`（`string`，**必填**，唯一关联主键）、`planId`（`string|null`）、`version`（`string|null`，映射为 `planVersion`）、`lineId` / `route` / `cargo` / `spec` / `unit` / `area`（`string|null`）、`plannedQty`（`number|null`）、`startAt` / `endAt`（ISO-8601 `string|null`）。
- **执行侧字段（`executions`）**：`taskId`（`string`，**必填**）、`version`（`integer|null`，映射为 `executionVersion`）、`stage` / `node` / `status` / `unit` / `device` / `workPosition` / `location` / `track` / `storage` / `waitReason` / `exceptionId`（`string|null`）、`step` / `progress` / `completedQty` / `receivedQty`（`number|null`，三项严格分列展示，缺失展示“暂无数据”）、`blocked`（`boolean|null`）、`exception`（`string|object|array|null`）、`updatedAt`（ISO-8601 `string|null`）。
- **时间与周期单位**：所有时间戳采用 ISO-8601 带时区格式（如 `2026-12-22T09:20:00+08:00`）；`DTS_PSMS_REFRESH_MS` 单位为毫秒（默认 `3000`）；`DTS_PSMS_TIMEOUT_SEC` 单位为秒（默认 `4.0`）。
- **状态归档枚举（`isArchived=true`）**：`已归档` / `归档` / `已完成` / `完成` / `已关闭` / `已取消` / `ARCHIVED` / `COMPLETED` / `DONE` / `CLOSED` / `CANCELLED`；其余活动状态归入在途分栏。
- **错误码规范**：
  - `READONLY_SYSTEM`（HTTP `405`）：拒绝任意非 GET 写方法；
  - `DTS_AUTH_REQUIRED`（HTTP `401`）/ `PROJECT_SCOPE_FORBIDDEN` / `REGION_SCOPE_FORBIDDEN`（HTTP `403`）：DTS 侧身份/项目/区域越权拦截；
  - `UPSTREAM_FORBIDDEN`（上游 `403`）/ `UPSTREAM_UNAUTHORIZED`（上游 `401`）/ `UPSTREAM_TIMEOUT` / `UPSTREAM_UNREACHABLE` / `REVISION_MISMATCH` / `INVALID_PAYLOAD` / `INVALID_UPSTREAM_PORT` / `PSMS_DISABLED`。
- **重复、乱序、快照不一致与超时处理**：
  - **快照不一致**：若 `plans.revision !== executions.revision`，服务端最多自动重读 `DTS_PSMS_SNAPSHOT_MAX_RETRIES=2` 次（间隔 40ms）；仍不一致则返回 `ok:false, stale:true, errorCode:"REVISION_MISMATCH"` 并保留上次完整快照。
  - **乱序覆盖防护**：前端 `PsmsProcessPoller` 维护单调递增 `requestSeq`，旧请求晚于新请求返回时直接丢弃；组件卸载调用 `stop()` 立即清理定时器并 `AbortController.abort()` 中止在途请求。
  - **超时/403/不可达**：保留上次完整快照并展示“数据已过期”横幅与 `lastSuccessAt`，**严禁自动切回模拟值**；空列表（`data: []` 且 `revision` 一致）诚实展示空态，不切回模拟值。

---

## 五、测试业务号、事件或版本、发生时间、本侧凭据、S1 对应记录、失败与重试证据

> 注：以下为**本侧隔离自测（含模拟 S1 鉴权桩 + 真实 DTS 网关 + 生产构建无头 Edge）**实际执行记录；真实 S1 业务单号与 S1 侧记录将在双端真实联调时补录。

- **隔离自测业务号与版本轨迹**：
  - 后端单测生命周期样例：`TL-LIFE-01`（`PLN-LIFE-01` / `v1.0`），演进轨迹 `rev:100`（仅计划）→ `rev:101`（挂起 + `YC-TEST-01`，`execVersion=5`）→ `rev:102`（已归档，`execVersion=9`）。
  - 全栈无头 Edge E2E 样例：`TL-GY000101`（`PLN-A` / `v2.3`）与 `TL-GY000102`（`PLN-B` / `v1.0`），发生时间 `2026-12-22T08:55:03+08:00`，演进轨迹 `rev:62`（等待仓储 `64% / 12 捆 / 5 捆`，`TL-GY000102` 空字段标“暂无数据”）→ `rev:63`（自动无刷更新为挂起 + 工艺异常 `YC-TEST-01` 与仓储异常 `WMS-EX-09`）→ `rev:64`（自动归档至“已归档 (1)”页签）。
- **本侧凭据核验**：测试采用一次性内存占位凭据注入进程环境变量 `GY_DTS_READ_TOKEN`，全量校验 477 条浏览器网络请求、所有响应体及错误文案 **0 凭据泄露**，上游收到 `14` 次合法 Bearer GET、`0` 次写请求。
- **S1 对应记录**：**尚未执行双端真实联调**（待 S1 提供联调地址与测试凭据后，使用同一笔 S1 新建测试单双端核对并补录）。
- **失败与重试证据**：
  - `test_05` 验证瞬时 `revision` 不一致（`plans.rev=62` vs `execs.rev=63`）在第 2 次重读自动恢复成功（`attempts=2, ok=true`）；持续不一致（`64 vs 65`）触发 `REVISION_MISMATCH` 且完整保留 `rev=63` 快照。
  - `test_07` 与 E2E `[D]` 验证上游令牌失效返回 `403`（`UPSTREAM_FORBIDDEN`）及超时（`1.2s > 0.8s` 触发 `UPSTREAM_TIMEOUT`）均保留上次完整快照与 `lastSuccessAt`，页面弹出过期提示，零模拟数据回退。

---

## 六、待确认事项、需哪一方改哪个接口、下一次联测操作

### 6.1 待与 S1（李润泽侧）确认事项

1. **联调地址与凭据交付（需 S1 提供）**：请提供跨机联调获准的 S1 只读服务地址（配置至 `DTS_PSMS_BASE_URL`）、工艺前端页面基址（配置至 `DTS_PSMS_PAGE_BASE_URL`），并通过线下受限渠道下发隔离环境 `GY_DTS_READ_TOKEN`。
2. **正式刷新频率确认（双方确认）**：本侧当前默认 `3000 ms`（与参考副本一致），请确认是否保持 3 秒或调整为其他周期。
3. **字段与枚举细节确认（需 S1 确认）**：
   - 请确认 `/api/v1/process/executions` 中 `status` 的全量取值枚举（特别是“已归档/已完成/已挂起/等待仓储”的确切文案），确保在途与归档分栏 100% 准确；
   - 请确认仓储归属异常在 `exceptionId` / `exception` 字段中的固定标识规范（如 `owner: "WMS"` 或特定前缀），确保 DTS 分流不误拼工艺链接；
   - 请确认一笔工单同时挂多个未关闭异常时，`exception` 字段是否返回数组或多条记录，以及 `/process/exceptions?exceptionId=...&from=dts` 对历史异常行的精确定位行为（若存在无法定位的历史行，联调时即刻回报 S1）。

### 6.2 需改接口方说明

- **本侧（DTS）**：本侧 4 个接口（`EXT_PSMS_PLN`、`EXT_PSMS_PRC`、`EXT_PSMS_LNK`、`EXT_BIZ_LNK`）均已完成并通过本侧全量自测，暂无需 S1 侧额外定制新接口；若联调中发现枚举或异常结构差异，本侧可于 `psms_readonly_adapter.py` 与 `psmsProcessClient.ts` 快速对齐。
- **对端（S1 / PSMS）**：需确认并开放跨机受控只读代理（`/api/v1/process/plans`、`/api/v1/process/executions`）、下发 `GY_DTS_READ_TOKEN`，并确认 `/process/records?taskId=...&from=dts` 与 `/process/exceptions?exceptionId=...&from=dts` 路由解析及异常号定位。

### 6.3 下一次联测操作清单（以下各项均【尚未实际执行】，待双方就绪后共同完成）

1. **[未执行]** 接收 S1 联调地址、页面基址与 `GY_DTS_READ_TOKEN`，写入 DTS 隔离环境受限 `.env` 并启动 `dts_readonly_server.py` 与前端站点。
2. **[未执行]** 连通性实测：验证 `GET /api/v1/dts/process/plans` 与 `/executions` 首次返回 200 且 `revision` 一致、错用令牌返回 `UPSTREAM_FORBIDDEN`、向 DTS 发 `POST` 返回 `405`。
3. **[未执行]** 同一笔新测试单全生命周期双端实测：在 S1 新建测试单 → DTS 无需手动刷新看到仅计划态 → S1 受理、推进工序、等待仓储、挂起并挂接工艺异常、最终归档 → 双端核对真实工单号、`plan.version`、`execution.version`、完成量/收货量/百分比与 `updatedAt`。
4. **[未执行]** 真实跳转实测：分别点击 DTS 中的工艺工单与工艺异常链接，在新标签页核对 S1 页面是否正确解析至对应工单与精确异常号、验证 `from=dts` 且无任何令牌参数；若存在仓储异常则核对是否准确跳至 S2 仓储而非 S1。
5. **[未执行]** 双端留痕收口：核对双方日志确认 DTS 全程零写请求、浏览器零凭据泄露，将真实联调单号与截图/日志摘要补录本回传单并升级结论为“双端验证通过”。
