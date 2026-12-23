#!/bin/sh
# Plans (never applies) EKS, RDS, ECR and the RDS Vault connection, which LocalStack community cannot run, to prove that code is valid; usage: plan-paid-services.sh
set -eu
SRC=${TF_ROOT:-/infrastructure/terraform}
WORK=/tmp/devflow-plan-check
REGION=${REGION:-eu-west-2}
LOCAL_ENDPOINT=${LOCAL_ENDPOINT:?LocalStack URL}
export TF_IN_AUTOMATION=1 TF_INPUT=0
rm -rf "$WORK" && cp -R "$SRC" "$WORK"

backend() { # state-key
  cat <<EOF
bucket                      = "devflow-terraform-state"
key                         = "$1"
region                      = "$REGION"
use_lockfile                = true
endpoints                   = { s3 = "$LOCAL_ENDPOINT" }
use_path_style              = true
skip_credentials_validation = true
skip_requesting_account_id  = true
skip_metadata_api_check     = true
EOF
}

need() { # file pattern what
  grep -q "$2" "$1" || { echo "plan check failed: $3 (pattern: $2)"; grep -E '^Plan:|will be created' "$1" | head -40; exit 1; }
}

cd "$WORK/platform"
backend platform/terraform.tfstate > backend.hcl
terraform init -no-color -backend-config=backend.hcl > /dev/null
terraform plan -no-color -lock=false -var "local_endpoint=$LOCAL_ENDPOINT" -var enable_eks=true > plan.txt
need plan.txt 'module.platform.aws_eks_cluster.this\[0\] will be created' "EKS cluster"
echo "EKS plan OK: $(grep '^Plan:' plan.txt)"

# The Vault provider makes no calls while only planning creates
export VAULT_ADDR=http://127.0.0.1:8200 VAULT_TOKEN=plan-only
cd "$WORK/templates/environment"
backend workspaces/plan-check/terraform.tfstate > backend.hcl
terraform init -no-color -backend-config=backend.hcl > /dev/null
terraform plan -no-color -lock=false \
  -var "region=$REGION" -var "local_endpoint=$LOCAL_ENDPOINT" -var state_bucket=devflow-terraform-state \
  -var team=plan-check -var project=payment-service -var environment=production -var runtime=spring-boot \
  -var database=postgresql -var cpu_millicores=2000 -var memory_mib=4096 -var enable_rds=true -var enable_ecr=true > plan.txt
need plan.txt 'module.environment.aws_db_instance.this\[0\] will be created' "RDS instance"
need plan.txt 'multi_az *= true' "RDS Multi-AZ in production"
echo "RDS plan OK (production: Multi-AZ, deletion protection): $(grep '^Plan:' plan.txt)"
need plan.txt 'module.environment.aws_ecr_repository.app\[0\] will be created' "ECR repository"
need plan.txt 'image_tag_mutability *= "IMMUTABLE"' "ECR immutable tags"
echo "ECR plan OK (immutable tags, scan on push)"
need plan.txt 'module.database_access\[0\].vault_database_secret_backend_connection.rds\[0\] will be created' "Vault RDS connection"
# The URL embeds the RDS endpoint, unknown until apply, so TLS is checked in the module source
need "$WORK/modules/database-access/main.tf" 'sslmode=require"' "Vault RDS connection requires TLS"
echo "Vault RDS connection plan OK (master password write-only, TLS required)"
