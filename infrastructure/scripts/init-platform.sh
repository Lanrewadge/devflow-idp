#!/bin/sh
# Bootstraps state bucket and queues, then applies the shared platform; usage: init-platform.sh (env: LOCAL_ENDPOINT, REGION)
set -eu
SRC=${TF_ROOT:-/terraform}
TF_ROOT=/tmp/devflow-terraform
rm -rf "$TF_ROOT" && cp -R "$SRC" "$TF_ROOT"
REGION=${REGION:-eu-west-2}
LOCAL_ENDPOINT=${LOCAL_ENDPOINT:-}
export TF_IN_AUTOMATION=1 TF_INPUT=0

cd "$TF_ROOT/bootstrap"
terraform init -no-color
terraform apply -no-color -auto-approve -var "region=$REGION" -var "local_endpoint=$LOCAL_ENDPOINT"

cd "$TF_ROOT/platform"
cat > /tmp/platform-backend.hcl <<EOF
bucket       = "devflow-terraform-state"
key          = "platform/terraform.tfstate"
region       = "$REGION"
encrypt      = true
use_lockfile = true
EOF
if [ -n "$LOCAL_ENDPOINT" ]; then
  cat >> /tmp/platform-backend.hcl <<EOF
endpoints                   = { s3 = "$LOCAL_ENDPOINT" }
use_path_style              = true
skip_credentials_validation = true
skip_requesting_account_id  = true
skip_metadata_api_check     = true
EOF
fi
terraform init -no-color -reconfigure -backend-config=/tmp/platform-backend.hcl
terraform apply -no-color -auto-approve -var "region=$REGION" -var "local_endpoint=$LOCAL_ENDPOINT"

# The Terraform worker runs as a non-root user and only reads the shared plugin cache, so fill it with the environment template's providers here
cd "$TF_ROOT/templates/environment"
terraform init -no-color -backend=false >/dev/null
echo "Platform ready"
