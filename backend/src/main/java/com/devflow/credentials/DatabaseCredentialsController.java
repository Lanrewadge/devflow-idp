package com.devflow.credentials;

import com.devflow.common.ApiException;
import com.devflow.identity.CurrentUser;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Platform admins see which Vault-issued user the control plane runs as, and can rotate it on demand; passwords are never returned. */
@RestController
public class DatabaseCredentialsController {

    private final ObjectProvider<VaultDatabaseCredentials> credentials;

    public DatabaseCredentialsController(ObjectProvider<VaultDatabaseCredentials> credentials) {
        this.credentials = credentials;
    }

    @GetMapping("/api/v1/admin/database-credentials")
    public VaultDatabaseCredentials.Status status(CurrentUser user) {
        return require(user).status();
    }

    @PostMapping("/api/v1/admin/database-credentials/rotate")
    public VaultDatabaseCredentials.Status rotate(CurrentUser user) {
        return require(user).rotate();
    }

    private VaultDatabaseCredentials require(CurrentUser user) {
        if (!user.platformAdmin()) {
            throw ApiException.forbidden("Only platform admins can manage the control plane's database credentials");
        }
        VaultDatabaseCredentials vault = credentials.getIfAvailable();
        if (vault == null) {
            throw ApiException.conflict("Vault not enabled", "This control plane uses static database credentials (devflow.vault.enabled is false)");
        }
        return vault;
    }
}
