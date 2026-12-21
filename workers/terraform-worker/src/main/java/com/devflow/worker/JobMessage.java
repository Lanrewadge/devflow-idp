package com.devflow.worker;

import java.util.Map;

/** A PLAN or APPLY request from the DevFlow control plane. */
public record JobMessage(String messageId, String jobId, String workflowId, String action, String workspace,
                         String stateKey, String planKey, Map<String, Object> variables) {
}
