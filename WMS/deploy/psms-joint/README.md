# 工艺与 WMS 独立联调环境

本目录用于首次联调。面板里的设备、工位、物料、承载与测点值均为测试参数。锁位、收发会写入测试库。禁止把 scope.sql 用于已有库或在真实库存上运行验收脚本。

## 构建和配置

- 使用 Java 17、Maven、Node 和 pnpm。前端目录安装锁定的依赖，执行 pnpm run typecheck 和 pnpm run test:unit。公共构建设置 VITE_WMS_JOINT=1、VITE_PANEL_LAB=0，清除 VITE_PANEL_LOCAL_PASSWORD 和 VITE_DEMO_LOGIN_HINT。先清理构建目录，再执行 pnpm run build 和 mvn -Dexec.skip=true package。发布包去除 .map 文件，检查不包含本机演示口令。客户端只接收公开配置。
- 使用独立 openGauss 6.0.x 实例，PG 兼容模式、UTF8。先建专用空库和无系统管理权限的应用用户。仅本次新库的初始化使用管理员身份。按文件名顺序执行 database/migrations、db/sso、db/v21 下的 SQL，再执行 scope.sql。保留两个不同的 V022 文件。V016、V024、V025、V026 分别涉及入库、安排、扩展与入库绑定。
- 执行前将脚本中完整的数据库标识符 mt_wms 和角色标识符 wms_app、wms_zxj 替换为独立库和独立应用用户，检查 V002 的用户和数据库授权对象。完成后收回 PUBLIC 的库 CONNECT 和 public 模式 CREATE，收回应用用户的模式 CREATE。不要向共享角色授权。
- scope.sql 不导入历史任务、库存或本机账号口令。由库管理员对 LAB 的 operator 单独配置 BCrypt 口令摘要并打开交互登录。LAB_OPERATOR 有收货和发运权限。psms_machine 仅记账，不能登录，绑定 LAB-01 和 LAB-A。
- 参照 wms.env.example 把配置交给运行主机的受限环境文件或密钥管理。增加 WMS_DB_URL、WMS_DB_USERNAME、WMS_DB_PASSWORD，JDBC URL 指定 currentSchema=public。设置 SERVER_PORT，启用 WMS_PSMS_ENABLED 和 WMS_PSMS_EX_ENABLED。两个方向使用独立随机 Bearer 凭据，同一值不能复用。
- 对外仅通过受控 HTTPS 代理，反向代理限制上游来源并重建转发头。WMS_PSMS_GATEWAY_IP 取后端实际 TCP 对端地址。不要开放 Java 或数据库端口。页面与 API 指向同一进程。
- joint 模式默认暂停出站投递，保留待投事件和预留超时回收。确认唯一接收方、证书与访问策略后，设置 WMS_PSMS_CALLBACK_URL 为正式 HTTPS 地址加 /api/integrations/wms/inbound-events，WMS_PSMS_ALLOWED_ORIGIN 仅含协议、域名与可选端口，WMS_PSMS_CALLBACK_ENABLED=true 后重启。不得回填旧调度地址。

## 验收和回退

1. 验证登录、仓库和货主、筒仓及跨位，再用机器身份调用 /api/v1/integrations/psms/ex/candidates。未授权请求应被拒绝。预留探测使用独立编号并释放。
2. 首笔使用新批次，钢材整行重量经双方确认后写入预留的 line.weightKg。仓管确认、分批实收、同批分开发运。按 taskId、instructionId 和 reservationId 查实绩，HTTP 202 仅代表受理。
3. 投递异常先核对回调地址、事件号和当前工艺台账。仓管可对 PENDING 或 BLOCKED 按原事件重试。已送达事件不会被该操作重置。
4. 需要回退时先暂停两侧新单与出站投递，记录未完成任务，保留独立数据库、源文件备份和原发布物。切换入口时一并核对版本和数据库，避免旧服务处理新单。
