# Root module the DevFlow Terraform worker runs for each environment; the worker writes backend.hcl and terraform.tfvars.json
terraform {
  required_version = ">= 1.10"
  backend "s3" {}
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.75.0"
    }
    vault = {
      source  = "hashicorp/vault"
      version = "5.14.0"
    }
    postgresql = {
      source  = "cyrilgdn/postgresql"
      version = "1.27.0"
    }
  }
}

variable "region" {
  type = string
}

variable "local_endpoint" {
  type    = string
  default = ""
}

variable "state_bucket" {
  type = string
}

variable "team" {
  type = string
}

variable "project" {
  type = string
}

variable "environment" {
  type = string
}

variable "runtime" {
  type = string
}

variable "database" {
  type = string
}

variable "cpu_millicores" {
  type = number
}

variable "memory_mib" {
  type = number
}

variable "enable_rds" {
  type    = bool
  default = true
}

variable "enable_ecr" {
  type    = bool
  default = true
}

variable "workload_db_host" {
  description = "Shared PostgreSQL that stands in for RDS where RDS is unavailable; empty when there is none"
  type        = string
  default     = ""
}

variable "database_credentials_ttl" {
  type    = number
  default = 3600
}

variable "database_credentials_max_ttl" {
  type    = number
  default = 86400
}

provider "aws" {
  region                      = var.region
  s3_use_path_style           = var.local_endpoint != ""
  skip_credentials_validation = var.local_endpoint != ""
  skip_requesting_account_id  = var.local_endpoint != ""
  skip_metadata_api_check     = var.local_endpoint != ""

  endpoints {
    ec2            = var.local_endpoint
    rds            = var.local_endpoint
    route53        = var.local_endpoint
    s3             = var.local_endpoint
    secretsmanager = var.local_endpoint
    sts            = var.local_endpoint
  }

  default_tags {
    tags = {
      "devflow:managed-by"  = "devflow"
      "devflow:team"        = var.team
      "devflow:project"     = var.project
      "devflow:environment" = var.environment
    }
  }
}

# Address and token come from VAULT_ADDR and VAULT_TOKEN; nothing is contacted until a Vault resource needs it
provider "vault" {
  skip_child_token       = true
  skip_get_vault_version = true
}

# Login comes from PGUSER and PGPASSWORD: a Vault-issued user the worker revokes after the job, never stored in a plan
provider "postgresql" {
  host            = var.workload_db_host == "" ? "127.0.0.1" : var.workload_db_host
  port            = 5432
  database        = "postgres"
  sslmode         = "disable"
  superuser       = false
  connect_timeout = 15
}

data "terraform_remote_state" "platform" {
  backend = "s3"
  config = merge(
    {
      bucket = var.state_bucket
      key    = "platform/terraform.tfstate"
      region = var.region
    },
    [{}, {
      endpoints                   = { s3 = var.local_endpoint }
      use_path_style              = true
      skip_credentials_validation = true
      skip_requesting_account_id  = true
      skip_metadata_api_check     = true
    }][var.local_endpoint == "" ? 0 : 1]
  )
}

module "environment" {
  source             = "../../modules/environment"
  team               = var.team
  project            = var.project
  environment        = var.environment
  runtime            = var.runtime
  database           = var.database
  cpu_millicores     = var.cpu_millicores
  memory_mib         = var.memory_mib
  enable_rds         = var.enable_rds
  enable_ecr         = var.enable_ecr
  vpc_id             = data.terraform_remote_state.platform.outputs.vpc_id
  vpc_cidr           = data.terraform_remote_state.platform.outputs.vpc_cidr
  private_subnet_ids = data.terraform_remote_state.platform.outputs.private_subnet_ids
  dns_zone_id        = data.terraform_remote_state.platform.outputs.dns_zone_id
  dns_zone           = data.terraform_remote_state.platform.outputs.dns_zone
}

locals {
  database_mode = var.database != "postgresql" ? "" : var.enable_rds ? "rds" : var.workload_db_host != "" ? "local" : ""
}

module "database_access" {
  source                = "../../modules/database-access"
  count                 = local.database_mode == "" ? 0 : 1
  name                  = "${var.team}-${var.project}-${var.environment}"
  namespace             = "${var.team}-${var.environment}"
  service_account       = var.project
  mode                  = local.database_mode
  rds_endpoint          = module.environment.database_endpoint
  rds_database          = replace(var.project, "-", "_")
  rds_master_secret_arn = module.environment.database_secret_arn
  ttl_seconds           = var.database_credentials_ttl
  max_ttl_seconds       = var.database_credentials_max_ttl
}

output "hostname" {
  value = module.environment.hostname
}

output "app_security_group_id" {
  value = module.environment.app_security_group_id
}

output "database_endpoint" {
  value = local.database_mode == "local" ? var.workload_db_host : module.environment.database_endpoint
}

output "image_repository_url" {
  value = module.environment.image_repository_url
}

output "database_name" {
  value = local.database_mode == "" ? null : module.database_access[0].database_name
}

output "database_credentials_path" {
  value = local.database_mode == "" ? null : module.database_access[0].credentials_path
}

output "database_credentials_ttl" {
  value = local.database_mode == "" ? null : module.database_access[0].credentials_ttl
}

output "vault_auth_role" {
  value = local.database_mode == "" ? null : module.database_access[0].vault_auth_role
}
