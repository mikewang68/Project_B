# 2026-12-30 WMS 工艺 01 跨发布

公共 wms、wms-sso-api 仅更换后端镜像。wms-web 使用 VITE_WMS_SHARED=1。公共实例的工艺、扩展和回调开关均为 false，未在业务库运行迁移。前端依赖新版后端的 bundle-mode 查询，发布按 wms、wms-sso-api、wms-web 顺序逐个等待就绪，回退按相反顺序。JSON Patch 校验旧镜像摘要，出现差异即停止。SSO 实例沿用 Recreate。

隔离的 wms-psms01 单独使用同版 API 和 openGauss 6.0.6，执行统一库角色、公共模式和 WMS 正式 DDL，再运行 local/psms/server01/01-wms-psms.sql。仅初始化虚拟主数据。启用 PREFLIGHT_ONLY，数据库角色仅有读权限。GET 到货任务查询与 POST 候选查询可用，不运行回调及过期释放。未改动工艺工作负载。此阶段尚不具备开单条件。

源地址、数据库连接参数及服务凭据不入库。Pod IP 变更后须重新核对数据库与工艺来源规则。停用时先停工艺调用，再单独缩容专项实例，核对无在途事务并保留对账证据。公共镜像回退不会自动移除专项资源。