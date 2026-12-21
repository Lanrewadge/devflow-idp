package com.devflow.provisioning;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** What a Terraform worker reports back; delivered at least once and deduplicated by eventId. */
public record WorkerEvent(UUID eventId, UUID jobId, Type type, int attempt, String error, String planSummary,
                          List<Map<String, Object>> planChanges, List<Resource> resources, Map<String, Object> outputs) {

    public enum Type { PLAN_STARTED, PLANNED, APPLY_STARTED, APPLIED, ATTEMPT_FAILED, FAILED }

    public record Resource(String address, String type, String providerId) {
    }
}
