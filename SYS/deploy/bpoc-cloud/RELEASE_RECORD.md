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


## 4. 切库上线批次（2026-12-23 21:xx，`2fbd23e9` 源码构建）— SYS 接入整合库 `bpoc_integrated_v10` 可写账号 `bpoc_sys_app`

- **背景**：按组长统一指令，SYS 数据源从旧 `bpoc-db-drill` openGauss 只读库（`sys_cloud_ro`）切换到整合库 `bpoc_integrated_v10` 的 `sys` schema（含 V2.2 分层作用域约束 `ck_v22_*_scope_shape` 与复合唯一索引 `uk_sys_config_key_scope`，已预置工种字典 6 项），使用可写账号 `bpoc_sys_app`。
- **适配改动（提交 `2fbd23e9`，SYS 40/40 单测 PASS）**：
  - 驱动：`opengauss-jdbc-6.0.0`（URL 保持 `jdbc:postgresql://...` 前缀），实测 `PROJECT`/`REGION_SYSTEM` 分层配置写入、字典写入、`sys_operation_log` 插入全部在整合库约束下通过；
  - `SYS_IAM_DIRECT_SCHEMA_ACCESS=false`：整合库 `bpoc_sys_app` 按组长最小权限规则**禁止访问 `iam` schema**，开启该开关后本地 JWT 直查 `iam.iam_user` 的路径关闭（返回标准 401 而非 500 SQL 权限异常），`self-menu` 走受控兜底不查 `iam`；后续开启 V2 中央 SSO 时 `resolveCentral` 直接使用 IAM 断言中的 `userContext`，不访问 `iam` 表；
  - `authorizeService`（仅用于只读 `/configs/effective` 与 `/configs/security-policy`）与交互式 SSO 开关解耦：注入 `SYS_SSO_INBOUND_SERVICE_TOKENS`（引用 `Secret/sys-runtime` 的 `sso-inbound-service-tokens` 键，`optional: true`，密码不进 Git）后，下游持有效服务令牌可读取配置（错误令牌 403，未配令牌 503 Fail-Closed），`/auth/sso/exchange` 登录仍受 `SYS_SSO_ENABLED` 控制；
  - `securityPolicy()` 直接按全局作用域读取 `security.*`/`session.*`（避免 `owner_app_code='SYS'` 过滤把 `owner_app_code='GLOBAL'` 的安全参数漏掉）。
- **网络放行**：新建独立增量策略 `networkpolicy-sys-integrated-db-egress.yaml`（仅放行 `app=sys` 出站至整合库 VIP `TCP 15432`），先例为平台 12-08 为 `wms` 新建的 `wms-db-cm-egress`；**不修改存量 `NetworkPolicy/sys` 任何规则**。
- **镜像**：`harbor.bpoc.internal/bpoc/sys@sha256:366f23b00a58951571a711c1216c726d9a6eff2de73ed5233ae6e2c5033a0052`（标签 `release-366f23b00a589515`），Harbor 回读 `exact_oci_match=True`。
- **回退基线**：上一线上镜像 `harbor.bpoc.internal/bpoc/sys@sha256:34cf5d5906c0c4c1d3af1c4020e8b778f036ad457860f5f51b764cadd0be717a`（已确认保留在 Harbor）；切库前旧 SYS 库全量 `gs_dump` 备份 `bn4:/var/lib/pgsql/backups/sys_old_og_backup_20261223_210852.tar.gz`；`rollback-sys.json` 一键恢复旧镜像、旧 URL 和 `sys_cloud_ro` 账号。


> **切库实测结果（2026-12-23 21:13 完成上线）**：`Deployment/sys` **2/2 Ready、0 重启**，线上镜像 `harbor.bpoc.internal/bpoc/sys@sha256:366f23b00a58951571a711c1216c726d9a6eff2de73ed5233ae6e2c5033a0052`；在整合库实测 `PROJECT` 覆盖配置插入、查询、删除全通过（0 残留）；双副本 `/configs/effective?projectId=PROJECT_C&...`（携带入站服务令牌）=`200`（返回 14 项生效配置，含工种/运行监测配置）、`/configs/security-policy`=`200`（正确返回 7 项安全/会话策略）、错误令牌=`403`、无令牌=`401`、未登录 `/auth/me`=`401`。数据库 URL 经 `Service/integrated-db`（`integrated-db.bpoc-cloud.svc.cluster.local:15432`）接入，配套独立出站 NetworkPolicy `sys-integrated-db-egress` 已生效。
