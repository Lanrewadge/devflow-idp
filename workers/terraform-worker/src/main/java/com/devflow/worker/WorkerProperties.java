package com.devflow.worker;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "devflow.worker")
public record WorkerProperties(
        String region,
        String awsEndpoint,
        String jobsQueue,
        String eventsQueue,
        String stateBucket,
        Path terraformRoot,
        Path workDir,
        String terraformBinary,
        int maxAttempts,
        Duration retryBackoff,
        Duration planTimeout,
        Duration applyTimeout,
        List<String> unsupportedServices,
        Vault vault,
        Databases databases) {

    /** AppRole login per job; the token and the Postgres admin user it reads are revoked when the job ends. */
    public record Vault(boolean enabled, String address, Path roleIdFile, Path secretIdFile, String databaseCredentialsPath) {
    }

    /** workloadHost: the shared PostgreSQL standing in for RDS; empty where RDS is used or there is none. */
    public record Databases(String workloadHost, long credentialsTtlSeconds, long credentialsMaxTtlSeconds) {
    }

    public boolean local() {
        return awsEndpoint != null && !awsEndpoint.isBlank();
    }

    public boolean supports(String service) {
        return unsupportedServices == null || !unsupportedServices.contains(service);
    }
}
