# WMS 对接 SYS 参数与任务日志 · 2026-12-25

以 c4f52bf 的 13×10 库位和 EX02 按跨汇总为基线。共享构建设置 VITE_WMS_SHARED=1。后端镜像用于 wms 和 wms-sso-api，网页镜像用于 wms-web。部署补丁仅包含镜像摘要与 Secret 引用。

## 发布

1. 在 bpoc_integrated_v10 执行一次 install.sql。确认 bpoc_wms_app 具备队列表读写权限。表随业务事务落库，必须在服务更新前准备好。
2. 确认 bpoc-cloud 的 wms-sys-integration-token 已包含 sys-base-url 和 sys-service-token。已有 wms-to-sys 双向规则。网页登录使用独立的 wms-sso，当前未受出口隔离，额外用 kubectl create -f sso-ingress.json 放行该标签到 sys TCP 20982。
3. 按 wms、wms-sso-api、wms-web 顺序执行下列命令。先检查两个 API 未重复配置 WMS_SYS 环境变量，并备份当前 Deployment 到受控目录。镜像不匹配时停止并重新比对。

    kubectl -n bpoc-cloud patch deployment <名称> --type=json --patch-file deploy-<名称>.json
    kubectl -n bpoc-cloud rollout status deployment/<名称> --timeout=300s

4. 验证 /api/v1/panels/sys-params 取参来源为 SYS、EX02 返回 53 个跨级与筒仓对象。按同一 taskId 核对 WMS 发送状态、SYS 日志与 DTS 时间轴。演示布局只读，不自动调整实际货位。超期天数先展示，起算规则待定。无上游任务的移库使用 WMS-MOVE-加移库单号。

## 回退

按网页、SSO 后端、普通后端顺序将上面的补丁名换为 rollback-<名称>.json。已在本次集群完成服务端 dry-run。回退前核对镜像和环境变量位置，确认没有其他调用方依赖新增网络策略后才删除该策略。保留队列表与业务历史，排查未送达事件。回退不会撤销已完成的业务。
