#!/usr/bin/env bash
# Creates the local kind cluster, image registry, Argo CD and Argo Rollouts, and the deployer's read-only token; safe to re-run
set -euo pipefail
cd "$(dirname "$0")/.."

CLUSTER=devflow
REGISTRY=devflow-registry
ARGOCD_VERSION=v3.6.7
ROLLOUTS_VERSION=v1.11.0
KIND=${KIND:-kind}
KUBECTL=${KUBECTL:-kubectl}
k() { "$KUBECTL" --context "kind-$CLUSTER" "$@"; }

if ! docker inspect "$REGISTRY" >/dev/null 2>&1; then
  docker run -d --restart=always --name "$REGISTRY" -p 127.0.0.1:5001:5000 registry:3 >/dev/null
fi
if ! grep -qx "$CLUSTER" <<< "$("$KIND" get clusters 2>/dev/null)"; then
  "$KIND" create cluster --name "$CLUSTER" --config infrastructure/kubernetes/kind-config.yaml --wait 120s
fi
# Nodes pull localhost:5001/... from the registry container, the same way they would pull from ECR
for node in $("$KIND" get nodes --name "$CLUSTER"); do
  docker exec "$node" mkdir -p /etc/containerd/certs.d/localhost:5001
  printf '[host."http://%s:5000"]\n' "$REGISTRY" | docker exec -i "$node" cp /dev/stdin /etc/containerd/certs.d/localhost:5001/hosts.toml
done
docker network connect kind "$REGISTRY" 2>/dev/null || true

for ns in argocd argo-rollouts; do
  k create namespace "$ns" --dry-run=client -o yaml | k apply -f - >/dev/null
done
k apply -n argocd --server-side --force-conflicts \
  -f "https://raw.githubusercontent.com/argoproj/argo-cd/$ARGOCD_VERSION/manifests/core-install.yaml" >/dev/null
k apply -n argo-rollouts --server-side --force-conflicts \
  -f "https://github.com/argoproj/argo-rollouts/releases/download/$ROLLOUTS_VERSION/install.yaml" >/dev/null
k wait --for condition=established --timeout 60s crd/applications.argoproj.io crd/applicationsets.argoproj.io \
  crd/appprojects.argoproj.io crd/rollouts.argoproj.io >/dev/null

# Poll Git every 10 seconds instead of the default 3 minutes, so releases start promptly without webhooks
k -n argocd patch configmap argocd-cm --type merge \
  -p '{"data":{"timeout.reconciliation":"10s","timeout.reconciliation.jitter":"0s"}}' >/dev/null
k apply -f infrastructure/kubernetes/argocd/ -f infrastructure/kubernetes/deployer-rbac.yaml >/dev/null
k -n argocd rollout restart statefulset/argocd-application-controller deployment/argocd-repo-server >/dev/null
k -n argocd rollout status statefulset/argocd-application-controller --timeout 600s
k -n argocd rollout status deployment/argocd-repo-server --timeout 600s
k -n argocd rollout status deployment/argocd-applicationset-controller --timeout 600s
k -n argo-rollouts rollout status deployment/argo-rollouts --timeout 600s

mkdir -p .kind/deployer
until [ -n "$(k -n devflow-system get secret devflow-deployer-token -o jsonpath='{.data.token}')" ]; do sleep 1; done
k -n devflow-system get secret devflow-deployer-token -o jsonpath='{.data.token}' | base64 -d > .kind/deployer/token
k -n devflow-system get secret devflow-deployer-token -o jsonpath='{.data.ca\.crt}' | base64 -d > .kind/deployer/ca.crt
chmod 644 .kind/deployer/token .kind/deployer/ca.crt
echo "Cluster ready: context kind-$CLUSTER, registry localhost:5001, Argo CD $ARGOCD_VERSION, Argo Rollouts $ROLLOUTS_VERSION"
