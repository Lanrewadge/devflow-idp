-- Stand-in for RDS: workload_admin creates each environment's database and owner; Vault (as vault_admin) issues the users
CREATE ROLE workload_admin NOLOGIN CREATEDB CREATEROLE;
-- Local-only bootstrap password; vault-init rotates it at once, after which only Vault knows it
CREATE ROLE vault_admin LOGIN CREATEROLE PASSWORD 'vault-bootstrap-local-only';
GRANT workload_admin TO vault_admin WITH ADMIN OPTION;
