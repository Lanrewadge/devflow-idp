# Production Vault on HCP: a private cluster in a HashiCorp Virtual Network peered with the platform VPC; planned and tested, never applied here
terraform {
  required_version = ">= 1.10"
  backend "s3" {}
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.75.0"
    }
    hcp = {
      source  = "hashicorp/hcp"
      version = "0.115.0"
    }
  }
}

variable "region" {
  type    = string
  default = "eu-west-2"
}

variable "state_bucket" {
  type = string
}

variable "hvn_cidr" {
  description = "Must not overlap the platform VPC or anything peered with it"
  type        = string
  default     = "172.25.16.0/20"
}

variable "vault_tier" {
  type    = string
  default = "standard_small"
}

provider "aws" {
  region = var.region
}

# Credentials come from HCP_CLIENT_ID and HCP_CLIENT_SECRET (a service principal), never from variables
provider "hcp" {}

data "terraform_remote_state" "platform" {
  backend = "s3"
  config = {
    bucket = var.state_bucket
    key    = "platform/terraform.tfstate"
    region = var.region
  }
}

data "aws_vpc" "platform" {
  id = data.terraform_remote_state.platform.outputs.vpc_id
}

data "aws_caller_identity" "current" {}

resource "hcp_hvn" "this" {
  hvn_id         = "devflow"
  cloud_provider = "aws"
  region         = var.region
  cidr_block     = var.hvn_cidr
}

# No public endpoint: only the platform VPC (EKS, the Terraform workers, the control plane) reaches Vault
resource "hcp_vault_cluster" "this" {
  cluster_id      = "devflow"
  hvn_id          = hcp_hvn.this.hvn_id
  tier            = var.vault_tier
  public_endpoint = false
}

resource "hcp_aws_network_peering" "platform" {
  hvn_id          = hcp_hvn.this.hvn_id
  peering_id      = "devflow-platform"
  peer_vpc_id     = data.aws_vpc.platform.id
  peer_account_id = data.aws_caller_identity.current.account_id
  peer_vpc_region = var.region
}

resource "aws_vpc_peering_connection_accepter" "hcp" {
  vpc_peering_connection_id = hcp_aws_network_peering.platform.provider_peering_id
  auto_accept               = true
  tags                      = { Name = "devflow-hcp-vault", "devflow:managed-by" = "devflow" }
}

resource "hcp_hvn_route" "platform" {
  hvn_link         = hcp_hvn.this.self_link
  hvn_route_id     = "devflow-platform"
  destination_cidr = data.aws_vpc.platform.cidr_block
  target_link      = hcp_aws_network_peering.platform.self_link
  depends_on       = [aws_vpc_peering_connection_accepter.hcp]
}

# Private subnets use the VPC's main route table
resource "aws_route" "to_hvn" {
  route_table_id            = data.aws_vpc.platform.main_route_table_id
  destination_cidr_block    = hcp_hvn.this.cidr_block
  vpc_peering_connection_id = hcp_aws_network_peering.platform.provider_peering_id
  depends_on                = [aws_vpc_peering_connection_accepter.hcp]
}

output "vault_private_endpoint" {
  value = hcp_vault_cluster.this.vault_private_endpoint_url
}
