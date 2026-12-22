package com.devflow.deployments;

import java.util.UUID;

/** What a deployment worker reports back; delivered at least once and deduplicated by eventId. */
public record DeploymentEvent(UUID eventId, UUID deploymentId, Type type, int attempt, String message, String error,
                              String gitCommit, String revertCommit) {

    public enum Type { STARTED, COMMITTED, PROGRESS, SUCCEEDED, ROLLED_BACK, ATTEMPT_FAILED, FAILED }
}
