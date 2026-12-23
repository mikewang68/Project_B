# IAM 云底座（`bpoc-cloud`）发版记录、镜像版本与回退方案

- **发布批次**：V2.2 云底座接入与统一登录路由迁移（2026-12-23）
- **源码仓库与提交号**：`https://github.com/mikewang68/Project_B.git` 分支 `feat/iam-sys-v22-20261214`，初始构建提交 `8c82e0d145e5f4fb2d1c67b4dd9cf672679c0b0c`（最新 `iam` 镜像构建提交见第 3 节 **`eda900a3`**）
- **RocketMQ 清理核查**：`0` 直接/间接依赖（Maven 依赖树与 Fat JAR 均已复核）
- **构建位置**：`bn2`（普通账号 `leiwen`，rootless Podman `4.9.4`，离线 `--network=none --pull=never --platform=linux/amd64`），目录 `/home/leiwen/builds/iam-sys-v22-20261223-8c82e0d145e5`

## 1. 新旧镜像版本对照（含线上完整回退基线）

| 工作负载 | 容器 / 端口 | 线上存量回退镜像（2026-12-23 实读） | 新版候选镜像（OCI 摘要 + 标签） | 安全上下文自测 |
| --- | --- | --- | --- | --- |
| `Deployment/iam`（新建，对接既有 `Service/iam:28184`） | `api` / `28184` | 无存量（回退即缩容 `replicas=0`） | `harbor.bpoc.internal/bpoc/iam@sha256:e7291cf63e35ed004737d2b53ea4f3e8f9b9451054735c018fc4714cea1b5b5c`（标签 `release-e7291cf63e35ed00`） | **PASS**（UID `65532` + 只读根文件系统 + `bpoc-dev-ca` 信任库） |
| `Deployment/iam-web` | `web` / `8080` | `harbor.bpoc.internal/bpoc/iam-web@sha256:142a63f39e8b38760d599cfb7f1890410c63f405c45d78f8b7a48003e6abc3ea` | `harbor.bpoc.internal/bpoc/iam-web@sha256:30574a88837e4bc5ff9c27124eb50550f6070da0758d7420cbbbb3570ed922e6`（标签 `release-30574a88837e4bc5`） | **PASS**（UID `65534` + 只读根文件系统 + `/api/` 503 守卫 + `bproject.de5.net=0`） |

> **实测上线状态（2026-12-23 13:33 CST）**：**已完成 Harbor 入库核对与 `bpoc-cloud` 正式上线**。
> - Harbor 推送读回 100% 匹配（`exact_oci_match=True`），存量回退标签完整保留；
> - `bn4` PG17 `iam_identity_dev`（`oid=16399`）已完成全量备份（`/var/lib/pgsql/backups/iam_identity_dev_pre_v22_20261223.dump`）、3 份 V2.2 幂等迁移、`iam_identity_dev_app` 低权角色授权、SELinux `postgresql_port_t` 注册及内网原生监听 `192.168.101.57:15434`（避开 `bpoc-opengauss:5432` DNAT，firewalld 仅放行 `10.244.0.0/16` 与集群节点），经 `Service/Endpoints iam-db-primary:5432 → 192.168.101.57:15434` 接入；
> - 线上验证：`Deployment/iam` **2/2 Ready**（`bpoc-node5` / `bpoc-node6`，0 重启），`GET /api/v1/iam/health/ready`=`{"status":"UP"}`、`/health/live`=`{"status":"UP"}`、`/auth/me`=`401`、`/auth/login` 实查 PG17 无 500 报错；`Deployment/iam-web` **2/2 Ready**（`bpoc-node4` / `bpoc-node5`，0 重启），`/`=`200`、`/healthz`=`ok`、`/api/`=`503`。

## 2. 配套幂等增量数据库迁移（目标库 `bn4` PG17 `iam_identity_dev`，实测 `oid=16399`）

| 序号 | SQL 路径 | SHA-256 | 说明 |
| --- | --- | --- | --- |
| 1 | `IAM/backend/db/v22/001-dynamic-menu-and-dts.sql` | `F35EC9272D0D491957B75A1699AAC0E210FCC8DCBA43C5A3615946DA1C8A28E7` | 解除 DTS 动态菜单硬排除，补齐 DTS 菜单与只读权限 |
| 2 | `IAM/backend/db/v22/002-personnel-profile.sql` | `E05C3115B5CF6002831D531C037FF20292CEC6D60BB18C71E72F5D0D4CD42457` | `iam_user` 增量扩展列（未执行前亦可平滑降级） |
| 3 | `IAM/backend/db/v22/003-bpoc-internal-domains.sql` | `2B404B322772F8A6909B393C2A007B5DC92E8772A2EBC07F74A76CF1ABA52D77` | 将 `iam_navigation_app` 域名与路径幂等对齐 `*.bpoc.internal` |

## 3. 上线与回退指令（仅操作 `bpoc-cloud` 下 `iam` / `iam-web`）

```bash
K="sudo kubectl --kubeconfig=/etc/kubernetes/admin.conf -n bpoc-cloud"

# 上线前核对基线
$K get deployment iam-web -o jsonpath='{.spec.template.spec.containers[0].image}{"\n"}'

# 滚动更新 iam-web（使用 test 断言防误改）
$K patch deployment iam-web --type=json --patch-file=IAM/deploy/bpoc-cloud/patch-iam-web.json
$K rollout status deployment/iam-web --timeout=120s

# 新建 Deployment/iam（前提：iam-db-primary:5432、iam-runtime-secret、iam-isolation-config 已就绪）
$K apply -f IAM/deploy/bpoc-cloud/deployment-iam.yaml
$K rollout status deployment/iam --timeout=180s

# 上线核验
$K get pods -l 'app in (iam,iam-web)' -o wide
curl -sf http://10.96.239.254:28184/api/v1/iam/health/ready
curl -sf http://10.96.72.167/healthz

# 紧急回退（任一异常立即执行）
$K patch deployment iam-web --type=json --patch-file=IAM/deploy/bpoc-cloud/rollback-iam-web.json
$K scale deployment/iam --replicas=0
```


## 3. 最新滚动上线批次（`eda900a3` / 发版清单提交 `330b9362`，2026-12-23 已上线）— 人员目录与移动端班组字段 `teamId`/`teamName`

- **变更内容**：人员目录 `GET /api/v1/iam/directory/personnel` 与移动端 `personnelProfile` 同步返回 `teamId`（=`group_code`）/`teamName`（=`group_name`），目录新增 `teamId` 精确筛选参数，档案维护支持传 `teamId` 同步组织链（对应 PSMS 李润泽 2026-12-23 确认单）。
- **构建与入库自测**：
  - `bn6` Java 17 离线 Maven 全套 **266 通过 / 0 失败**（26 个外部真库用例跳过）；`bn4` 真 PG17 冒烟 `/health/ready=UP`、`teamId` 字段与筛选 SQL 实测通过；`-Popengauss` 编译通过、RocketMQ 依赖 = 0、`postgresql-42.7.11` 驱动保留；
  - `bn2` 普通账号 rootless Podman `--network=none --pull=never --platform=linux/amd64` 离线构建，UID `65532` + `readOnlyRootFilesystem` + `cap-drop ALL` 自测通过；
  - Harbor 标签 `release-0dd58ff890fc7239`，Registry V2 按标签与按摘要双重回读 **`exact_oci_match=True`**，存量标签保留。
- **线上新旧镜像对照与实测上线状态（2/2 Ready、0 重启）**：
  - 回退基准：`harbor.bpoc.internal/bpoc/iam@sha256:e7291cf63e35ed004737d2b53ea4f3e8f9b9451054735c018fc4714cea1b5b5c`（`release-e7291cf63e35ed00`）
  - 当前线上：`harbor.bpoc.internal/bpoc/iam@sha256:0dd58ff890fc72396a1fd1cf26fc2ac635f94fcc44e63d771ae9dcc13dde8e9c`（`release-0dd58ff890fc7239`）
  - 运行 Pod `iam-5f88d5457c-dsvr8` / `iam-5f88d5457c-v444k` 实测 JAR SHA-256 = `a16421f4044c22ecc2208be8aa94b314a9185d3f983d3b678bed909e7dd079ce`（与构建产物逐字节一致）；`GET /health/ready`=`200 {"status":"UP"}`、`/health/live`=`200`、`/auth/me`=`401`、`/directory/personnel` 无令牌=`401`、`/auth/login` 错误口令实查 PG17 返回正常 `400`；异常日志 = 0。
- **SQL 004 执行记录**：已先全量备份至 `bn4:/var/lib/pgsql/backups/iam_identity_dev_pre_004_20261223.dump`（972 KB），随后对 `iam_identity_dev` 幂等执行 `IAM/backend/db/v22/004-personnel-team-clarify.sql` **2 遍通过**，注释与索引 `ix_v22_iam_user_team_dispatch` 已生效（0 数据变更）。
- **回退**：`kubectl --kubeconfig=/etc/kubernetes/admin.conf -n bpoc-cloud patch deployment iam --type=json --patch-file=IAM/deploy/bpoc-cloud/rollback-iam.json`
