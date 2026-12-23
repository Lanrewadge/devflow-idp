package com.devflow.orchestration;

import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.util.UUID;

/** Brings a drifted environment back to its declared state: a reviewed Terraform apply, then the last release if the cluster drifted. */
@WorkflowInterface
public interface ReconcileWorkflow {

    record Input(UUID workflowId, UUID jobId, UUID requestedBy, Timeouts timeouts) {
    }

    @WorkflowMethod
    String run(Input input);

    class Impl implements ReconcileWorkflow {

        private final DriftActivities activities = Workflow.newActivityStub(DriftActivities.class, ActivityDefaults.OPTIONS);

        // Children keep the provision-/deploy- ids, so worker events and the review reach them like any other job
        @Override
        public String run(Input input) {
            ProvisionWorkflow provision = Workflow.newChildWorkflowStub(ProvisionWorkflow.class,
                    ChildWorkflowOptions.newBuilder().setWorkflowId(WorkflowIds.provision(input.workflowId())).build());
            String applied = provision.run(new ProvisionWorkflow.Input(input.workflowId(), input.jobId(), input.requestedBy(),
                    true, true, input.timeouts()));
            if (!applied.equals("SUCCEEDED")) {
                return applied;
            }
            UUID deploymentId = activities.restoreDeployment(input.workflowId());
            if (deploymentId != null) {
                DeployWorkflow deploy = Workflow.newChildWorkflowStub(DeployWorkflow.class,
                        ChildWorkflowOptions.newBuilder().setWorkflowId(WorkflowIds.deploy(input.workflowId())).build());
                String released = deploy.run(new DeployWorkflow.Input(input.workflowId(), deploymentId, true, input.timeouts()));
                if (!released.equals("SUCCEEDED")) {
                    activities.reconciled(input.workflowId(), false, "Restoring the last release ended " + released);
                    return "FAILED";
                }
            }
            activities.reconciled(input.workflowId(), true, null);
            return "SUCCEEDED";
        }
    }
}
