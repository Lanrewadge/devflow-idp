package com.devflow.deployer;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Progress reported back to the control plane, about a release or a drift check; the eventId lets the control plane drop duplicates. */
public record DeploymentEvent(String eventId, String deploymentId, String type, int attempt, String message, String error,
                              String gitCommit, String revertCommit, List<Map<String, Object>> drift, String checkId) {

    public static DeploymentEvent of(String deploymentId, String type, int attempt, String message) {
        return new DeploymentEvent(UUID.randomUUID().toString(), deploymentId, type, attempt, message, null, null, null, null, null);
    }

    public static DeploymentEvent forCheck(String checkId, String type, int attempt) {
        return new DeploymentEvent(UUID.randomUUID().toString(), null, type, attempt, null, null, null, null, null, checkId);
    }

    // FIFO group: the release for deployment events, the check for drift events
    public String groupId() {
        return deploymentId != null ? deploymentId : checkId;
    }

    public DeploymentEvent withError(String value) {
        return new DeploymentEvent(eventId, deploymentId, type, attempt, message, value, gitCommit, revertCommit, drift, checkId);
    }

    public DeploymentEvent withCommits(String commit, String revert) {
        return new DeploymentEvent(eventId, deploymentId, type, attempt, message, error, commit, revert, drift, checkId);
    }

    public DeploymentEvent withDrift(List<Map<String, Object>> found) {
        return new DeploymentEvent(eventId, deploymentId, type, attempt, message, error, gitCommit, revertCommit, found, checkId);
    }
}
