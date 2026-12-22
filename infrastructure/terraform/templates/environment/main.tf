# Root module the DevFlow Terraform worker runs for each environment; the worker writes backend.hcl and terraform.tfvars.json
terraform {
  required_version = ">= 1.10"
  backend "s3" {}
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.75.0"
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

output "hostname" {
  value = module.environment.hostname
}

output "app_security_group_id" {
  value = module.environment.app_security_group_id
}

output "database_endpoint" {
  value = module.environment.database_endpoint
}

output "image_repository_url" {
  value = module.environment.image_repository_url
}
