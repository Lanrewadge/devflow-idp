#!/bin/sh
# Control plane: short-lived Postgres users for the API, read through AppRole; idempotent
# env: VAULT_ADDR, VAULT_TOKEN, CONTROL_PLANE_DB (host:port/db), BOOTSTRAP_PASSWORD, APPROLE_DIR, CONTROL_PLANE_TTL (optional)
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
. "$HERE/lib.sh"

vault secrets list | grep -q '^database/' || vault secrets enable database
vault auth list | grep -q '^approle/' || vault auth enable approle

if ! vault read database/config/control-plane >/dev/null 2>&1; then
  vault write database/config/control-plane plugin_name=postgresql-database-plugin \
    connection_url="postgresql://{{username}}:{{password}}@${CONTROL_PLANE_DB}?sslmode=disable" \
    username=vault_admin password="$BOOTSTRAP_PASSWORD" allowed_roles=devflow-api password_authentication=scram-sha-256
  # From here on only Vault knows vault_admin's password
  vault write -f database/rotate-root/control-plane
fi
vault write database/roles/devflow-api db_name=control-plane default_ttl="${CONTROL_PLANE_TTL:-1h}" max_ttl=24h \
  creation_statements=@"$HERE/sql/control-plane-create.sql" revocation_statements=@"$HERE/sql/revoke.sql"

vault policy write devflow-api "$HERE/policies/devflow-api.hcl"
# The token outlives every lease it creates, so no lease is cut short by its token
vault write auth/approle/role/devflow-api token_policies=devflow-api token_ttl=25h token_max_ttl=25h secret_id_ttl=0
write_approle devflow-api
echo "Control-plane credentials configured"
