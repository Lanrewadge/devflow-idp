#!/usr/bin/env bash
# Creates the local kind cluster, image registry, Argo CD, Argo Rollouts and the Vault Secrets Operator, plus the deployer's and Vault's tokens; safe to re-run
set -euo pipefail
cd "$(dirname "$0")/.."

CLUSTER=devflow
REGISTRY=devflow-registry
ARGOCD_VERSION=v3.6.7
ROLLOUTS_VERSION=v1.11.0
VSO_VERSION=2.0.0
KIND=${KIND:-kind}
KUBECTL=${KUBECTL:-kubectl}
k() { "$KUBECTL" --context "kind-$CLUSTER" "$@"; }
# Helm only renders the operator chart; without a local helm the official image does it
helm_template() { if command -v helm >/dev/null; then helm template "$@"; else docker run --rm alpine/helm:4.3.3 template "$@"; fi; }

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

for ns in argocd argo-rollouts vault-secrets-operator-system; do
  k create namespace "$ns" --dry-run=client -o yaml | k apply -f - >/dev/null
done
k apply -n argocd --server-side --force-conflicts \
  -f "https://raw.githubusercontent.com/argoproj/argo-cd/$ARGOCD_VERSION/manifests/core-install.yaml" >/dev/null
k apply -n argo-rollouts --server-side --force-conflicts \
  -f "https://github.com/argoproj/argo-rollouts/releases/download/$ROLLOUTS_VERSION/install.yaml" >/dev/null
k wait --for condition=established --timeout 60s crd/applications.argoproj.io crd/applicationsets.argoproj.io \
  crd/appprojects.argoproj.io crd/rollouts.argoproj.io >/dev/null
# Vault is the compose service on the kind network; workloads reach it as http://vault:8200
VSO=$(helm_template vault-secrets-operator vault-secrets-operator --repo https://helm.releases.hashicorp.com --version "$VSO_VERSION" \
  --namespace vault-secrets-operator-system --include-crds --no-hooks \
  --set defaultVaultConnection.enabled=true --set defaultVaultConnection.address=http://vault:8200)
# CRDs first: the chart's default VaultConnection can only be created once they are established
awk 'BEGIN { RS = "\n---\n"; ORS = "\n---\n" } /(^|\n)kind: CustomResourceDefinition/' <<< "$VSO" \
  | k apply --server-side --force-conflicts -f - >/dev/null
k wait --for condition=established --timeout 60s crd/vaultconnections.secrets.hashicorp.com \
  crd/vaultauths.secrets.hashicorp.com crd/vaultdynamicsecrets.secrets.hashicorp.com >/dev/null
k apply -n vault-secrets-operator-system --server-side --force-conflicts -f - <<< "$VSO" >/dev/null

# Poll Git every 10 seconds instead of the default 3 minutes, so releases start promptly without webhooks
k -n argocd patch configmap argocd-cm --type merge \
  -p '{"data":{"timeout.reconciliation":"10s","timeout.reconciliation.jitter":"0s"}}' >/dev/null
k apply -f infrastructure/kubernetes/argocd/ -f infrastructure/kubernetes/deployer-rbac.yaml -f infrastructure/kubernetes/vault-auth.yaml >/dev/null
k -n argocd rollout restart statefulset/argocd-application-controller deployment/argocd-repo-server >/dev/null
k -n argocd rollout status statefulset/argocd-application-controller --timeout 600s
k -n argocd rollout status deployment/argocd-repo-server --timeout 600s
k -n argocd rollout status deployment/argocd-applicationset-controller --timeout 600s
k -n argo-rollouts rollout status deployment/argo-rollouts --timeout 600s
k -n vault-secrets-operator-system rollout status deployment/vault-secrets-operator-controller-manager --timeout 600s

mkdir -p .kind/deployer
until [ -n "$(k -n devflow-system get secret devflow-deployer-token -o jsonpath='{.data.token}')" ]; do sleep 1; done
k -n devflow-system get secret devflow-deployer-token -o jsonpath='{.data.token}' | base64 -d > .kind/deployer/token
k -n devflow-system get secret devflow-deployer-token -o jsonpath='{.data.ca\.crt}' | base64 -d > .kind/deployer/ca.crt
chmod 644 .kind/deployer/token .kind/deployer/ca.crt
# Read by vault-init to configure Vault's Kubernetes auth
mkdir -p .kind/vault-auth
until [ -n "$(k -n devflow-system get secret vault-auth-token -o jsonpath='{.data.token}')" ]; do sleep 1; done
k -n devflow-system get secret vault-auth-token -o jsonpath='{.data.token}' | base64 -d > .kind/vault-auth/token
k -n devflow-system get secret vault-auth-token -o jsonpath='{.data.ca\.crt}' | base64 -d > .kind/vault-auth/ca.crt
chmod 644 .kind/vault-auth/token .kind/vault-auth/ca.crt
echo "Cluster ready: context kind-$CLUSTER, registry localhost:5001, Argo CD $ARGOCD_VERSION, Argo Rollouts $ROLLOUTS_VERSION, Vault Secrets Operator $VSO_VERSION"
