-- Control-plane roles: devflow_owner owns every table and never logs in; Vault (as vault_admin) issues short-lived users that act as it
CREATE ROLE devflow_owner NOLOGIN;
ALTER SCHEMA public OWNER TO devflow_owner;
-- Local-only bootstrap password; vault-init rotates it at once, after which only Vault knows it
CREATE ROLE vault_admin LOGIN CREATEROLE PASSWORD 'vault-bootstrap-local-only';
GRANT devflow_owner TO vault_admin WITH ADMIN OPTION;
