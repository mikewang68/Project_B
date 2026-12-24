# bpoc-cloud 线上 ConfigMap 启动器与防回退挂载归档（重要！重建前必读）

> 归档时间：2026-12-25（从线上集群 `bpoc-cloud` / namespace `bpoc-cloud` 实盘导出，与线上 ConfigMap `sso-portal-launcher` 字节一致）。
> **严禁把本目录内容替换回不带挂载的旧镜像/干净 Deployment 模板**，否则以下线上功能会立即回退出故障。

---

## 1. 为什么这份归档存在（防回退背景）

项目第 26 次组会（2026-12-24）确定后续推进“成员改完代码提交 GitHub → 自主打镜像 → 推 Harbor → 上线”的自助发布机制（董博涵出部署文档）。
但目前线上 `IAM / 统一门户 / SYS / DTS` 仍有**一部分关键运行时逻辑靠 ConfigMap 挂载覆盖在存量镜像上运行**（当时 Harbor 只读/RGW 写超时无法推新镜像，且跨节点 Pod 网络存在丢包）：

- **Harbor 当前仍处于只读模式**（namespace `harbor` 中 `harbor-registry` 的 `registry-config` 卷来自只读 ConfigMap `harbor-registry`）。在 Harbor 恢复标准写入并重新构建正式镜像、且确认镜像内代码包含以下全部逻辑之前，**任何 `kubectl apply` 重建 Deployment / StatefulSet 的操作都必须保留现有 ConfigMap `volumes` 和 `volumeMounts`**！

## 2. 本目录归档的线上关键启动器脚本

`ConfigMap/sso-portal-launcher`（被 **6 个 Deployment 的 6 个容器**挂载到 `/etc/sso-launcher`）包含：

| 文件 | 作用 | 挂载它的工作负载（容器名 `edge` 或 `bff`） |
|---|---|---|
| `start_portal.py` | ① 建立 `/var/lib/bff/artifacts/frontend/portal -> /etc/portal-frontend` 软链接（否则门户静态资源找不到）；② 把 `e21_bff.py` 内 `127.0.0.1:{IAM_PORT}`、`127.0.0.1:{SYS_PORT}` 替换为集群内网 Service 地址；③ **DTS SSO HARDEN**：把兜底注入的假 DTS 节点 `"entryBaseUrl": base_url,` 改为 `"https://dts.bpoc.internal/dts/"`、 `"ssoEnabled": False,` 改为 `True`；④ 以 `__main__` 执行改写后的 `/app/e21_bff.py` | `Deployment/sso-central-portal`（容器 `bff`，command `["python3", "/etc/sso-launcher/start_portal.py"]`） |
| `start_edge.py` | 包装 `EdgeBridge` 设置 `allow_http=True`（允许容器间 HTTP `centralOrigin`/回环 HTTP 通信）、监听 `0.0.0.0:<port>`（而非仅 127.0.0.1，否则 K8s Service/HAProxy 访问不到） | `sso-edge-dts`、`sso-edge-iam`、`sso-edge-scs`、`sso-edge-sys`、`sso-edge-wms`（容器 `edge`，command `["python3", "/etc/sso-launcher/start_edge.py"]`） |

- **实测确认**（2026-12-25）：线上 `/app/e21_bff.py` 内 `"entryBaseUrl": base_url,` 和 `"ssoEnabled": False,` 各精确出现 1 次（带逗号、多行缩进），`start_portal.py` 的两条硬编码补丁 **100% 命中生效**。
- 如果重建 `sso-central-portal` 时丢失 `launcher` 挂载而直接跑默认入口（`/app/e21_bff.py`），会导致：门户前端软链接缺失、IAM/SYS 请求打 `127.0.0.1` 失败（连接拒绝）、DTS 兜底节点退回 `ssoEnabled: false` 且指向门户自己 → **门户“进入功能”全部异常或乱跳**！
- 如果重建上述任一 `sso-edge-*` 时丢失 `launcher` 挂载，默认 `cross_domain_sso.main()` 监听 `127.0.0.1` 且 `allow_http=False` → **外部 Service 无法访问（Endpoints 虽 Ready 但连接超时/503）且 HTTPS 跳转校验失败**。

## 3. 当前全部依赖 ConfigMap 挂载运行的关键工作负载（快照见 JSON）

详细容器挂载与环境变量名清单（**不含任何 Secret 值**，仅列 env 名称与 ConfigMap/Secret 名称）见：
[`live-workload-mounts-snapshot-20261225.json`](./live-workload-mounts-snapshot-20261225.json)

重点摘要：

1. **`StatefulSet/dts-api`（2 副本，`podManagementPolicy=Parallel`）**：
   - 运行代码不是镜像内文件，而是 `ConfigMap/dts-sso-gateway-code` 挂载到 `/app_sso`，command `["/usr/bin/python3", "/app_sso/dts_readonly_server.py"]`（这 3 个 Python 文件已与 Git `DTS/deploy/` 哈希核对一致）。
   - **RWO 纪律**：若必须重启 `dts-api`，只能 `scale 0` → 确认两个 Pod 消失且对应两块 PV 的 `VolumeAttachment` 全部消失 → `scale 1` 等 `dts-api-0` Ready → `scale 2` 等 `dts-api-1` Ready。严禁同时删两个 Pod，严禁删 `ports: [{name: http, containerPort: 20989}]`。
2. **`Deployment/dts-web`（2 副本）**：
   - 通过 `ConfigMap/dts-web-sso-assets-20261224` 挂载 `/etc/dts-web-assets` 目录 + subPath 覆盖 `/etc/nginx/conf.d/default.conf`，向浏览器返回新版前端页面与跳转逻辑（默认 `realtime_readonly`、外跳走 `/sso/start`）。
   - 只改注解或 ConfigMap 后滚动 `dts-web` Deployment 即可（普通 Deployment，不受 RWO 限制）。
3. **`Deployment/sso-edge-wms` 与 `Deployment/sso-edge-scs`**：
   - 容器 `edge` 额外挂载 ConfigMap **`sso-cross-domain-deep-link`** 以 subPath 覆盖 `/app/cross_domain_sso.py`（提供 `next` 同源深链跳转支持）。修改这两个 Deployment 时必须保留这个 `volumeMount`，否则 DTS 深链（跳筒仓/钢材跨/告警详情自动弹抽屉）会失效。

## 4. 自助发版前检查清单

- [ ] 更新 Harbor 写入窗口前先确认 Harbor `readonly.enabled` 与 RGW 存储状态（未经组长/董博涵确认不得擅自解锁只读）。
- [ ] 如需打正式镜像上线：确保 `deploy/isolated-gateway`（含本目录两个 launcher 对应逻辑合并进镜像入口或镜像内 `e21_bff.py`）、`DTS/deploy/` 代码已打入新镜像；**新镜像与 ConfigMap 覆盖内容等价后，才可清理对应的临时覆盖挂载**。
- [ ] 任何 Deployment 修改优先用 `kubectl patch` 局部修改或编辑原 Deployment 保留 `volumes` / `volumeMounts` / 命名 `ports` / `readinessProbe`；**删除或替换列表必须用 `--type=json` JSON Patch 并写全完整对象**。
- [ ] IAM 重启后必须核对 `endpoints/iam-browser-fixed` 指向当前 Ready 且在 node6 的 IAM Pod IP；SYS 重启后必须核对 `endpoints/sys-browser-fixed` 指向当前可达的 Ready SYS Pod IP。

## 5. 回归测试

```bash
cd deploy/isolated-gateway
python -m unittest -v test_bpoc_cloud_launcher.py test_cross_domain_sso.py test_deep_link_next.py test_gateway_routes.py
```

当前 **50/50 全部通过**。
