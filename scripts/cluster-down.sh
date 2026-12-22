#!/usr/bin/env bash
# Deletes the local kind cluster, its registry and the exported deployer token
set -euo pipefail
cd "$(dirname "$0")/.."
"${KIND:-kind}" delete cluster --name devflow
docker rm -f devflow-registry >/dev/null 2>&1 || true
rm -rf .kind
