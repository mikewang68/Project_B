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
