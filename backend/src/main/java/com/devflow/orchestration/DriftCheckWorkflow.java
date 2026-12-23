package com.devflow.orchestration;

import com.devflow.deployments.DeploymentEvent;
import com.devflow.provisioning.WorkerEvent;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.util.UUID;

/** Compares one environment with reality: a refresh-only Terraform plan, and the cluster against the last release. */
@WorkflowInterface
public interface DriftCheckWorkflow {

    record Input(UUID workflowId, UUID checkId, Timeouts timeouts) {
    }

    /** Returns CLEAN, DRIFTED or FAILED. */
    @WorkflowMethod
    String run(Input input);

    @SignalMethod
    void workerEvent(WorkerEvent event);

    @SignalMethod
    void deploymentEvent(DeploymentEvent event);
}
