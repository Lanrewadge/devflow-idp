package com.devflow.worker;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Progress reported back to the control plane; the eventId lets the control plane drop duplicates. */
public record WorkerEvent(String eventId, String jobId, String type, int attempt, String error, String planSummary,
                          List<Map<String, Object>> planChanges, List<Resource> resources, Map<String, Object> outputs,
                          List<Map<String, Object>> drift) {

    public record Resource(String address, String type, String providerId) {
    }

    public static WorkerEvent of(String jobId, String type, int attempt) {
        return new WorkerEvent(UUID.randomUUID().toString(), jobId, type, attempt, null, null, null, null, null, null);
    }

    public WorkerEvent withError(String message) {
        return new WorkerEvent(eventId, jobId, type, attempt, message, planSummary, planChanges, resources, outputs, drift);
    }

    public WorkerEvent withPlan(String summary, List<Map<String, Object>> changes) {
        return new WorkerEvent(eventId, jobId, type, attempt, error, summary, changes, resources, outputs, drift);
    }

    public WorkerEvent withResult(List<Resource> applied, Map<String, Object> values) {
        return new WorkerEvent(eventId, jobId, type, attempt, error, planSummary, planChanges, applied, values, drift);
    }

    public WorkerEvent withDrift(List<Map<String, Object>> found) {
        return new WorkerEvent(eventId, jobId, type, attempt, error, planSummary, planChanges, resources, outputs, found);
    }
}
