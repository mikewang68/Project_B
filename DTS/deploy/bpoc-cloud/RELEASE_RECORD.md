# DTS 云底座（`bpoc-cloud`）发版记录、镜像版本与回退方案

- **发布批次**：V6.1 `*.bpoc.internal` 全量跨站链接与 CORS 路由迁移（2026-12-23）
- **源码仓库与提交号**：`https://github.com/mikewang68/Project_B.git` 分支 `feat/iam-sys-v22-20261214`，构建提交 **`efe36fcf0d23e7a307a3028000eaf8759dc90c2d`**
- **RocketMQ 清理核查**：`0` 直接/间接依赖
- **构建位置**：`bn2`（普通账号 `leiwen`，rootless Podman `4.9.4`，离线 `--network=none --pull=never --platform=linux/amd64`），目录 `/home/leiwen/builds/dts-v22-20261223-efe36fcf0d23`

## 1. 新旧镜像版本对照（含线上完整回退基线）

| 工作负载 | 容器 / 端口 | 线上存量回退镜像（2026-12-23 实读） | 新版候选镜像（OCI 摘要 + 标签） | 变更说明与自测 |
| --- | --- | --- | --- | --- |
| `Deployment/dts-web` | `web` / `8080` | `harbor.bpoc.internal/bpoc/dts-web@sha256:69d42c34fa0dfd0a04ea0533a5348e0b2eea24f86f94542a28bde33f7e06d37f` | `harbor.bpoc.internal/bpoc/dts-web@sha256:9012ceab1696d5e5e1a427b3d0e2a4a0346113cddc02fd8eecd3bb084c4c3a4a`（标签 `release-9012ceab1696d5e5`） | 修复顶栏与详情面板全部跨站快捷链接（门户/S1/S2/S3/S4）由历史 `bproject.de5.net` 切换至 `*.bpoc.internal`；**PASS**：`verify_dts_v4.py` **19/19** + UID `65534` 只读根文件系统自测全通（`/`→`302 /dts/`、`/dts/` & `/dts/bigscreen` & `/dts/calibration` & GLB & Cesium 200、`/api/` 503、`.map`=0、`bproject.de5.net`=0） |
| `StatefulSet/dts-api` | `api` (`20989`) + `init:await-inbox` | `dts-api-status@sha256:fecd0fb1a057fd04fd7a87782f6a47df5e5678220149ecc68a2764e42dd497ff` / `dts-api@sha256:f18d4edabf720c4bf173bb1cefa5df23b6b5c95abdf0629ebdde21bc218c50b4` | **本批保持存量不动** | 现网使用云侧定制 `/inbox/inbox.sqlite` 镜像且入口暂未开放 DTS API；源码侧 `dts_readonly_server.py` 已同步迁移至 `*.bpoc.internal` 并通过 `verify_dts_v4.py` 19/19 |

> **实测上线状态（2026-12-23 13:33 CST）**：**已完成 Harbor 入库核对与 `bpoc-cloud` 正式滚动上线**。
> - `Deployment/dts-web` **2/2 Ready**（`bpoc-node4` / `bpoc-node5`，0 重启），实测集群 Service 与外网入口 `https://dts.bpoc.internal/dts/` 均返回 `200`，`/`→`302 /dts/`、`/dts/bigscreen`=`200`、`/dts/calibration`=`200`、GLB 模型=`200`，线上 JS 产物 `bproject.de5.net = 0` 且已全部指向 `*.bpoc.internal`；
> - `StatefulSet/dts-api`（`2/2`）保持存量未改动。

> **源码合流说明（2026-12-23 晚，仅源码合入 Git，非线上发版）**：本提交已将独立目录 `dt-system` 中 11-25 三维评审修正（顺轨前倾 75°/90° 入地下 42m³ 料斗、桥吊液压抱爪、东风 4D 双司机室机车与一车双箱平车、车辆道路动线、全场标识脱敏为“B项目”）、12-01/12-02 SCS `SYS-I-13/14` 与 EHMS `health-summary` 对接增强、12-22 PSMS 标准只读适配器与作业进度面板、12-23 `CAD-ZSB-V1.1` 默认坐标版本，与 `efe36fcf` 的 `*.bpoc.internal` 路由及 CORS 迁移精准合流。本侧验证：后端单测 10/10、前端单测 7/7、`vue-tsc` 0 错误、`verify_dts_v4.py` 19/19（30 个 Draco GLB）、无头 Edge E2E 5/5（`s1Writes=0`、`tokenLeaks=0`）。**线上 `Deployment/dts-web` 仍为 `release-9012ceab1696d5e5`（尚未包含本次 PSMS 面板），`StatefulSet/dts-api` 仍保持存量未动**；后续重出镜像与滚动上线须先确认 DTS API 入云部署归属、HAProxy API 转发及 `DTS_PSMS_ENABLED` 授权（默认仍为 `0`）。

## 2. 上线与回退指令（仅操作 `bpoc-cloud` 下 `Deployment/dts-web`）

```bash
K="sudo kubectl --kubeconfig=/etc/kubernetes/admin.conf -n bpoc-cloud"

# 上线前核对基线
$K get deployment dts-web -o jsonpath='{.spec.template.spec.containers[0].image}{"\n"}'

# 滚动更新 dts-web（使用 test 断言防误改，不动 StatefulSet/dts-api）
$K patch deployment dts-web --type=json --patch-file=DTS/deploy/bpoc-cloud/patch-dts-web.json
$K rollout status deployment/dts-web --timeout=120s

# 上线核验
$K get pods -l app=dts-web -o wide
curl -sI http://10.96.101.4/ | grep -iE 'HTTP/|Location:'
curl -sf -o /dev/null -w "dts_home=%{http_code}\n" http://10.96.101.4/dts/
curl -sf -o /dev/null -w "dts_bigscreen=%{http_code}\n" http://10.96.101.4/dts/bigscreen
curl -sf http://10.96.101.4/healthz

# 紧急回退（任一异常立即执行）
$K patch deployment dts-web --type=json --patch-file=DTS/deploy/bpoc-cloud/rollback-dts-web.json
$K rollout status deployment/dts-web --timeout=120s
```


## 3. 最新滚动上线批次（`eda900a3` / 发版清单提交 `330b9362`，2026-12-23 已上线）— PSMS 作业进度面板、两次挂起异常复核与 11-25 三维工艺修正正式上线

- **变更内容**：正式将 `0a65fc34` 合流内容（PSMS 作业进度面板、`observedExceptions` 两次挂起恢复后保留原异常号复核、11-25 三维工艺修正：顺轨前倾 75°/90° 入地下料斗、液压抱爪、东风 4D 机车与双箱平车、30 个 Draco GLB）部署上线至 `Deployment/dts-web`。
- **构建与入库自测**：基于 `eda900a3` 干净快照生产构建（`--base=/dts/`），`verify_dts_v4.py` **19/19 PASS**、前端单测 **8/8**、无头 Edge E2E **6/6**（`s1Writes=0`、`tokenLeaks=0`）、`.map=0`、`bproject.de5.net=0`；`bn2` 离线构建 + UID `65534` 只读自测通过；Harbor 标签 `release-a10b976023047f0c` 回读 **`exact_oci_match=True`**，回退标签 `release-9012ceab1696d5e5` 与存量 `release-69d42c34fa0dfd0a` 均保留。
- **当前线上镜像与实测结果**：
  - 线上镜像：`harbor.bpoc.internal/bpoc/dts-web@sha256:a10b976023047f0ca324bb158d4b35830c41f97e0a45bca7383442524d3bc993`（`release-a10b976023047f0c`），**2/2 Ready、0 重启**；
  - 集群内本机探活：两副本 `/healthz`=`200`、`/dts/`=`200`、`/dts/bigscreen`=`200`、新抱爪模型 GLB=`200`、`/api/`=`503`；
  - 正式域名 `https://dts.bpoc.internal/dts/`（经 HAProxy `.49:443`）实测返回 `200`、新 GLB 返回 `200`；无头 Edge 浏览器实测页面 `200`、Cesium Canvas 挂载、JS 异常 = 0、控制台错误 = 0，页面已展示 `东风4D+8车16箱`、`75°顺轨前倾` 新工艺链；
  - `?mode=realtime_readonly&panel=stock` 打开时新 PSMS 进度面板在线上真实渲染，因 DTS API 入口未转发（503），面板严格显示“HTTP 503 上游暂不可达，暂无数据（禁止自动切回模拟值）”，**零假数据**。
- **边界**：`StatefulSet/dts-api` **保持存量未动**；DTS API 外网路由未通前，`dts-web` 内 `/api/` 守卫保持 Fail-Closed `503`，`DTS_PSMS_ENABLED` 在后端默认 `0`。
- **回退**：`kubectl --kubeconfig=/etc/kubernetes/admin.conf -n bpoc-cloud patch deployment dts-web --type=json --patch-file=DTS/deploy/bpoc-cloud/rollback-dts-web.json`


## 4. StatefulSet/dts-api 对接 SCS 统一安全数据上线（2026-12-24 15:50 CST，已上线）

- **代码提交**：rebase 后 `origin/main` 提交 `2f15a864`（含 `abd2beaf` 网关 Token 优先 + SYS-I-13 优先与回退、7 项单测 7/7 PASS）。
- **线上 `StatefulSet/dts-api` 新镜像**：`harbor.bpoc.internal/bpoc/dts-api-status@sha256:f2bf161ddd4aafc0b261ceda87563a6d11dd7343a4ceba4a571f5c299f31766d`（原存量 `fecd0fb1...` 保留在 Harbor 可回退）。
- **关联改动（未改他人资源）**：
  - 新增我方 `Service/scs-dts-local`（`internalTrafficPolicy: Local` → selector `app=scs` 端口 18082），规避 `node4` 与 `node5` 跨节点 Pod 网络丢包；未改敬昌龙的 `Service/scs` 与 `Deployment/scs`。
  - Token 存于独立 `Secret/dts-scs-integration-token`（key `DTS_SCS_INBOUND_SERVICE_TOKEN`），通过 `secretKeyRef` 注入 env，与 `Secret/scs-runtime` 中 `SCS_DTS_INBOUND_SERVICE_TOKEN` 一致；未改 `Secret/scs-runtime`。
  - 补回容器端口名映射 `ports: [{name: http, containerPort: 20989}]`（`Service/dts-test-entry` 的 targetPort 为命名端口 `http`）。
- **升级方式与 RWO 卷纪律（必读）**：`inbox-dts-api-0` / `inbox-dts-api-1` 为独立 `RWO` Ceph RBD 卷，原 `podManagementPolicy=Parallel` 且不可在线 patch。升级时**切勿同时删除两个 Pod**（调度器可能把序号调度到对方原卷所在节点造成跨节点 RWO 挂载死锁）；必须 `scale` 到 0 待 `VolumeAttachment` 全部释放后，再 `scale=1` 等 `dts-api-0` Ready 后 `scale=2` 等 `dts-api-1` Ready。
- **验收**：`dts-api-0`（node5）与 `dts-api-1`（node4）2/2 Running，原 `inbox.sqlite`（579 条事件）完好；经 `https://dts.bpoc.internal` 连续多次实测 `/api/v1/dts/safety`、`/overview`、`/alerts` 均 200，命中 `STANDARD_SYS_I_13`（`std=OK_TOKEN/OK_TOKEN`），POST 返回 405。真实 Edge 浏览器大屏切到只读数据库 (/api/v1) 后状态 GOOD，左栏实时显示 SCS 告警。


## 5. StatefulSet/dts-api + Deployment/dts-web 接入 WMS-EX02 与定稿跳转上线（2026-12-24 17:12 CST）

- **源码提交**：`origin/main` `ebe88e1f`（WMS-EX02 Token 通道 + 定稿 `/silos` `/spans` 深链）及后续 manifest 提交。
- **线上生效镜像**：
  - `StatefulSet/dts-api` → `harbor.bpoc.internal/bpoc/dts-api-status@sha256:a77d709594dd4438484dd8cc3b4c7c6f0761f10fb48201f2d6a0664bec3decf8`（同时包含 SCS 标准 SYS-I-13 优先回退与 WMS-EX02 Token 拉取；`WMS_DTS_READONLY_TOKEN` 由 `Secret/wms-dts-integration-token` key `WMS_DTS_READONLY_TOKEN` 经 `secretKeyRef` 注入，`WMS_BASE_URL`/`DTS_UPSTREAM_WMS` 为 `http://wms:18081`）。
  - `Deployment/dts-web` → `harbor.bpoc.internal/bpoc/dts-web@sha256:d80ccf6ff0c7eac81d9d8297a51b5257ca313a07de7d9b6a3ebc425ca1e9e72f`（默认 `VITE_DEFAULT_DATA_MODE=realtime_readonly`，跳转分流至 `/silos?locationCode=SILO-xx&from=dts`、`/spans?locationCode=REBAR-BAY-xx&from=dts`）。
- **验收与回退**：
  - `/api/v1/dts/storage?regionId=SHEN_TIE` 返回 `liveMatchedCount=53/53`（`LIVE_S2_WMS`），物理料位 `physicalLevelM=null`；XIZANG 区域隔离 `0`；SCS `STANDARD_SYS_I_13` 保持正常。
  - Harbor 只读模式已在测后切回 `harbor-registry`（`readonly.enabled=true`）。
  - 回退命令：按 RWO 纪律 `scale 0 → patch rollback-dts-api-wms-ex02.json → scale 1 → scale 2` 回退 `dts-api`；`dts-web` 用 `kubectl set image deployment/dts-web <container>=harbor.bpoc.internal/bpoc/dts-web@sha256:36dc2038be7cdcce4eb9a928750d1b2fb8658d24081f60a5c130b7aec2dc8684` 回退。
## 6. DTS 接入统一门户 进入功能 SSO 直达（2026-12-24 19:58 CST）

- **源码提交**：`origin/main` `cf8a2352`（`dts_readonly_server.py` 新增 `/api/v1/auth/sso/exchange`（仅允许携带 `DTS_SSO_SERVICE_TOKEN` 的受信边缘桥调用，调 IAM `/auth/sso/verify-and-consume` 核销 `aud=dts` 票据并签发 `DTS_SESSION` HttpOnly 会话）、`/api/v1/auth/sso/revoke`、`/api/v1/auth/me` 与 `/api/v1/auth/sso/health`；其他业务 POST/PUT/DELETE 仍严格返回 405）。单测 `test_dts_sso_exchange.py` 3/3 PASS。

- **线上部署方式（未使用 Harbor 新镜像，因当时 RGW 存储写超时）**：
  - 将最新 3 个 Python 文件写入 `ConfigMap/dts-sso-gateway-code`，挂载到 `StatefulSet/dts-api` 的 `/app_sso` 启动（RWO 串行 scale 纪律重启）。
  - 新建 `Deployment/sso-edge-dts`（双容器同 Pod 回环：`api` 运行 DTS SSO 网关、`edge` 运行 `EdgeBridge`，回环调 `http://127.0.0.1:20989/api/v1/auth/sso/exchange`，避免跨节点丢包），`Service/sso-edge-dts` 设 `internalTrafficPolicy: Local`。
  - IAM `sso-service-tokens` 保留原有全部条目并追加 `dts`（Token 存于独立 `Secret/dts-sso-svc-credentials`）；中央桥 `Secret/sso-central-portal-registry` 的 `applications.json` 增加 `dts`（`origin: https://dts.bpoc.internal`）。
  - IAM DB `iam_navigation_app` 的 `DTS.sso_enabled=true`；补齐 `PROJECT_B` 对 `DTS` 的系统双级授权与 12 条菜单 VIEW 授权（此前缺失导致门户后端触发硬编码非 SSO 兜底节点）；同时修正 `ConfigMap/sso-portal-launcher` 的兜底逻辑，确保任何项目上下文下不会退回非 SSO 路径。
  - HAProxy `dts.bpoc.internal` 增加 `/sso/*` → `sso_edge_dts_backend`（位于 `/api/` 路由之前）。

- **真实浏览器验收**：从统一门户点击“进入项目 → DTS 综合态势大屏 / 三维作业台 → 进入功能”全部直达 `https://dts.bpoc.internal/dts/bigscreen` / `/dts/`，`passwordInputs=0`；SCS、WMS 同样免登直达正常。

## 7. TaskID 三维纯动画回放播放器 + 8 路视频监控公共中心 MVP 上线（2026-12-25 12:16 CST）

- **交付归档**：`DTS/deploy/bpoc-cloud/replay-video-mvp-20261225/`（含脱敏清单与完整回退指引）。
- **核心变更（Harbor 保持 `harbor-registry` 只读模式不变）**：
  - SYS 侧增量配置 DTS 只读入站令牌（`Secret/dts-sys-integration-token` + `Secret/sys-runtime` 追加）、增量 `NetworkPolicy/dts-to-sys-ingress` 与本地路由 `Service/dts-sys-local`（`internalTrafficPolicy: Local`），滚动 `deploy/sys` 后已重钉 `endpoints/sys-browser-fixed` 至 node4 Ready Pod。
  - `ConfigMap/dts-sso-gateway-code` 更新 `dts_readonly_server.py` 并新增 `dts_replay_gateway.py`、`dts_video_gateway.py`；放开 6 路摄像头截断至 8 路（`CAM-01..08`）并动态保留 SCS 扩展点位；按严格 RWO 串行纪律（`scale 0 → 等 2 块 PV VolumeAttachment 清零 → patch env 保留 http:20989 → scale 1 Ready → scale 2 Ready`）升级 `StatefulSet/dts-api`，原 `inbox.sqlite` 579 条记录完好，`dts-api-0`（node5）与 `dts-api-1`（node4）双副本均直连本节点 SYS 200。
  - `Deployment/sso-edge-dts` 补挂 `ConfigMap/sso-cross-domain-deep-link`（`/app/cross_domain_sso.py`），修复从 SYS 跳转 DTS 时 `next` 深链参数（`?taskId=...&replay=1`）透传。
  - `Deployment/dts-web` 在实验室 `bpoc-node6` 以 `VITE_DEFAULT_DATA_MODE=realtime_readonly` 构建，采用 `nginx gzip_static + gunzip` 将全部新增/变更资产合入 `ConfigMap/dts-web-sso-assets-20261224` 滚动上线（24 项前端资产与 4 个入口路由全部 200）。
- **验收**：后端 51/51、前端 26/26、`vue-tsc` 0 错；真实 Edge 全链路 A~E 验收全部通过（SYS → DTS 零密码直达 `SYS-CFG-20261225` 定位耗时 250ms、回放期非 GET 请求 = 0、12 条 DTS 点击/视频埋点带 64 位 SHA-256 哈希落入 openGauss `sys.sys_task_event_log`、8 路监控墙/双击放大/时间段回放/`?embed=1` 无边框嵌入、405/401/WMS 53/53/SCS SYS-I-13/默认实时只读/西藏隔离零回归）。

