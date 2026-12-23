package com.devflow.orchestration;

import com.devflow.deployments.DeploymentEvent;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.util.UUID;

/** One release: hand it to the deployment worker, then apply its events until it succeeds, rolls back or fails. */
@WorkflowInterface
public interface DeployWorkflow {

    /** reconcile: the release restores a drifted environment, so the parent reconcile decides the final status. */
    record Input(UUID workflowId, UUID deploymentId, boolean reconcile, Timeouts timeouts) {
    }

    /** Returns SUCCEEDED, ROLLED_BACK or FAILED. */
    @WorkflowMethod
    String run(Input input);

    @SignalMethod
    void deploymentEvent(DeploymentEvent event);

    @QueryMethod
    int eventsReceived();
}
