#!/bin/sh
# Workloads: per-job admin logins for the Terraform worker on workload-db, and Kubernetes auth for the Vault Secrets Operator; idempotent
# env: VAULT_ADDR, VAULT_TOKEN, WORKLOAD_DB (host:port/db), BOOTSTRAP_PASSWORD, APPROLE_DIR, KUBERNETES_HOST, KUBERNETES_AUTH_DIR
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
. "$HERE/lib.sh"

vault secrets list | grep -q '^database/' || vault secrets enable database
vault auth list | grep -q '^approle/' || vault auth enable approle
vault auth list | grep -q '^kubernetes/' || vault auth enable kubernetes

if ! vault read database/config/workloads >/dev/null 2>&1; then
  # env-* roles are written by Terraform per environment; no other connection accepts them
  vault write database/config/workloads plugin_name=postgresql-database-plugin \
    connection_url="postgresql://{{username}}:{{password}}@${WORKLOAD_DB}?sslmode=disable" \
    username=vault_admin password="$BOOTSTRAP_PASSWORD" allowed_roles="terraform,env-*" password_authentication=scram-sha-256
  vault write -f database/rotate-root/workloads
fi
vault write database/roles/terraform db_name=workloads default_ttl=30m max_ttl=2h \
  creation_statements=@"$HERE/sql/terraform-create.sql" revocation_statements=@"$HERE/sql/revoke.sql"

vault policy write terraform-worker "$HERE/policies/terraform-worker.hcl"
vault write auth/approle/role/terraform-worker token_policies=terraform-worker token_ttl=3h token_max_ttl=3h secret_id_ttl=0
write_approle terraform-worker

# Vault checks each workload's service account token with the cluster's TokenReview API
vault write auth/kubernetes/config kubernetes_host="$KUBERNETES_HOST" \
  kubernetes_ca_cert=@"$KUBERNETES_AUTH_DIR/ca.crt" token_reviewer_jwt=@"$KUBERNETES_AUTH_DIR/token"
echo "Workload credentials configured"
