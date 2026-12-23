package com.devflow.orchestration;

import java.util.UUID;

/** Temporal workflow ids are derived from the database workflow id, so a retried start or a signal always finds the same run. */
public final class WorkflowIds {

    public static final String TASK_QUEUE = "devflow-control-plane";
    public static final String DRIFT_SCHEDULE = "devflow-drift-sweep";

    private WorkflowIds() {
    }

    public static String provision(UUID workflowId) {
        return "provision-" + workflowId;
    }

    public static String deploy(UUID workflowId) {
        return "deploy-" + workflowId;
    }

    public static String drift(UUID workflowId) {
        return "drift-" + workflowId;
    }

    public static String reconcile(UUID workflowId) {
        return "reconcile-" + workflowId;
    }

    /** The top-level run for a workflows row of the given type. */
    public static String forType(String type, UUID workflowId) {
        return switch (type) {
            case "PROVISION_ENVIRONMENT" -> provision(workflowId);
            case "DEPLOY" -> deploy(workflowId);
            case "DRIFT_CHECK" -> drift(workflowId);
            case "RECONCILE_ENVIRONMENT" -> reconcile(workflowId);
            default -> throw new IllegalArgumentException("No Temporal workflow for type " + type);
        };
    }
}
