# DTS TaskID 三维纯动画回放与多路视频监控公共中心上线归档（2026-12-25）

## 1. 本批变更内容（Harbor 保持只读，零新镜像推送）
1. **DTS → SYS 只读与自埋点通道**：
   - 新增独立 `Secret/dts-sys-integration-token`（key `SYS_DTS_READONLY_TOKEN`），并在 `Secret/sys-runtime` 的 `sso-inbound-service-tokens` 中增量追加对应令牌（保留既有令牌不变），滚动 `Deployment/sys` 后已重钉 `Endpoints/sys-browser-fixed` 至 node4 Ready SYS Pod。
   - 新增增量 `NetworkPolicy/dts-to-sys-ingress`（仅放行 `app=dts-api` 访问 `app=sys` TCP `20982`，不改动任何既有 NP）。
   - 新增 `Service/dts-sys-local`（`internalTrafficPolicy: Local` → `app=sys:20982`），规避 node4/node5 跨节点 Pod 网络丢包，使 `dts-api-0`（node5）与 `dts-api-1`（node4）分别直连本节点 SYS 副本。
2. **DTS 后端只读网关（`ConfigMap/dts-sso-gateway-code` + `StatefulSet/dts-api` RWO 串行升级）**：
   - 保留 `opengauss_readonly_bridge.py` 与 `psms_readonly_adapter.py`，更新 `dts_readonly_server.py`，新增 `dts_replay_gateway.py`、`dts_video_gateway.py`；
   - 新增纯 GET 回放接口 `/api/v1/dts/replay/tasks`、`/tasks/{taskId}/timeline`、`/telemetry`（均校验 `DTS_SESSION` Cookie，匿名 401；`do_POST` 严格保持 405 `READONLY_SYSTEM`）；
   - 新增纯 GET 视频接口（对齐 `SYS-E-12`）：`/api/v1/dts/video/cameras|live-url|recordings|playback-url|config`；
   - 放开 `DEFAULT_CAD_CAMERAS` 6 路硬编码限制至 8 路（补齐 `CAM-07/08`）并动态保留 SCS 扩展机位；
   - 严格按 RWO 纪律 `scale 0 → 确认 0 Pod 与 2 块 PV 的 VolumeAttachment 清零 → patch env（保留命名端口 http:20989）→ scale 1 Ready → scale 2 Ready` 上线，原 `inbox.sqlite` 579 条记录完好。
3. **`Deployment/sso-edge-dts` 补挂深链补丁**：
   - 补挂既有 `ConfigMap/sso-cross-domain-deep-link`（`subPath: cross_domain_sso.py` → `/app/cross_domain_sso.py`），使从 SYS 点「去 DTS 三维回放」经 `/sso/start?page=DTS:home&next=/dts/?taskId=...&replay=1` 免登后完整保留 `taskId` 与 `replay=1` 参数。
4. **`Deployment/dts-web` 无损热更（`ConfigMap/dts-web-sso-assets-20261224`）**：
   - 在实验室 `bpoc-node6` 以 `VITE_DEFAULT_DATA_MODE=realtime_readonly` 完成全量构建；
   - 利用镜像内置 `nginx/1.27.5` 的 `gzip_static always; gunzip on;` 将 18 个新增/变更 JS/CSS 资源与前序 6 个线上过渡 chunk 压缩放入 `binaryData`（CM 总大小约 746 KB < 1 MiB），并更新 `default.conf` 精确路由，零 404 且不触碰原镜像大 vendor 文件。

## 2. 验证实证摘要
- 后端 Python 单测（`node6`）：7 个套件共 **51/51 PASS**；
- 前端纯 TS 单测（`node6`）与类型检查：**26/26 PASS**、`vue-tsc --noEmit` 0 错误；
- 双 Pod 内部实测：`dts-api-0`（node5）与 `dts-api-1`（node4）均 `inboxEventCount=579`、`camerasCount=8`、`liveMatchedStorage=53`、`STANDARD_SYS_I_13`、直连 `dts-sys-local` 200；
- 真实 Edge 浏览器全链路 E2E（A~E 全过）：
  - SYS `/maintain/logs` → 点击「去 DTS 三维回放」→ 零密码落至 `https://dts.bpoc.internal/dts/?taskId=SYS-CFG-20261225&replay=1`（定位耗时 **250 ms ≤ 5s**）；
  - 播放/暂停/4x 倍速/步进/样例异常一键定位全通，回放期间非 GET 请求 = **0**；
  - openGauss `bpoc_integrated_v10` 只读复核 `sys.sys_task_event_log` 已落库 12 条带 64 位 SHA-256 哈希的 `DTS/CLICK` 审计记录，且三维驱动步骤保持 9 步无套娃；
  - `/dts/video-wall` 8 路同屏、双击放大 `CAM-07` 切 `MAIN 1080p`、ESC 还原、时间段检索 `UNBOUND_NVR`、码流测算 `10.37 TB` 与 `?embed=1` 无边框嵌入全部通过；
  - `POST /api/v1/dts/replay/tasks`、`/video/cameras`、`/alerts` 全部 405 `READONLY_SYSTEM`，默认打开 `/dts/` 与 `/dts/bigscreen` 保持 `realtime_readonly`。

## 3. 回退指引
- 回退前端：从 `node4:/var/lib/pgsql/backups/dts_web_replay_video_20261225_121003/` 恢复 `cm_dts-web-sso-assets-20261224.json` 并 `kubectl -n bpoc-cloud rollout undo deploy/dts-web`；
- 回退 `sso-edge-dts`：`kubectl -n bpoc-cloud rollout undo deploy/sso-edge-dts`；
- 回退 `dts-api`：先恢复 `node4:/var/lib/pgsql/backups/dts_replay_video_gw_20261225_120829/cm_dts-sso-gateway-code.json`，再按 RWO 串行纪律 `scale 0 → 等 VA 清零 → 恢复 sts_dts-api.json → scale 1 → scale 2`；
- 回退 SYS 令牌：从 `node4:/var/lib/pgsql/backups/dts_sys_token_20261225_120612/secret_sys-runtime.json` 恢复并滚动 `deploy/sys` 后重钉 `endpoints/sys-browser-fixed`。
