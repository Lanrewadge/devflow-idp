CREATE ROLE "{{name}}" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE workload_admin;
ALTER ROLE "{{name}}" SET role = 'workload_admin';
