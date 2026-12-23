package com.devflow.orchestration;

import com.devflow.provisioning.WorkerEvent;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.UpdateMethod;
import io.temporal.workflow.UpdateValidatorMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import java.util.UUID;

/** One Terraform job: plan, optional four-eyes review, apply. Worker events arrive as signals, the review as an update. */
@WorkflowInterface
public interface ProvisionWorkflow {

    /** reconcile: the job re-applies a drifted environment, so a failure or rejection leaves it DRIFTED instead of FAILED. */
    record Input(UUID workflowId, UUID jobId, UUID requestedBy, boolean requiresApproval, boolean reconcile, Timeouts timeouts) {
    }

    record Review(UUID reviewerId, boolean approve, String comment) {
    }

    /** Returns SUCCEEDED, FAILED or CANCELLED. */
    @WorkflowMethod
    String run(Input input);

    @SignalMethod
    void workerEvent(WorkerEvent event);

    @UpdateValidatorMethod(updateName = "review")
    void validateReview(Review review);

    /** Records the decision before returning, so the caller reads the new job status straight away. */
    @UpdateMethod
    String review(Review review);

    @QueryMethod
    String stage();

    @QueryMethod
    int eventsReceived();
}
