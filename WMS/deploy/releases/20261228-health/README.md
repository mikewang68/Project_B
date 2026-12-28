# 设备健康演示 · 2026-12-28

基于 main 4ee872d，以 VITE_WMS_SHARED=1 构建，仅更新 bpoc-cloud 的 wms-web。发布和回退 JSON Patch 均校验原镜像。保留智能体和 SSO。Harbor 保持可读可写。

统一门户进入筒仓管理或钢材跨位，点击模拟演示、故障与检修演示。退出演示清空故障。实时台账未接入现场健康数据。公共版用标签页内的模拟数据，不向后端发送事件，不会改变真实作业或库存。待 EHMS 确认正式认证、点表和字段后再做双端联调。

本机 LAB 的 LabHealth 和 PanelController 仅用于独立实验环境。共享集群未启用 dev,panel 或替换后端。local/ehms/verify-panel.cjs 用于本机样例库。

公网回归使用 check-health.cjs，需设置 NODE_LIB 指向含 Playwright 的依赖目录，WMS_TEST_USER 为有看板权限的统一门户账号，密码通过标准输入提供。截图仅本机留存。
