# EHMS 公网发布记录 — EHMS-public-20261226-r1

公网入口：[设备健康管理系统](https://ehms.bproject.de5.net/ehm/)。本次同步只涉及仓库 `EHMS/`，不变更其他子系统、共享统一门户或 IAM 权限。

- 从清单逐台建档，支持独立设备、设备档案、BOM 和测点。设备详情以二维图呈现可追溯的部件与测点；规划未映射和模拟状态不视为现场证据。
- 健康评估和诊断工作台提供设备级 AI 辅助入口。授权范围内按设备、时窗和测点取证，模型输出供人工核查；证据不足或模型不可用时保留人工流程。同步源码不意味着公网模型与历史业务已通过实测。
- 工艺协同代码保留确认过的读取和证据边界。生产控制、仓储分配、现场联锁、铁路放行仍由权威系统负责。本次未启用外部推送或本地运行模拟。

## 镜像与配置

| 容器 | 已部署镜像摘要 | 可回退摘要 |
| --- | --- | --- |
| `ehms-sso/api` | `sha256:ae2506a8342d46ca8b945e601263d51acac0d814af754fb02880b0da5e156410` | `sha256:d063a484dfab5e8239814e1c6cbee1faf89ea06eb11525be1e46d3cd9db0685a` |
| `ehms-web/web` | `sha256:2c52febbb3772abb0ecf08a1eea3e3d2f500dae224c177484839ab13490a3aea` | `sha256:31640a6fbc173c3499c34a62bfa147b0eeb857694a16ddaa2f5b12c23e06a666` |

构建运行 JAR 使用 `source/backend/pom.xml` 的 `bpoc-opengauss` 配置，并使用 Java 17。已发布的 JAR SHA-256：`a7c28ab28db0e22db9dc7d1498c53a8149cc254d094eb38fdae1da81b6301641`；包含 openGauss JDBC 6.0.0，不包含另一套 PostgreSQL JDBC、H2 或 RocketMQ。信任根证书由部署平台线下提供，数据库、IAM 及模型凭据由受管环境注入。不得把凭据、信任库或生产数据库写进制品或本仓库。

`EHMS/web/` 保留本地功能及测试入口。生成公网前端时，在独立的构建工作副本从仓库根执行 `git -c core.autocrlf=false apply EHMS/deploy/bpoc-cloud/web-public.patch`，再到 `EHMS/` 校验 `sha256sum -c deploy/bpoc-cloud/WEB-SHA256SUMS`。覆盖层锁定统一认证、公网门户和移动链接，加入版本标记，未将本地登录作为公网回退方式。`nginx.conf` 适配非 root、只读根和 `/ehm/`，公开 API 及 SSO 采用现有路由。

部署时仅换指定容器的镜像字段；必须保留 `ehms-sso` 的 `edge`、Secret、服务、路由、IAM 和数据源引用。回退用已记录的旧镜像摘要，不回滚或清除已提交业务数据。公网验证涵盖首页、移动工作台、AI/示意图资源精确摘要、SSO 探活与匿名拦截；历史时序仍依赖 openGemini，未将其报为已验收。

## 规划数据导入

已把经校验的 248 台设备、248 份档案、1,742 个部件和 2,269 个未启用、未映射测点同步到 `PROJECT_B / EHMS_DEMO`。保留既有历史记录，不改其他区域或子系统。未迁移本地认证、影子审计、模拟历史或告警/工单。`catalog/` 保存可审计的只读导出与定版导入工具，**不包含数据库、导出数据或账号**。

导入工具只接受已审核的指定批次摘要。先用 `ExportCatalog.java` 从被授权的 H2 副本做只读提取，再用 `validate-catalog.py` 验证父子关联和未启用测点。经授权的操作人员应指定 `EHMS_MIGRATION_JDBC_URL`、`PGUSER` 和受控注入的 `PGPASSWORD`，用 openGauss JDBC 6.0.0 启动 `ImportPlanningCatalog.java --plan <export.tsv>` 只读预检；只有审批后才可使用 `--apply`。同批次逐条一致时不会再写入；发生键冲突时拒绝覆盖。原始文件和导出数据只应保存在授权的工作目录。

统一门户的 EHMS 目录精简仍是独立待发布事项；此版本不变更共享门户资产、菜单表或用户授权。
