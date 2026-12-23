package com.devflow.worker;

import java.util.Map;

/** A PLAN, APPLY or DRIFT_CHECK request from the DevFlow control plane; a drift check carries its check id as jobId. */
public record JobMessage(String messageId, String jobId, String workflowId, String action, String workspace,
                         String stateKey, String planKey, Map<String, Object> variables) {
}
