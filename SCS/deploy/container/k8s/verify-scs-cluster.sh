#!/usr/bin/env bash
# Read-only bpoc-cloud inspection helper for scs-web (and scs backend once deployed).
# Follows 服务器详细技术信息.md §11.2 and 开发标准流程.md §3.1 / §3.3.
# Never mutates cluster state; prints current image digests to record rollback baselines.
set -Eeuo pipefail

KCFG="${1:-${KUBECONFIG:-}}"
[[ -n "$KCFG" && -f "$KCFG" ]] || {
  echo "Usage: $0 <path-to-bpoc-readonly-kubeconfig>" >&2
  exit 1
}

kube_read() {
  kubectl --kubeconfig="$KCFG" --request-timeout=10s -n bpoc-cloud "$@"
}

echo "=== 1. Deployment image baseline (save before rollout for rollback) ==="
kube_read get deployment scs-web -o jsonpath='{range .spec.template.spec.containers[*]}{.name}{" "}{.image}{"\n"}{end}'
if kube_read get deployment scs >/dev/null 2>&1; then
  echo "--- scs backend ---"
  kube_read get deployment scs -o jsonpath='{range .spec.template.spec.containers[*]}{.name}{" "}{.image}{"\n"}{end}'
else
  echo "--- scs backend: Deployment/scs not yet created in bpoc-cloud ---"
fi

echo ""
echo "=== 2. Pods & running imageID ==="
kube_read get pods -l app=scs-web -o 'custom-columns=NAME:.metadata.name,NODE:.spec.nodeName,READY:.status.containerStatuses[*].ready,IMAGE:.status.containerStatuses[*].imageID'
if kube_read get deployment scs >/dev/null 2>&1; then
  kube_read get pods -l app=scs -o 'custom-columns=NAME:.metadata.name,NODE:.spec.nodeName,READY:.status.containerStatuses[*].ready,IMAGE:.status.containerStatuses[*].imageID'
fi

echo ""
echo "=== 3. Service & EndpointSlices ==="
kube_read get service scs-web
kube_read get endpointslices -l kubernetes.io/service-name=scs-web \
  -o jsonpath='{range .items[*].endpoints[*]}{.nodeName}{" ready="}{.conditions.ready}{"\n"}{end}'

echo ""
echo "=== 4. Recent Warning Events ==="
kube_read get events --field-selector type=Warning --sort-by=.metadata.creationTimestamp | tail -n 20
