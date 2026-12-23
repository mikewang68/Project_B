# SYS 云底座（`bpoc-cloud`）发版记录、镜像版本与回退方案

- **发布批次**：V2.2 分层配置/字典与 `*.bpoc.internal` 路由迁移（2026-12-23）
- **源码仓库与提交号**：`https://github.com/mikewang68/Project_B.git` 分支 `feat/iam-sys-v22-20261214`，最新 `sys` 构建提交 **`080ac82d464892f92860f9c84f4419d72582657a`**（`sys-web` 构建提交 `8c82e0d145e5f4fb2d1c67b4dd9cf672679c0b0c`）
- **RocketMQ 清理核查**：`0` 直接/间接依赖
- **防误操作红线**：**仅更新 `Deployment/sys` 与 `Deployment/sys-web`，严禁改动 `Deployment/portal-bff` / `loopback-proxy`**（即使其复用存量 `sys-web` 镜像）。

## 1. 新旧镜像版本对照（含线上完整回退基线）

| 工作负载 | 容器 / 端口 | 线上存量回退镜像（2026-12-23 实读） | 新版候选镜像（OCI 摘要 + 标签） | 安全上下文自测 |
| --- | --- | --- | --- | --- |
| `Deployment/sys` | `api` / `20982` | `harbor.bpoc.internal/bpoc/sys@sha256:5ddb3599a964aa5932b0e84afacdfa7592388be20a0d29aa5c0af89a88b042d2`（上一版 V2.2：`@sha256:77948b9db96beffc07a8f0d3da9eb6cbd1cf200e7a43d1ed4a53673505ed6635`） | `harbor.bpoc.internal/bpoc/sys@sha256:7bd88c46c4aaa651d5d8cdc1f9d49d313434f7453ffc6acadcd751a819f544d2`（标签 `release-7bd88c46c4aaa651`） | **PASS**（UID `65532` + 只读根文件系统 + `opengauss-jdbc-6.0.0` + `bpoc-dev-ca` 信任库 + `/configs/effective` `X-SSO-Service-Token` 双鉴权自测通过） |
| `Deployment/sys-web` | `web` / `8080` | `harbor.bpoc.internal/bpoc/sys-web@sha256:ecd3913b7d27d03ecee0d8ace0bcd53424ef1148bdd7e26810f7d33e62e497c4` | `harbor.bpoc.internal/bpoc/sys-web@sha256:a8a0e1d652ded75ad55bfddc41ef3e1aab052ad5faa0ce83829ba824e814c4af`（标签 `release-a8a0e1d652ded75a`） | **PASS**（UID `65534` + 只读根文件系统 + `/api/` 503 守卫 + `bproject.de5.net=0`） |

> **实测上线状态（2026-12-23 14:30 CST）**：**已完成 `sys` 增量版（支持 `/configs/effective` `X-SSO-Service-Token`）Harbor 入库核对与 `bpoc-cloud` 正式滚动上线**。
> - `Deployment/sys` **2/2 Ready**（`bpoc-node4` / `bpoc-node5`，0 重启），`/api/v1/sys/auth/me`=`401`、`/api/v1/sys/configs/effective`（无令牌）=`401`（`需要有效会话或内部服务令牌`）、带非法服务令牌在未注入 `SYS_SSO_ENABLED=true` 前按 Fail-Closed 返回 `503`（`bn2` 启用 SSO 态自测验证非法令牌 `403`）；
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


## 4. 最新滚动上线批次（`eda900a3` / 发版清单提交 `330b9362`，2026-12-23 已上线）— 入站服务令牌解耦 `SYS_SSO_INBOUND_SERVICE_TOKENS`

- **变更内容**：支持 `SYS_SSO_INBOUND_SERVICE_TOKENS` 多下游调用方令牌（与 SYS 自身回 IAM 验票的 `SYS_SSO_SERVICE_TOKEN` 解耦），纯服务调用不再依赖 `bindings-file`/`scope-v2`；修正 `001-scoped-config-dict.sql` 在 openGauss 6.0.5 的 `DO $$` 幂等列自举（已在真实 openGauss 6.0.5 实测 2 遍通过）。
- **构建与入库自测**：`bn6` Maven **38/38 PASS**（`opengauss-jdbc-6.0.0` 驱动保留、RocketMQ=0）；`bn2` 离线构建 + UID `65532` 只读自测（无令牌 `401`、错误令牌 `403`、SCS 合法下游令牌穿过 `authorizeService` 进入业务层）；Harbor 标签 `release-34cf5d5906c0c4c1` 回读 **`exact_oci_match=True`**，存量 `release-77948b9db96beffc` 与 `release-5ddb3599a964aa59` 均保留。
- **当前线上镜像（2/2 Ready、0 重启）**：`harbor.bpoc.internal/bpoc/sys@sha256:34cf5d5906c0c4c1d3af1c4020e8b778f036ad457860f5f51b764cadd0be717a`（回退基准 `sha256:7bd88c46c4aaa651d5d8cdc1f9d49d313434f7453ffc6acadcd751a819f544d2`）。
  - 双副本本机探活：`/api/v1/sys/auth/me`=`401`、`/api/v1/sys/configs/effective`（无令牌）=`401`、带非法令牌在 `SYS_SSO_ENABLED=false` 下按 Fail-Closed 返回 `503`。
  - **环境变量与 NetworkPolicy 边界说明**：本次只替换镜像，`SYS_SSO_ENABLED` 仍保持 `false` 未开启（待统一登录窗口注入令牌并落库 `SYS 001` SQL 后再开启）；**集群现有 `NetworkPolicy/sys` 仅放行 `app=portal-bff` 访问 `20982` 且 egress 仅放行 DNS 与 `bpoc-db-drill:5433`**——若要 `iam` 拉取 `sys` 安全策略、`scs`/`wms` 拉取 `/configs/effective`、`sys` 回 `iam` 做 SSO 验票，**须由组长在 NetworkPolicy 中补充相应入站/出站放行规则**（我方未擅改共享 NetworkPolicy）。
- **回退**：`kubectl --kubeconfig=/etc/kubernetes/admin.conf -n bpoc-cloud patch deployment sys --type=json --patch-file=SYS/deploy/bpoc-cloud/rollback-sys.json`
