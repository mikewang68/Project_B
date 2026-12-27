# WMS 2026-12-27 智能体 AI 功能修复发布单

## 变更概述

修复共享集群 `bpoc-cloud` 中 WMS 仓储智能体（`/#/agent`）无法使用的问题：

1. **后端接口与权限修复（`wms` / `wms-sso-api`）**
   - 新增 `GET /api/v1/agent/config` 只读状态接口（仅返回 `enabled`、`baseUrl`、`model`、`apiKeyConfigured`、`apiKeyLast4`、`timeoutSeconds`、`source`，不暴露原始密钥）。
   - `WmsCentralScope` 放行 `GET/HEAD /api/v1/agent/config`，并统一对齐 `WmsAgentAuthorization` 与 `WmsCentralScope`：允许非只读 `L1_SUPER` 平台管理员及单系统 `WMS` 授权用户使用智能体对话，继续严格拦截 `L1_READONLY`（`403`）及多系统 `L2_PROJECT` 账号。
2. **前端配置态修复（`wms-web`）**
   - `AgentView.vue` 将无法保存的旧配置表单改为只读「模型服务状态」面板，消除 `/#/agent` 首屏 `403` 报错横幅。
3. **运行密钥与集群内网模型网关代理（零宿主机防火墙改动）**
   - 在 `bpoc-cloud` 创建 `Secret/wms-agent-runtime`（密钥由运维手工注入，严禁入库），配置 `WMS_AGENT_ENABLED=true`、`WMS_AGENT_TIMEOUT_SECONDS=55`。
   - 因 `bpoc-node4` 宿主机 `bpoc_kube_forward_lock` 锁死 Pod 直接出站至 `192.168.101.11:18047`，且 `bpoc-node6`（`192.168.101.74`）已获内网模型网关白名单放行，通过纯 K8s `Deployment/wms-agent-model-proxy`（`nodeSelector: bpoc-node6`）+ `Service/wms-agent-model-proxy` + 双向最小权限 `NetworkPolicy` 转发 `/v1/models` 与 `/v1/chat/completions`，不修改任何宿主机 nftables/firewalld 规则。

## 镜像摘要（不可变 Digest）

- `wms` / `wms-sso-api`：`harbor.bpoc.internal/bpoc/wms-unified@sha256:1397658bebcbcff52860de927722aa7074a6d83b5d4e2cc1e47a3ec6d671f1ca`
- `wms-web` / `wms-agent-model-proxy`：`harbor.bpoc.internal/bpoc/wms-web@sha256:a1806190e491ddd54def07e1b2e7ec615d14f857083f3018e76fd904004147da`

## 变更文件

- `wms-agent-model-proxy.yaml`：节点 6 模型网关代理 `ConfigMap` / `Deployment` / `Service` 与双向 `NetworkPolicy`
- `deploy-wms.json` / `deploy-wms-sso-api.json` / `deploy-wms-web.json`：三项 Deployment JSON Patch
- `rollback-wms.json` / `rollback-wms-sso-api.json` / `rollback-wms-web.json`：三项经 `--dry-run=server` 校验的回退 JSON Patch

## 回退命令

```bash
kubectl -n bpoc-cloud patch deploy wms --type=json --patch-file rollback-wms.json
kubectl -n bpoc-cloud patch deploy wms-sso-api --type=json --patch-file rollback-wms-sso-api.json
kubectl -n bpoc-cloud patch deploy wms-web --type=json --patch-file rollback-wms-web.json
kubectl delete -f wms-agent-model-proxy.yaml
```
