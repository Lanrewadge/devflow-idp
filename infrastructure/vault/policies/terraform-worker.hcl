# Terraform worker: an admin login on workload-db per job, and the per-environment roles, policies and Kubernetes bindings it manages
path "database/creds/terraform" {
  capabilities = ["read"]
}

path "database/roles/env-*" {
  capabilities = ["create", "read", "update", "delete", "list"]
}

path "database/config/env-*" {
  capabilities = ["create", "read", "update", "delete"]
}

path "sys/policies/acl/env-*" {
  capabilities = ["create", "read", "update", "delete"]
}

path "sys/policy/env-*" {
  capabilities = ["create", "read", "update", "delete"]
}

path "auth/kubernetes/role/env-*" {
  capabilities = ["create", "read", "update", "delete"]
}
