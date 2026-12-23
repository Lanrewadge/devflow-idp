# The HCP provider cannot plan without an HCP account, so both providers are mocked: this checks the wiring, offline and for free
mock_provider "hcp" {
  mock_resource "hcp_hvn" {
    defaults = {
      self_link = "/project/devflow/hashicorp.network.hvn/devflow"
    }
  }
  mock_resource "hcp_aws_network_peering" {
    defaults = {
      provider_peering_id = "pcx-0123456789abcdef0"
      self_link           = "/project/devflow/hashicorp.network.peering/devflow-platform"
    }
  }
  mock_resource "hcp_vault_cluster" {
    defaults = {
      vault_private_endpoint_url = "https://devflow.private.vault.example.hashicorp.cloud:8200"
    }
  }
}

mock_provider "aws" {
  mock_data "aws_vpc" {
    defaults = {
      id                  = "vpc-0123456789abcdef0"
      cidr_block          = "10.0.0.0/16"
      main_route_table_id = "rtb-0123456789abcdef0"
    }
  }
  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
    }
  }
}

override_data {
  target = data.terraform_remote_state.platform
  values = {
    outputs = {
      vpc_id = "vpc-0123456789abcdef0"
    }
  }
}

variables {
  state_bucket = "devflow-terraform-state"
}

run "the_cluster_is_private_and_peered_with_the_platform_vpc" {
  command = plan

  assert {
    condition     = hcp_vault_cluster.this.public_endpoint == false
    error_message = "Vault must not have a public endpoint"
  }
  assert {
    condition     = hcp_aws_network_peering.platform.peer_vpc_id == "vpc-0123456789abcdef0" && hcp_aws_network_peering.platform.peer_account_id == "123456789012"
    error_message = "The HVN must peer with the platform VPC in this account"
  }
  assert {
    condition     = hcp_hvn_route.platform.destination_cidr == "10.0.0.0/16"
    error_message = "The HVN must route to the platform VPC"
  }
  assert {
    condition     = aws_route.to_hvn.route_table_id == "rtb-0123456789abcdef0" && aws_route.to_hvn.destination_cidr_block == "172.25.16.0/20"
    error_message = "The platform's private subnets must route to the HVN"
  }
}

run "routes_use_the_accepted_peering" {
  command = apply

  assert {
    condition     = aws_route.to_hvn.vpc_peering_connection_id == "pcx-0123456789abcdef0"
    error_message = "The VPC route must go through the HCP peering"
  }
  assert {
    condition     = aws_vpc_peering_connection_accepter.hcp.auto_accept
    error_message = "The peering must be accepted on the AWS side"
  }
  assert {
    condition     = hcp_hvn_route.platform.target_link == hcp_aws_network_peering.platform.self_link
    error_message = "The HVN route must target the peering"
  }
}

