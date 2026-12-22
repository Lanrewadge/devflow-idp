package com.devflow.deployer;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "devflow.deployer")
public record DeployerProperties(
        String region,
        String awsEndpoint,
        String jobsQueue,
        String eventsQueue,
        String gitopsUrl,
        String gitopsBranch,
        String gitopsUsername,
        String gitopsPassword,
        Path workDir,
        String kubernetesApi,
        Path kubernetesCredentials,
        Duration rolloutTimeout,
        Duration recoveryTimeout,
        Duration pollInterval,
        int maxAttempts,
        Duration retryBackoff) {

    public boolean local() {
        return awsEndpoint != null && !awsEndpoint.isBlank();
    }
}
