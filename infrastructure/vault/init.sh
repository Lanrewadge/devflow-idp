#!/bin/sh
# docker compose one-shot: initialise and unseal the local Vault, then configure it; safe to re-run after a restart
# The unseal key and root token stay in the vault-bootstrap volume; a real deployment would use auto-unseal and revoke root
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
BOOT=${VAULT_BOOTSTRAP_DIR:-/vault/bootstrap}

until vault status >/dev/null 2>&1 || [ $? -eq 2 ]; do sleep 1; done

if [ ! -s "$BOOT/init.json" ]; then
  if vault status 2>/dev/null | grep -Eq '^Initialized +true'; then
    echo "Vault is initialised but $BOOT/init.json is gone; run docker compose down -v to start again" >&2
    exit 1
  fi
  vault operator init -key-shares=1 -key-threshold=1 -format=json > "$BOOT/init.json.tmp"
  mv "$BOOT/init.json.tmp" "$BOOT/init.json"
  chmod 0600 "$BOOT/init.json"
fi
FLAT=$(tr -d ' \n' < "$BOOT/init.json")
UNSEAL_KEY=$(echo "$FLAT" | sed -E 's/.*"unseal_keys_b64":\["([^"]+)".*/\1/')
VAULT_TOKEN=$(echo "$FLAT" | sed -E 's/.*"root_token":"([^"]+)".*/\1/')
export VAULT_TOKEN
vault operator unseal "$UNSEAL_KEY" >/dev/null

vault audit list 2>/dev/null | grep -q '^stdout/' || vault audit enable -path=stdout file file_path=stdout
sh "$HERE/configure-control-plane.sh"
sh "$HERE/configure-workloads.sh"
echo "Vault ready"
