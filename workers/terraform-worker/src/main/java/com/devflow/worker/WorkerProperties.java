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
        List<String> unsupportedServices) {

    public boolean local() {
        return awsEndpoint != null && !awsEndpoint.isBlank();
    }

    public boolean supports(String service) {
        return unsupportedServices == null || !unsupportedServices.contains(service);
    }
}
