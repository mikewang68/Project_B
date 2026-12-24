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
