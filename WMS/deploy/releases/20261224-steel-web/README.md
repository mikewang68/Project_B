# 钢材跨位网页发布 · 2026-12-24

- 源码提交 `a23eb899167e1d05f04206d25fd18c7c523346b1`，构建范围为 `WMS/frontend`，共享构建开关 `VITE_WMS_SHARED=1`，不含本机登录参数和源映射。
- 目标为 `bpoc-cloud` 的 `Deployment/wms-web` 容器 `web`。服务器保留实时台账与 DTS 定位，模拟演示单独生成示例货位，布局只保存在当前浏览器标签页。切回实时台账或刷新后回到真实数据。演示不调用写接口。
- `local/027_span_layout.sql`、`LabSpanLayout` 与演示控制器的更改仅供已有本机演示库使用。共享环境不执行该迁移，不变更 API 镜像、SSO、S1、数据库和访问权限。
- 旧镜像 `harbor.bpoc.internal/bpoc/wms-web@sha256:2d9a01b3c74de60b14b58d7d94698557249a57402cde16239e464c160c8b0d97`。
- 新镜像 `harbor.bpoc.internal/bpoc/wms-web@sha256:43cb119937ff110aeac11279a70d4e27d7fab16ec27a34d54e996fe6c4b0010b`，标签 `release-43cb119937ff110a`。
- 入口脚本 `index-Av604v5w.js`，面板 `PanelPage-C9nn8JIO.js` 的 SHA-256 为 `13065c2d2e9f399f53d8655b36ee95f0c93c7bf53b4abc02eacccc945a9da56a`。

在已获授权的集群上下文中，从本目录执行。两个补丁均校验容器名和当前镜像，若版本已变化则停止并重新核对。

```sh
kubectl -n bpoc-cloud patch deployment wms-web --type=json --patch-file deploy.json
kubectl -n bpoc-cloud rollout status deployment/wms-web --timeout=180s
```

检查两个就绪副本和 HTTPS 入口的首页、跨位、筒仓及引用脚本。登录后检查实时跨位、模拟演示和返回实时台账。若发布异常且仍为本次镜像，确认旧镜像可拉取后执行回退。

```sh
kubectl -n bpoc-cloud patch deployment wms-web --type=json --patch-file rollback.json
kubectl -n bpoc-cloud rollout status deployment/wms-web --timeout=180s
```

## 共享侧栏菜单补充

共享站从 `wms.auth_menu` 加载导航。若库存查询可用但缺少筒仓管理和钢材跨位，在整合库中核对 `inventory` 的读取权限及现有菜单备份后执行 [menus.sql](menus.sql)。此脚本仅补齐缺失的两条导航配置，与库存查询共用 `inventory:read`。已存在的同编码或同路径菜单不会覆盖。核对结果应包括 `/silos`、`/spans`、`/inventory` 且均已启用。登录后刷新会话即可看到新入口。

原始共享版也支持这两条路由，回退到该版网页可保留菜单。如需撤回导航，只对本次实际新增且尚未更改的记录按备份核对后停用。共享环境不得运行本机模拟库初始化脚本。
