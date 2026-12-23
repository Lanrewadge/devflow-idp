# Vault-issued database users for one environment, synced into its namespace by the Vault Secrets Operator
terraform {
  required_providers {
    aws = {
      source = "hashicorp/aws"
    }
    vault = {
      source = "hashicorp/vault"
    }
    postgresql = {
      source = "cyrilgdn/postgresql"
    }
  }
}

variable "name" {
  description = "team-project-environment"
  type        = string
}

variable "namespace" {
  type = string
}

variable "service_account" {
  type = string
}

variable "mode" {
  description = "local: a database on the shared workload-db through Vault's workloads connection; rds: the environment's RDS instance"
  type        = string

  validation {
    condition     = contains(["local", "rds"], var.mode)
    error_message = "mode must be local or rds."
  }
}

variable "rds_endpoint" {
  type    = string
  default = null
}

variable "rds_database" {
  type    = string
  default = null
}

variable "rds_master_secret_arn" {
  type    = string
  default = null
}

variable "rds_master_password_version" {
  description = "Bump when RDS rotates the master secret, so Vault receives the new password"
  type        = number
  default     = 1
}

variable "workloads_connection" {
  description = "Vault database connection to the shared workload-db, configured by vault-init"
  type        = string
  default     = "workloads"
}

variable "kubernetes_auth_mount" {
  type    = string
  default = "kubernetes"
}

variable "ttl_seconds" {
  type = number
}

variable "max_ttl_seconds" {
  type = number
}

locals {
  local = var.mode == "local"
  role  = "env-${var.name}"
  # Postgres identifiers stop at 63 bytes; long names keep a hash so they stay unique
  flat     = replace(var.name, "-", "_")
  database = length(local.flat) > 50 ? "${substr(local.flat, 0, 41)}_${substr(sha1(var.name), 0, 8)}" : local.flat
  owner    = "${local.database}_owner"
  revocation = [
    "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '{{name}}';",
    "DROP ROLE IF EXISTS \"{{name}}\";",
  ]
}

# Owns the database and every table in it; nobody logs in as it, Vault-issued users act as it through SET ROLE
resource "postgresql_role" "owner" {
  count = local.local ? 1 : 0
  name  = local.owner
  login = false
}

resource "postgresql_database" "this" {
  count = local.local ? 1 : 0
  name  = local.database
  owner = postgresql_role.owner[0].name
}

# Other environments' users must not even connect
resource "postgresql_grant" "no_public_connect" {
  count       = local.local ? 1 : 0
  database    = postgresql_database.this[0].name
  role        = "public"
  object_type = "database"
  privileges  = []
}

# Lets Vault create users inside the owner role
resource "postgresql_grant_role" "vault" {
  count             = local.local ? 1 : 0
  role              = "vault_admin"
  grant_role        = postgresql_role.owner[0].name
  with_admin_option = true
}

# RDS keeps the master password in Secrets Manager; it reaches Vault write-only, never Terraform state
ephemeral "aws_secretsmanager_secret_version" "master" {
  count     = local.local ? 0 : 1
  secret_id = var.rds_master_secret_arn
}

resource "vault_database_secret_backend_connection" "rds" {
  count         = local.local ? 0 : 1
  backend       = "database"
  name          = local.role
  allowed_roles = [local.role]

  postgresql {
    connection_url      = "postgresql://{{username}}:{{password}}@${var.rds_endpoint}:5432/${var.rds_database}?sslmode=require"
    username            = "app"
    password_wo         = jsondecode(ephemeral.aws_secretsmanager_secret_version.master[0].secret_string)["password"]
    password_wo_version = var.rds_master_password_version
  }
}

resource "vault_database_secret_backend_role" "app" {
  backend     = "database"
  name        = local.role
  db_name     = local.local ? var.workloads_connection : vault_database_secret_backend_connection.rds[0].name
  default_ttl = var.ttl_seconds
  max_ttl     = var.max_ttl_seconds
  creation_statements = local.local ? [
    "CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE \"${local.owner}\";",
    "ALTER ROLE \"{{name}}\" SET role = '${local.owner}';",
    ] : [
    "CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}';",
    "GRANT CONNECT ON DATABASE \"${var.rds_database}\" TO \"{{name}}\";",
    "GRANT USAGE, CREATE ON SCHEMA public TO \"{{name}}\";",
    "GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO \"{{name}}\";",
  ]
  revocation_statements = local.revocation

  depends_on = [postgresql_grant_role.vault, postgresql_database.this]
}

resource "vault_policy" "app" {
  name   = local.role
  policy = <<-EOT
    path "database/creds/${local.role}" {
      capabilities = ["read"]
    }
  EOT
}

# Only the workload's own service account, in its own namespace, can log in for these credentials
resource "vault_kubernetes_auth_backend_role" "app" {
  backend                          = var.kubernetes_auth_mount
  role_name                        = local.role
  bound_service_account_names      = [var.service_account]
  bound_service_account_namespaces = [var.namespace]
  audience                         = "vault"
  token_policies                   = [vault_policy.app.name]
  token_ttl                        = 600
}

output "database_name" {
  value = local.local ? postgresql_database.this[0].name : var.rds_database
}

output "credentials_path" {
  value = "database/creds/${vault_database_secret_backend_role.app.name}"
}

output "credentials_ttl" {
  value = var.ttl_seconds
}

output "vault_auth_role" {
  value = vault_kubernetes_auth_backend_role.app.role_name
}
