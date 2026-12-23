# SYS 云底座（`bpoc-cloud`）发版记录、镜像版本与回退方案

- **发布批次**：V2.2 分层配置/字典与 `*.bpoc.internal` 路由迁移（2026-12-23）
- **源码仓库与提交号**：`https://github.com/mikewang68/Project_B.git` 分支 `feat/iam-sys-v22-20261214`，构建提交 **`8c82e0d145e5f4fb2d1c67b4dd9cf672679c0b0c`**
- **RocketMQ 清理核查**：`0` 直接/间接依赖
- **防误操作红线**：**仅更新 `Deployment/sys` 与 `Deployment/sys-web`，严禁改动 `Deployment/portal-bff` / `loopback-proxy`**（即使其复用存量 `sys-web` 镜像）。

## 1. 新旧镜像版本对照（含线上完整回退基线）

| 工作负载 | 容器 / 端口 | 线上存量回退镜像（2026-12-23 实读） | 新版候选镜像（OCI 摘要 + 标签） | 安全上下文自测 |
| --- | --- | --- | --- | --- |
| `Deployment/sys` | `api` / `20982` | `harbor.bpoc.internal/bpoc/sys@sha256:5ddb3599a964aa5932b0e84afacdfa7592388be20a0d29aa5c0af89a88b042d2` | `harbor.bpoc.internal/bpoc/sys@sha256:77948b9db96beffc07a8f0d3da9eb6cbd1cf200e7a43d1ed4a53673505ed6635`（标签 `release-77948b9db96beffc`） | **PASS**（UID `65532` + 只读根文件系统 + `opengauss-jdbc-6.0.0` + `bpoc-dev-ca` 信任库） |
| `Deployment/sys-web` | `web` / `8080` | `harbor.bpoc.internal/bpoc/sys-web@sha256:ecd3913b7d27d03ecee0d8ace0bcd53424ef1148bdd7e26810f7d33e62e497c4` | `harbor.bpoc.internal/bpoc/sys-web@sha256:a8a0e1d652ded75ad55bfddc41ef3e1aab052ad5faa0ce83829ba824e814c4af`（标签 `release-a8a0e1d652ded75a`） | **PASS**（UID `65534` + 只读根文件系统 + `/api/` 503 守卫 + `bproject.de5.net=0`） |

> **实测上线状态（2026-12-23 13:33 CST）**：**已完成 Harbor 入库核对与 `bpoc-cloud` 正式滚动上线**。
> - `Deployment/sys` **2/2 Ready**（`bpoc-node4` / `bpoc-node5`，0 重启），Tomcat `20982` 正常启动（3.73s），`/api/v1/sys/auth/me`=`401`；
> - `Deployment/sys-web` **2/2 Ready**（`bpoc-node4` / `bpoc-node5`，0 重启），`/`=`200`、`/healthz`=`ok`、`/api/`=`503`；
> - `Deployment/portal-bff`（`1/1`）完整保留原镜像未改动。

## 2. 配套幂等增量迁移 SQL（`bpoc-db-drill` openGauss `sys` schema）

- `SYS/backend/db/v22/001-scoped-config-dict.sql`（SHA-256：`025452354C3EC614A092808FF0191203C25E77CCD0664DB60D5971C56EFBD060`）

## 3. 上线与回退指令

```bash
K="sudo kubectl --kubeconfig=/etc/kubernetes/admin.conf -n bpoc-cloud"

# 滚动更新（仅改 sys / sys-web，不动 portal-bff）
$K patch deployment sys --type=json --patch-file=SYS/deploy/bpoc-cloud/patch-sys.json
$K rollout status deployment/sys --timeout=120s
$K patch deployment sys-web --type=json --patch-file=SYS/deploy/bpoc-cloud/patch-sys-web.json
$K rollout status deployment/sys-web --timeout=120s

# 上线核验
$K get pods -l 'app in (sys,sys-web)' -o wide
curl -s -o /dev/null -w "sys_auth_me=%{http_code}\n" http://10.96.127.75:20982/api/v1/sys/auth/me
curl -sf http://10.96.248.232/healthz

# 紧急回退
$K patch deployment sys --type=json --patch-file=SYS/deploy/bpoc-cloud/rollback-sys.json
$K patch deployment sys-web --type=json --patch-file=SYS/deploy/bpoc-cloud/rollback-sys-web.json
```
