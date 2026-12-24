# DTS -> WMS/SCS 统一 SSO 免登跳转上线归档（2026-12-24）

## 改动内容
1. DTS 前端 `wmsJumpUrl.ts` / `buildScsAlertUrl` / `buildWmsExceptionJumpUrl` / `getCrossSystemLinks`：
   - 所有跳 WMS 链接统一为 `https://wms.bpoc.internal/sso/start?page=WMS:inventory&next=<深链>`（顶部 S2 入口用 `page=WMS:dashboard`）。
   - 所有跳 SCS 链接统一为 `https://scs.bpoc.internal/sso/start?page=SCS:overview&next=<深链>`（顶部 S4 入口不带 next，落 `/overview`）。
   - `next` 深链：筒仓 `/silos?locationCode=SILO-xx&from=dts`；钢材跨 `/spans?locationCode=REBAR-BAY-xx&from=dts`；无编码 `/inventory?from=dts`；SCS 告警 `/safety/alerts?eventId=...&source=dts`。
2. `sso-edge-wms` / `sso-edge-scs`：通过 ConfigMap `sso-cross-domain-deep-link` 以 subPath 挂载新版 `cross_domain_sso.py`（唯一增量为 `deep_link_next` 支持，原文件其余部分与线上逐字节一致）。
3. `dts-web`：保持原镜像 `d80ccf6f...` 不变，通过 ConfigMap `dts-web-sso-assets-20261224`（仅 `index.html` + 6 个变更业务 JS + `default.conf`）挂载到 `/etc/dts-web-assets` 与 `/etc/nginx/conf.d/default.conf`，`location = /dts/` 使用 `rewrite ^ /index.html break` 返回新版入口页，其余模型/Cesium/旧静态资源仍从原镜像目录读取。

## 回滚方法
- 前端回滚：`kubectl -n bpoc-cloud rollout undo deploy/dts-web`（或 `rollout undo` 前把旧 ReplicaSet 的 `spec.template` 重新 apply）。
- SSO Edge `next` 回滚：`kubectl -n bpoc-cloud rollout undo deploy/sso-edge-wms deploy/sso-edge-scs`（移除 `/app/cross_domain_sso.py` 的 subPath 挂载即可恢复纯菜单目标跳转）。

## 2026-12-25 补充：默认数据源固定为 realtime_readonly（防回归）
- **背景问题**：2026-12-24 23:25 首次上线本 ConfigMap 覆盖时，构建命令漏传 `VITE_DEFAULT_DATA_MODE=realtime_readonly`，导致 `DEFAULT_DATA_MODE` 回退为 `offline_sim`，使不带 `?mode=realtime_readonly` 直接访问 `/dts/` 和 `/dts/bigscreen` 的用户默认看到离线仿真推演数据。
- **修复方式**：`DTS/apps/admin/src/services/dtsDataService.ts` 改用 `resolveDefaultDataMode()`（`src/services/dataSourceMode.ts`），**默认恒为 `realtime_readonly`**，仅显式设置 `VITE_DEFAULT_DATA_MODE=offline_sim` 才默认离线仿真（页面“数据源”按钮与 `?mode=offline_sim` 仍可手动切仿真）；新增防回归单测 `tests/defaultDataMode.test.mjs`。
- **构建要求**：`cd DTS/apps/admin && export VITE_DEFAULT_DATA_MODE=realtime_readonly && npx pnpm@9 run build:subpath`（建议仍显式传该变量保持一致）。
- **更新方式（ConfigMap 1MiB 与 annotation 256KB 限制注意）**：
  1. 修改 ConfigMap `dts-web-sso-assets-20261224` 前**必须去掉 `kubectl.kubernetes.io/last-applied-configuration` 注解**（旧版 `kubectl apply` 留下的大注解会让 `replace` 报 `Too long: may not be more than 262144 bytes`）。
  2. 推荐新旧业务 JS 在 ConfigMap 中并存过渡，并根据新构建出的 6 个业务 JS 哈希文件名同步更新 `default.conf` 的精确 `alias` 规则（`index.html` 与 `/dts/index.html` 继续使用 `rewrite ^ /index.html break; root /etc/dts-web-assets;`，不要改带尾斜杠的 `alias` 否则触发 500 重写循环）。
  3. 更新 ConfigMap 后仅修改 `Deployment/dts-web` 的 Pod 模板注解触发滚动（`maxUnavailable=1`，滚动期间无 404），**严禁触碰 `StatefulSet/dts-api` 的 RWO 卷纪律**。
- **实测验证（2026-12-25 00:30 后）**：零 Cookie 全新 Edge 上下文直接打开 `/dts/` 与 `/dts/bigscreen`（不带 `?mode=` 参数），页面均默认显示“只读库联调 GOOD / 只读数据库 GOOD”，不显示“离线仿真”，全部 `/api/v1/dts/*` 轮询返回 200，`dts-api-0/1` 容器 ID 与 PVC 卷完全未变。
