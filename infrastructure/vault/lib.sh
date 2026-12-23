# Shared by the configure scripts; writes an AppRole's role-id and a fresh secret-id under $APPROLE_DIR/<role>
write_approle() {
  mkdir -p "$APPROLE_DIR/$1"
  vault read -field=role_id "auth/approle/role/$1/role-id" > "$APPROLE_DIR/$1/role-id"
  vault write -f -field=secret_id "auth/approle/role/$1/secret-id" > "$APPROLE_DIR/$1/secret-id"
  # Local only: the containers that mount these files run as other users
  chmod 0644 "$APPROLE_DIR/$1/role-id" "$APPROLE_DIR/$1/secret-id"
}
