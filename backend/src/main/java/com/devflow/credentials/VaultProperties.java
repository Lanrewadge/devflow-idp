package com.devflow.credentials;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** devflow.vault.*: AppRole files mounted into the container, the database role to read, and when to rotate. */
@ConfigurationProperties("devflow.vault")
public record VaultProperties(boolean enabled, String address, Path roleIdFile, Path secretIdFile, String credentialsPath,
                              double rotateAt, Duration revokeGrace, Duration checkInterval) {
}
