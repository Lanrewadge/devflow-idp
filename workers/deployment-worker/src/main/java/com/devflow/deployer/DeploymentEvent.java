package com.devflow.deployer;

import java.util.UUID;

/** Progress reported back to the control plane; the eventId lets the control plane drop duplicates. */
public record DeploymentEvent(String eventId, String deploymentId, String type, int attempt, String message, String error,
                              String gitCommit, String revertCommit) {

    public static DeploymentEvent of(String deploymentId, String type, int attempt, String message) {
        return new DeploymentEvent(UUID.randomUUID().toString(), deploymentId, type, attempt, message, null, null, null);
    }

    public DeploymentEvent withError(String value) {
        return new DeploymentEvent(eventId, deploymentId, type, attempt, message, value, gitCommit, revertCommit);
    }

    public DeploymentEvent withCommits(String commit, String revert) {
        return new DeploymentEvent(eventId, deploymentId, type, attempt, message, error, commit, revert);
    }
}
