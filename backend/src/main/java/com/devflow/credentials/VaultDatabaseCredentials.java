package com.devflow.credentials;

import com.devflow.common.SafeLog;
import com.zaxxer.hikari.HikariConfigMXBean;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Short-lived Postgres users for the control plane: each rotation logs in to Vault again, points Hikari at the new user,
 * evicts idle connections, then revokes the old token after a grace period, which makes Vault drop the old user.
 */
public class VaultDatabaseCredentials {

    private static final Logger log = LoggerFactory.getLogger(VaultDatabaseCredentials.class);

    public record Status(String username, Instant issuedAt, Instant expiresAt, long leaseTtlSeconds, int rotations, String lastError) {
    }

    private record Lease(VaultClient.Token token, VaultClient.DatabaseLogin login, Instant issuedAt) {

        Instant rotateAfter(double fraction) {
            return issuedAt.plusMillis((long) (login.leaseSeconds() * 1000 * fraction));
        }
    }

    private final VaultClient vault;
    private final VaultProperties properties;
    private final ScheduledExecutorService revoker = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    private volatile Lease current;
    private volatile HikariDataSource dataSource;
    private volatile int rotations;
    private volatile String lastError;

    public VaultDatabaseCredentials(VaultClient vault, VaultProperties properties) {
        this.vault = vault;
        this.properties = properties;
    }

    /** First credentials, read before the DataSource exists. */
    synchronized VaultClient.DatabaseLogin initial() {
        current = issue();
        log.info("Database user {} issued by Vault for {}", current.login().username(), Duration.ofSeconds(current.login().leaseSeconds()));
        return current.login();
    }

    void attach(HikariDataSource dataSource) {
        this.dataSource = dataSource;
    }

    public synchronized Status rotate() {
        Lease previous = current;
        Lease next;
        try {
            next = issue();
        } catch (RuntimeException e) {
            lastError = e.getMessage();
            throw e;
        }
        HikariConfigMXBean config = dataSource.getHikariConfigMXBean();
        config.setUsername(next.login().username());
        config.setPassword(next.login().password());
        dataSource.getHikariPoolMXBean().softEvictConnections();
        current = next;
        rotations++;
        lastError = null;
        log.info("Database user rotated from {} to {}; the old user is revoked in {}", previous.login().username(), next.login().username(),
                properties.revokeGrace());
        // In-flight transactions on the old user get the grace period to finish
        revoker.schedule(() -> revoke(previous), properties.revokeGrace().toMillis(), TimeUnit.MILLISECONDS);
        return status();
    }

    /** Rotates once the configured share of the lease has passed; called on a timer. */
    void rotateIfDue() {
        if (current != null && dataSource != null && Instant.now().isAfter(current.rotateAfter(properties.rotateAt()))) {
            try {
                rotate();
            } catch (RuntimeException e) {
                log.warn("Database credential rotation failed, retrying: {}", SafeLog.describe(e));
            }
        }
    }

    public Status status() {
        Lease lease = current;
        return new Status(lease.login().username(), lease.issuedAt(), lease.issuedAt().plusSeconds(lease.login().leaseSeconds()),
                lease.login().leaseSeconds(), rotations, lastError);
    }

    void shutdown() {
        revoker.shutdownNow();
    }

    private Lease issue() {
        VaultClient.Token token = vault.appRoleLogin(read(properties.roleIdFile()), read(properties.secretIdFile()));
        return new Lease(token, vault.databaseCredentials(token, properties.credentialsPath()), Instant.now());
    }

    private void revoke(Lease lease) {
        try {
            vault.revokeSelf(lease.token());
            log.info("Database user {} revoked", lease.login().username());
        } catch (RuntimeException e) {
            log.warn("Revoking database user {} failed; it expires with its lease: {}", lease.login().username(), SafeLog.describe(e));
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file).trim();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }
}
