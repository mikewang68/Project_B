# 钢材 13 跨 10 货位真库升级与 WMS-EX02 按跨汇总发布 · 2026-12-25

- **目标**：在 `bpoc-cloud` 共享环境将钢材 13 跨实时台账升级为每跨 10 个正式存放位（`01-01..13-10`，共 130 存放位）+ 3 个非存储位置（转接区 / 汽车通道 / 禁放区），与本机看板布局对齐；同时改造 `WMS-EX02`（`DtsInventoryRepository`）按 `wms_work_area.code`（`REBAR-BAY-01..13`）自动向上汇总，保证 DTS 三维大屏持续精确命中 53/53（40 筒仓 + 13 钢材跨）且零断线；顺手移除 `PanelPage.vue` 顶部「模拟演示 / 返回实时台账」按钮的 `plain` 属性修复蓝底蓝字对比度问题。
- **新镜像**：
  - `harbor.bpoc.internal/bpoc/wms-unified@sha256:6003cec8af4309469c22a6dceb80caec78cf0028f641ac952c9cd1149ab2174e`（`release-6003cec8af430946`，供 `Deployment/wms` 与 `Deployment/wms-sso-api`）
  - `harbor.bpoc.internal/bpoc/wms-web@sha256:6fc3e1c24a7ad8a45db282374848bed3fd7763019b02e0bb1d8c5676322fda14`（`release-6fc3e1c24a7ad8a4`，供 `Deployment/wms-web`）
- **上一稳定镜像（回退目标）**：
  - `harbor.bpoc.internal/bpoc/wms-unified@sha256:f44a7dc7bad40a17b5186ecfb0ec60b2408e87f9cd1210da4b99827d669b2c5f`
  - `harbor.bpoc.internal/bpoc/wms-web@sha256:43cb119937ff110aeac11279a70d4e27d7fab16ec27a34d54e996fe6c4b0010b`

## 滚动更新顺序（先升后端，再切库位）

```sh
kubectl -n bpoc-cloud patch deployment wms --type=json --patch-file deploy-wms.json
kubectl -n bpoc-cloud patch deployment wms-sso-api --type=json --patch-file deploy-wms-sso-api.json
kubectl -n bpoc-cloud patch deployment wms-web --type=json --patch-file deploy-wms-web.json
kubectl -n bpoc-cloud rollout status deployment/wms --timeout=180s
kubectl -n bpoc-cloud rollout status deployment/wms-sso-api --timeout=180s
kubectl -n bpoc-cloud rollout status deployment/wms-web --timeout=180s
```

后端就绪并核验 `WMS-EX02` 53/53 后，在整合库 `bpoc_integrated_v10` 执行幂等脚本 [seed-steel-13x10-slots.sql](seed-steel-13x10-slots.sql)（不动 40 座筒仓和真实业务数据）。

## 回退

如需恢复每跨单库位与上一版镜像，先在整合库执行 [rollback-steel-13x10-slots.sql](rollback-steel-13x10-slots.sql)，再执行：

```sh
kubectl -n bpoc-cloud patch deployment wms --type=json --patch-file rollback-wms.json
kubectl -n bpoc-cloud patch deployment wms-sso-api --type=json --patch-file rollback-wms-sso-api.json
kubectl -n bpoc-cloud patch deployment wms-web --type=json --patch-file rollback-wms-web.json
kubectl -n bpoc-cloud rollout status deployment/wms --timeout=180s
kubectl -n bpoc-cloud rollout status deployment/wms-sso-api --timeout=180s
kubectl -n bpoc-cloud rollout status deployment/wms-web --timeout=180s
```
