package com.devflow.provisioning;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** What a Terraform worker reports back; delivered at least once, so the receiving workflow drops a repeated eventId. */
public record WorkerEvent(UUID eventId, UUID jobId, Type type, int attempt, String error, String planSummary,
                          List<Map<String, Object>> planChanges, List<Resource> resources, Map<String, Object> outputs,
                          List<Map<String, Object>> drift) {

    public enum Type { PLAN_STARTED, PLANNED, APPLY_STARTED, APPLIED, DRIFT_CHECKED, ATTEMPT_FAILED, FAILED }

    public record Resource(String address, String type, String providerId) {
    }
}
