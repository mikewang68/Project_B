# 01 跨工艺入库专项 · 服务器版

## 使用边界

仅供隔离测试实例。启用后该实例的工艺派单和候选查询限于 ST-01、行 01、R16、12 捆、24120 kg。货位为 01-03，统一库跨码 REBAR-BAY-01，对外 SP-01。按条码 BARCODE 登记标签。未约定的实际分配版本留空。普通入库不套用专项收货规则。不可把模拟项目或区域直接替换成真实业务区域。

## 迁移与关闭

1. 先运行 00-preflight.sql。前七张基础表应可见，后四张新增表应均不存在。核对实际仓库、货主、物料、可用承载和服务主体的权限。单靠查到货位不能认定可以开单。
2. 在隔离库备份后，由表所有者在遇错即停的事务会话中单次执行 01-wms-psms.sql。脚本合并 V025、V026、预留绑定和逐捆证据，授权 bpoc_wms_runtime。不得与独立版迁移重复执行。已有同名表时先核对结构。不会创建账号、写测试数据或改公共主数据。
3. 应用连接使用 wms 模式。仅在已确认的测试范围配置 WMS_PSMS_COMPANY_CODE、OWNER_CODE、WAREHOUSE_CODE、ACTOR_CODE、PROJECT_ID、REGION_ID（均带 WMS_PSMS_ 前缀），通过私密配置提供不同的 INBOUND_TOKEN、OUTBOUND_TOKEN。设置 WMS_PSMS_ENABLED=true、WMS_PSMS_EX_ENABLED=true、WMS_PSMS_STEEL01_ENABLED=true 和 WMS_PSMS_CALLBACK_ENABLED=false。禁止叠加便携参数。服务器预检还须设置 WMS_PSMS_PREFLIGHT_ONLY=true 和 WMS_PSMS_GATEWAY_IP 为已确认的来源 IP，配合数据库只读角色。预检只允许查询候选及按编号查询入库任务，禁止过期回收。公共前端使用 VITE_WMS_SHARED=1，不设置 VITE_PSMS_01。
4. 先核对服务身份和候选，确认测试窗口后再预留、派单、仓库确认、分批收货。入库详情由 GET /api/v1/stockin/{orderId}/bundle-mode 决定是否展示逐捆表单。GET /api/v1/stockin/{orderId}/bundles.csv 按单导出，中央身份需 VIEW 和 EXPORT。每批一条收货事件，12 个标签分别关联操作、收货、移动和事件。
5. 停写先停上游、停专项实例，保留对账 CSV 和待投递事件。回退时同时关闭工艺主开关、扩展、专项和回调，不单独关闭专项继续收货。若需恢复结构，使用隔离库备份，禁止清理共享库历史记录。再次开启任何投递前核对积压事件，避免补发测试单。

## 第二阶段开关和操作

01 跨专项默认只读。仅在隔离测试实例明确设置 WMS_PSMS_STEEL01_WRITE_ENABLED=true 并取消只读模式后才可写入。WMS_PSMS_PREFLIGHT_ONLY=true 与写入同时设置会拒绝启动。WMS_PSMS_CALLBACK_ENABLED 默认关闭，关回调时仍记录发件箱，PENDING 不算已送达。

启用回调须同时启用写入，配置 WMS_PSMS_STEEL01_CALLBACK_TASK 为唯一获准任务号，WMS_PSMS_CALLBACK_URL 路径为 /api/integrations/wms/inbound-events。生产和联调配置使用受信 HTTPS 来源，禁止使用 panel 模式。重启生效，启用前检查本任务历史积压。关闭时先停上游及投递实例，核对在途事件，关闭回调开关再启动。不要清空发件箱。

仓管在入库管理的调度到货任务中分配并确认，打开入库单，在 01-03 分两批登记 5 和 7 个唯一标签、实重和凭据。每批后查看对账，异常则停收核查。GET /api/v1/stockin/{orderId}/reconciliation 返回 matched 表示仓储侧一致，complete 还要求收齐及三个回调确认。工艺端实际业务表仍需对方独立核对。

## 本机复测

在 WMS本机开发 目录使用 Java 17 编译后端，在 frontend 执行 vue-tsc --noEmit 和 vite build --outDir ../.run/steel01-static。返回应用根目录执行 python local/psms/server01/local_test.py。可将 NODE_LIB 指向含 playwright 的 node_modules 以增加 Chrome 测试。

脚本复用本机 .run/psms29/WMS01 中的数据库二进制、依赖和测试数据模板，临时加载当前 target/classes 和正式前端，使用 127.0.0.1 的 15486、18086。测试使用 PostgreSQL 和部分统一库结构，非完整 openGauss 环境。只在临时目录初始化，结束后停止并清理。未验证集群网关、真实 IAM、公共库权限和工艺双端落账。

不带参数验证关闭回调。设置 NODE_LIB 后运行 `python local/psms/server01/local_test.py --callback --browser` 验证 Chrome 仓管操作和本机模拟工艺接收。模拟端首次保存部分收货后故意返回 503，检查同事件重试去重。两种模式都在临时库制造并恢复 1 kg 差异。检查截图与逐捆 CSV 见 .run/stage2-*。
