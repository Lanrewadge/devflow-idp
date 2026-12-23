package com.devflow.deployments;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** What a deployment worker reports about a release (deploymentId) or a cluster drift check (checkId); repeated eventIds are dropped. */
public record DeploymentEvent(UUID eventId, UUID deploymentId, Type type, int attempt, String message, String error,
                              String gitCommit, String revertCommit, List<Map<String, Object>> drift, UUID checkId) {

    public enum Type { STARTED, COMMITTED, PROGRESS, SUCCEEDED, ROLLED_BACK, DRIFT_CHECKED, ATTEMPT_FAILED, FAILED }
}
