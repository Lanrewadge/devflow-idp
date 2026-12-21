# Shared platform root; state lives in S3 under platform/terraform.tfstate (backend settings passed at init)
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
  type    = string
  default = "eu-west-2"
}

variable "local_endpoint" {
  type    = string
  default = ""
}

variable "enable_eks" {
  type    = bool
  default = false
}

provider "aws" {
  region                      = var.region
  s3_use_path_style           = var.local_endpoint != ""
  skip_credentials_validation = var.local_endpoint != ""
  skip_requesting_account_id  = var.local_endpoint != ""
  skip_metadata_api_check     = var.local_endpoint != ""

  endpoints {
    ec2     = var.local_endpoint
    eks     = var.local_endpoint
    iam     = var.local_endpoint
    route53 = var.local_endpoint
    s3      = var.local_endpoint
    sts     = var.local_endpoint
  }

  default_tags {
    tags = { "devflow:managed-by" = "devflow", "devflow:layer" = "platform" }
  }
}

module "platform" {
  source             = "../modules/platform"
  name               = "devflow"
  availability_zones = ["${var.region}a", "${var.region}b"]
  enable_eks         = var.enable_eks
}

output "vpc_id" {
  value = module.platform.vpc_id
}

output "vpc_cidr" {
  value = module.platform.vpc_cidr
}

output "private_subnet_ids" {
  value = module.platform.private_subnet_ids
}

output "dns_zone_id" {
  value = module.platform.dns_zone_id
}

output "dns_zone" {
  value = module.platform.dns_zone
}
