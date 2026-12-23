# Control plane: its own short-lived database users, nothing else
path "database/creds/devflow-api" {
  capabilities = ["read"]
}
