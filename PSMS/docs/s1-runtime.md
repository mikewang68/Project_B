# 工艺管理 S1 运行说明

使用 Linux amd64 和 Node 24。交付目录内保留 server.mjs 与 web/。独立模式不发送外部工单，不加载真实子系统配置。示例 JSON 不含服务凭据。

## 独立测试

设置 GY_S1_ONLY=1、GY_PUBLIC_ORIGIN（HTTPS 源，不带尾斜杠）、GY_GATEWAY_KEY（从密钥管理注入的独立随机密钥）及 PROCESS_DEMO_DB（独占可写卷中的 SQLite 绝对路径）。使用 node server.mjs 启动。默认监听回环 5182，集群模板通过 GY_S1_POD_IP 指定 Pod 地址并监听 8080。使用单副本和 Recreate 保证仅一个写入者。

网关保留外部 Host 和 Origin，移除客户端 X-Process-Gateway，完成用户鉴权后注入同名密钥头。禁止将密钥放入前端。验证 GET /livez、/readyz 和 /actuator/health，登录后访问 /process/tasks，检查 /process-data 同源读写及重启后的持久化。健康响应不能证明业务路由已经接通。

## 上线与回退

构建与镜像检查见 deploy/bpoc/README.md。先核对工作负载、路由、存储和网关身份。原调度的静态前端和旧后端端口不适配此模式。独立实例验收后再切换批准的入口。异常时恢复原路由、镜像摘要和配置，保全新台账。真实联调另用独立台账和获准的服务认证。
