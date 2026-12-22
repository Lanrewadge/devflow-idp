#!/usr/bin/env bash
# Creates the GitOps user and repository in Gitea and seeds the workload chart; safe to re-run, never touches apps/
set -euo pipefail
: "${GITEA_URL:?}" "${GITOPS_USER:?}" "${GITOPS_PASSWORD:?}"

if ! grep -qx "$GITOPS_USER" <<< "$(gitea admin user list 2>/dev/null | awk '{print $2}')"; then
  gitea admin user create --admin --username "$GITOPS_USER" --password "$GITOPS_PASSWORD" \
    --email "$GITOPS_USER@devflow.internal" --must-change-password=false >/dev/null
fi

AUTH="$GITOPS_USER:$GITOPS_PASSWORD"
if [ "$(curl -s -o /dev/null -w '%{http_code}' -u "$AUTH" "$GITEA_URL/api/v1/repos/$GITOPS_USER/gitops")" = 404 ]; then
  curl -fsS -u "$AUTH" -H 'Content-Type: application/json' "$GITEA_URL/api/v1/user/repos" \
    -d '{"name":"gitops","private":true,"default_branch":"main","description":"Desired state for DevFlow workloads, synced by Argo CD"}' >/dev/null
fi

WORK=$(mktemp -d /tmp/gitops.XXXXXX)
git -c credential.helper= clone -q "${GITEA_URL/:\/\//://$AUTH@}/$GITOPS_USER/gitops.git" "$WORK" 2>/dev/null
cd "$WORK"
git config user.name DevFlow
git config user.email devflow@devflow.internal
git checkout -q -B main
rm -rf charts/workload
mkdir -p charts apps
cp -R /infrastructure/gitops/charts/workload charts/workload
cp /infrastructure/gitops/README.md README.md
touch apps/.gitkeep
git add -A
if ! git diff --cached --quiet; then
  git commit -qm "Update the workload chart"
  git push -q origin main
fi
echo "GitOps repository ready: $GITEA_URL/$GITOPS_USER/gitops"
