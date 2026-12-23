# S5 装卸区数字孪生可视化系统（DTS V6.1）× S2 / S3 / S4 真实数据直连接口对接规范

> **版本**：V6.1（Contract v1.1 · 2026-11-23，全面对齐 2026-11-22 需求规格书与 v3.1 工作簿）
> **维护系统**：S5 数字孪生可视化系统（DTS）
> **对接对象**：S2 仓储管理系统（WMS）、S3 设备健康与维护系统（EHMS）、S4 安全监控与联锁系统（SCS）
> **安全与架构红线**：
> 1. **严格只监不控**：S5 仅发起只读 `GET` 请求；S5 对外所有写方法（`POST`/`PUT`/`PATCH`/`DELETE`）一律拦截返回 `HTTP 405 READONLY_SYSTEM`。
> 2. **零改三维代码直连**：当 S2 / S3 / S4 按本规范输出真实数据后，S5 后端只读适配网关（`dts_readonly_server.py`）自动识别并切换数据溯源标记为 `LIVE_S2_WMS` / `LIVE_S3_EHMS` / `LIVE_S4_SCS`，三维场景立即实时驱动，**无需修改 S5 前端三维渲染代码**。
> 3. **三区域严格隔离**：`SHEN_TIE`（B项目一区联调基线）、`XIZANG_TIE`（B项目二区隔离）、`WUHAN_TIE`（B项目三区隔离）严格按 `regionId` 隔离，绝不跨区混用测点或告警。
> 4. **账面与物理料位严禁混算**：S2 账面吨数（X08）与散料控制侧物理雷达料位（X09）严格分拆；缺失物理料位数据时严格置 `null` 并标注 `UNBOUND_NO_SENSOR`，严禁按账面满仓比换算冒充物理料位。

---

## 一、标准编码字典（对齐施工图《B项目场站平面图.dwg》）

| 对象类别 | 标准编码范围 | 别名自动兼容（S5 网关内置归一化） | 数量 |
| :--- | :--- | :--- | :---: |
| **水泥筒仓（一期现建 3000T）** | `SILO-01` ~ `SILO-08` | `A01`~`B04`（奇数 A 排、偶数 B 排）、`C01`~`C08` | 8 |
| **粉煤灰筒仓（一期现建 3000T）** | `SILO-09` ~ `SILO-40` | `A05`~`B20`、`F01`~`F32`（兼容旧 `D01`~`E08`） | 32 |
| **二期预留筒仓空点位（软件预留）** | `SILO-41` ~ `SILO-108` | `P2-A21`~`P2-B54`（场地默认留白，仅保留软件空点位） | 68 |
| **钢筋仓库跨位** | `REBAR-BAY-01` ~ `REBAR-BAY-13` | `STEEL-BAY-01`~`13`、`BAY-01`~`13`、`01跨`~`13跨`（**32t C型钩跨：03/06/09/13**） | 13 |
| **钢材/散料门吊（40t）** | `CR-01`~`CR-03`、`CR-BULK-01`~`03` | `EQ-CRANE-01`~`06` | 6 |
| **室内桥吊（20t/32t）+ 机电配景(待裁决)** | `BC-01`~`BC-13`、`BC-MECH-01`~`02` | `EQ-BRIDGE-01`~`13`、`EQ-BRIDGE-MECH-01`~`02`（机电库待甲方裁决是否移出装卸区台账） | 15 |
| **移动式翻箱机（4组双轨）** | `TIPPER-01` ~ `TIPPER-08` | `EQ-CONVEYOR-01`~`08`（`05~08` 待甲方书面确认 8 台 vs 4 台口径） | 8 |
| **斗式提升机 / 散装机** | `ELV-01`~`04`、`LOADER-01`~`04` | `EQ-ELEVATOR-01`~`04`、`EQ-VALVE-01`~`04` | 8 |
| **汽车衡 / 轨道衡（100t）** | `WB-TRUCK-01`、`WB-TRUCK-02`、`WB-RAIL-01` | `EQ-SCALE-01`~`02`、`EQ-SCALE-RAIL-01` | 3 |
| **安防监控摄像机** | `CAM-01` ~ `CAM-06` | 按 `cameraId` 或 `id` 精确匹配 | 6 |
| **立体电子围栏区** | `FENCE-REBAR-HANDOVER`、`FENCE-TIPPER-ZONE`、`FENCE-SILO-LOADING`、`FENCE-EAST-GATE` | 按 `fenceId` / `zoneCode` / `area` 关键词匹配 | 4 |

---

## 二、S2 仓储管理系统（WMS · 协作 X08）直连接口规范

### 2.1 S5 网关读取路径（环境变量可配）
- 默认读取：`GET ${WMS_BASE_URL}/api/v1/inventory/balances?page=1&pageSize=200`（环境变量 `WMS_BALANCES_API_PATH`）
- 预留专口：`GET ${WMS_BASE_URL}/api/v1/silos/levels`（环境变量 `WMS_SILO_API_PATH`，如 S2 提供筒仓雷达料位专口将自动合并）

### 2.2 S2 推荐返回 JSON 结构（支持数组或 `{ "data": { "items": [...] } }`）
```json
{
  "data": {
    "items": [
      {
        "locationCode": "SILO-01",
        "materialName": "P·O 42.5 散装水泥",
        "batchNo": "LOT-20261121-A01",
        "availableTon": 2640.5,
        "capacityTon": 3000.0,
        "levelMeters": 27.7,
        "highLevelWarning": true,
        "updatedAt": "2026-11-21 10:15:00"
      },
      {
        "locationCode": "REBAR-BAY-07",
        "materialName": "HRB400E 螺纹钢",
        "batchNo": "LOT-20261121-B07",
        "availableTon": 1580.0,
        "capacityTon": 1800.0,
        "stackLayers": 5,
        "highLevelWarning": true,
        "updatedAt": "2026-11-21 10:15:00"
      }
    ]
  }
}
```
> **字段容错与防混算红线**：吨数字段自动兼容 `availableTon` / `availableQty` / `quantity` / `weightTons`（映射至 `bookStockTons`）；**未传物理料位（`physicalLevelM` / `levelMeters`）时严格返回 `null` 并标注 `physicalLevelSource: "UNBOUND_NO_SENSOR"`，严禁按账面满仓比换算冒充物理料位**。

### 2.3 S5 聚合输出与三维表现（`GET /api/v1/dts/storage?regionId=SHEN_TIE` · 对应功能 F-D09）
- 稳定输出 **53 个一期现建库位**（`items`：40 座筒仓 + 13 跨钢筋库）与 **68 座二期预留筒仓空点位**（`reservedPhase2Silos`：`SILO-41..108`，另支持 `?includeReserved=1` 合并输出），每项清晰区分 `bookStockTons`/`bookDataSource`（X08）与 `physicalLevelM`/`physicalLevelSource`（X09）。
- 三维效果：勾选左侧 **`筒仓料位剖视 & 钢筋跨库存体 (S2·X08)`** 后，40 座筒仓内部按账面满仓比动态渲染彩色料柱示意（≥85% 高料位红闪），二期 68 座筒仓默认场地留白且支持图层开关显隐。

---

## 三、S3 设备健康与维护系统（EHMS · 协作 X03 / X09）直连接口规范

### 3.1 S5 网关读取路径（2026-12-02 已对齐 EHMS 一期单机摘要实测契约）
- **一期首联单设备已保存摘要（`X-E-DTS`，不触发重算）**：`GET ${EHMS_BASE_URL}/api/ehm/v1/devices/{code}/health-summary`
  - 实际字段：`deviceId`、`status`（`AVAILABLE` / `STALE` / `UNKNOWN`）、`score`、`grade`、`generatedAt`、`validUntil`、`detailUrl`；
  - `STALE` 与 `UNKNOWN` 均不返回当前分数和等级，DTS 严格置 `null` 并以灰态显示（严禁用 `0` 分或绿灯兜底）；一期未返回 `activeAlerts` / `riskComponents` / `rulDays`，未校准 RUL 严禁展示天数；
  - 设备详情深链优先直接复用摘要返回的 `detailUrl`（或以 `asset` 参数跳转，而非 `assetCode`，不附任何令牌或账号信息）；精确定位告警与工单的 `X-E-LNK` 留待二阶段确认固定路由；
  - 二期预留筒仓（`SILO-41..108`）不按在线设备展示；全场按授权区域批量摘要在二阶段推进，单次接口响应时间与“入库到孪生显示”端到端时延分开定义并压测确认。
- **既有批量列表与告警兼容路径**：
  - `GET ${EHMS_BASE_URL}/api/ehm/v1/devices?projectId=PROJECT_B`
  - `GET ${EHMS_BASE_URL}/api/ehm/v1/alarms?projectId=PROJECT_B`

### 3.2 S3 推荐返回 JSON 结构（支持三级设备匹配 + Spring PageResult 兼容）
S5 网关通用解包数组、`{ data: { items } }`、Spring `PageResult` `{ data: { content } }` 及 `{ records }`，按 **`deviceId` → `assetCode` (`EQ-*`) → 兼容旧 `code` (`MQ-SIM-*`)** 三级优先级直连，字段自动兼容 `healthScore`/`health`、`predictedRulDays`/`rulDays`：
```json
[
  {
    "deviceId": "CR-02",
    "assetCode": "EQ-CRANE-02",
    "healthScore": 72,
    "riskClass": "attention",
    "riskSubsystem": "起升机构钢丝绳与制动器",
    "condition": "偏磨关注",
    "risk": "钢丝绳断丝率趋近预警阈值",
    "predictedRulDays": 28,
    "sensorMetrics": {
      "motorCurrentA": 184.5,
      "vibrationRms": 4.2,
      "bearingTempC": 68.5
    }
  }
]
```
### 3.3 S5 聚合输出与三维表现（`GET /api/v1/dts/devices?regionId=SHEN_TIE`）
- 扩展返回 `ehms_asset_code`、`health_level`（`healthy`/`attention`/`risk`/`critical`）、`active_alarm_count`、`latest_alarm_no`、`sensor_metrics`、`data_source`（`LIVE_S3_EHMS`）。
- 三维效果：勾选 **`设备健康态势光环 (S3·X03)`** 后，36 台设备同步渲染底座/顶部健康状态环，故障/高风险设备自动呈现红色脉冲光柱并与告警列表双向定位。

---

## 四、S4 安全监控与联锁系统（SCS · 协作 X05）直连接口规范

### 4.1 S5 网关读取路径（2026-12-01 已与敬昌龙冻结 `SYS-I-13` / `SYS-I-14` 双通道契约）
- **实时告警推送（WSS）**：`WSS /ws/v1/safety/dts-events`（断线重连后立即调 REST 快照对齐）
- **标准活动/历史告警快照（首选）**：`GET ${SCS_BASE_URL}/api/v1/safety/dts/alerts?project_id=PROJECT_B&region_id=...&site_id=...`
- **标准围栏/防撞/视频叠加层（首选）**：`GET ${SCS_BASE_URL}/api/v1/safety/dts/overlay?project_id=PROJECT_B&region_id=...&site_id=...&coordinate_version=CAD-ZSB-V1.1`
- **兼容回退旧口**：`/api/v1/fences`、`/api/v1/ai-events`、`/api/v1/cameras`、`/api/v1/interlocks`（404 回退 `/api/v1/collision/records`）
- **三维事件详情深链（`EXT_SCS_LNK ↔ API_SCS_EX_EVENT_LNK`）**：新开浏览器标签页跳 `https://scs.bpoc.internal/safety/alerts?eventId={event_id}&source=dts&taskId={task_id}&traceId={trace_id}`（优先直接跳 `SYS-I-13` 报文下发的 `detail_deep_link`；严禁 URL 拼接 JWT/Token）；坐标系冻结为脱敏局部米制 `CAD-ZSB-V1.1`（方案 A，零换算误差），视频流返回浏览器可播协议（`HLS / WEBRTC / MJPEG`）及 `stream_url`（未绑定返回 `null`）。

### 4.2 S4 推荐返回 JSON 结构
1. **电子围栏（`/api/v1/fences`）**：
```json
{
  "list": [
    {
      "fenceId": "FENCE-REBAR-HANDOVER",
      "name": "钢筋库 07 跨交接区防撞电子围栏",
      "area": "钢筋库07跨交接区",
      "statusCode": "BREACHED",
      "bufferDistance": 15.0,
      "breachTarget": "未授权人员闯入",
      "polygonCad": [[3716, 1656], [3786, 1656], [3786, 1676], [3716, 1676]]
    }
  ]
}
```
> 若 S4 暂不返回 `polygonCad`，S5 自动沿用《B项目场站平面图.dwg》实测 4 处标准围栏坐标轮廓；`statusCode` 自动归一化为 `ARMED` / `WARN` / `BREACHED` / `BYPASSED`。

2. **监控摄像机（`/api/v1/cameras`）**：
```json
{
  "list": [
    {
      "cameraId": "CAM-04",
      "name": "钢筋库 07 跨装车通道高清监控",
      "status": "ONLINE",
      "streamProtocol": "HLS",
      "streamUrl": "https://scs.bpoc.internal/streams/cam-04/index.m3u8"
    }
  ]
}
```
> 前端视频核查弹窗原生支持 `HLS` / `MP4` / `MJPEG` / `SNAPSHOT` / `IFRAME` / `UNBOUND`（未接入流地址时自动显示最新 AI 识别事件与一键跳 S4 入口）。

3. **防碰撞测距对（`/api/v1/interlocks`）**：
```json
{
  "list": [
    {
      "pairId": "ILK-CR02-BC07",
      "deviceA": "CR-02",
      "deviceB": "BC-07",
      "distanceM": 11.4,
      "warnThresholdM": 15.0,
      "stopThresholdM": 6.0,
      "state": "WARN"
    }
  ]
}
```

---

## 五、S1 装卸工艺管理系统（PSMS · `SYS-I-14` / `GYE073`）联查跳转与异常只读规范（2026-12-01 确认）

### 5.1 跨系统 URL 深链跳转规范（`EXT_PSMS_LNK` / `EXT_BIZ_LNK` → `GYE073`）
已与 S1 工艺管理系统负责人（李润泽）书面确认 `GYE073`（接收方：异常处置页 `/production-dispatch/monitor/exceptions`）的双模式 URL 契约，前端统一由 `dtsDataService.ts` 的 `buildPsmsTaskUrl()` / `buildPsmsExceptionUrl()` / `buildPsmsAlertUrl()` 生成：

| 联查场景 | DTS 发端标识 | PSMS 收端标识 | URL 参数名 | 标准跳转 URL 格式 |
| :--- | :--- | :--- | :--- | :--- |
| **按任务联查** | `EXT_PSMS_LNK` | `GYE073` | `taskId`、`from` | `/production-dispatch/monitor/exceptions?taskId=TASK-001&from=dts` |
| **按异常联查** | `EXT_BIZ_LNK` | `GYE073` | `exceptionId`、`from` | `/production-dispatch/monitor/exceptions?exceptionId=EX-001&from=dts` |

### 5.2 S1 异常列表只读聚合（`GET ${PSMS_BASE_URL}/api/exceptions`）
- S5 后端只读网关（`dts_readonly_server.py`）在读取 `GET /api/plans` 之外，同步只读拉取 `GET /api/exceptions`（仅汇总未关闭/未消警记录，严格遵守三区域隔离），向前端 `GET /api/v1/dts/alerts` 输出 `source_system: "S1-PSMS"`、`exception_id` 与可选 `task_id`；
- 前端大屏告警弹窗、视频核查弹窗与主视图告警栏在存在 `exceptionId` 时自动按异常联查跳转 `?exceptionId=...&from=dts`，在任务节点栏按任务联查跳转 `?taskId=...&from=dts`。

---

## 六、联调验收快速自检命令

上线后，各系统负责人可用以下命令核验数据已真实接通（重点检查 `dataSource` / `data_source` 是否从 `FALLBACK_SIM` 变为 `LIVE_S2_WMS` / `LIVE_S3_EHMS` / `LIVE_S4_SCS`）：

```bash
# 1. 验证只读健康与各上游连通计数
curl -s "https://portal.bpoc.internal/api/v1/dts/health?regionId=SHEN_TIE"

# 2. 验证 S2 全量 53 库位实测接入数 (liveMatchedCount > 0)
curl -s "https://portal.bpoc.internal/api/v1/dts/storage?regionId=SHEN_TIE"

# 3. 验证 S3 36 台设备实测健康接入 (data_source == LIVE_S3_EHMS)
curl -s "https://portal.bpoc.internal/api/v1/dts/devices?regionId=SHEN_TIE"

# 4. 验证 S4 电子围栏、摄像机流地址与防碰撞测距
curl -s "https://portal.bpoc.internal/api/v1/dts/safety?regionId=SHEN_TIE"

# 5. 验证只监不控红线 (必须返回 HTTP 405 READONLY_SYSTEM)
curl -i -X POST "https://portal.bpoc.internal/api/v1/dts/safety"
```
