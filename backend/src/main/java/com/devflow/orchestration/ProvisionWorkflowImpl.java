package com.devflow.orchestration;

import com.devflow.provisioning.WorkerEvent;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public class ProvisionWorkflowImpl implements ProvisionWorkflow {

    private final ProvisioningActivities activities = Workflow.newActivityStub(ProvisioningActivities.class, ActivityDefaults.OPTIONS);
    private final Deque<WorkerEvent> inbox = new ArrayDeque<>();
    private final Set<UUID> seen = new HashSet<>();
    private Input input;
    private String stage = "QUEUED";
    private Review review;
    private boolean reviewRecorded;
    private boolean plannedRecorded;

    @Override
    public String run(Input input) {
        this.input = input;
        Timeouts timeouts = input.timeouts();
        activities.dispatch(input.jobId(), "PLAN");
        WorkerEvent plan = awaitOutcome(WorkerEvent.Type.PLANNED, timeouts.planSeconds());
        if (plan == null) {
            return fail(0, "No plan was reported within " + Durations.describe(timeouts.planSeconds()));
        }
        if (plan.type() == WorkerEvent.Type.FAILED) {
            return fail(plan.attempt(), plan.error());
        }
        // Stage first: a reviewer who already sees AWAITING_APPROVAL in the database passes the validator and waits for plannedRecorded
        if (input.requiresApproval()) {
            stage = "AWAITING_APPROVAL";
        }
        activities.planned(input.jobId(), plan.planSummary(), plan.planChanges(), input.requiresApproval());
        plannedRecorded = true;

        if (input.requiresApproval()) {
            boolean decided = Workflow.await(Duration.ofSeconds(timeouts.approvalSeconds()), () -> review != null);
            if (!decided) {
                // Set first, so a review arriving now is refused by the validator
                stage = "CANCELLED";
                activities.expired(input.jobId(), input.reconcile());
                return "CANCELLED";
            }
            Workflow.await(() -> reviewRecorded);
            if (!review.approve()) {
                stage = "CANCELLED";
                return "CANCELLED";
            }
        }

        stage = "APPLYING";
        activities.dispatch(input.jobId(), "APPLY");
        WorkerEvent applied = awaitOutcome(WorkerEvent.Type.APPLIED, timeouts.applySeconds());
        if (applied == null) {
            return fail(0, "No apply result was reported within " + Durations.describe(timeouts.applySeconds()));
        }
        if (applied.type() == WorkerEvent.Type.FAILED) {
            return fail(applied.attempt(), applied.error());
        }
        activities.applied(input.jobId(), applied.resources(), applied.outputs(), input.reconcile());
        stage = "SUCCEEDED";
        return "SUCCEEDED";
    }

    /** Applies progress events until the wanted outcome or FAILED arrives; null when the deadline passes first. */
    private WorkerEvent awaitOutcome(WorkerEvent.Type wanted, long timeoutSeconds) {
        long deadline = Workflow.currentTimeMillis() + timeoutSeconds * 1000;
        while (true) {
            long left = deadline - Workflow.currentTimeMillis();
            if (left <= 0 || !Workflow.await(Duration.ofMillis(left), () -> !inbox.isEmpty())) {
                return null;
            }
            WorkerEvent event = inbox.poll();
            switch (event.type()) {
                case PLAN_STARTED -> {
                    if (stage.equals("QUEUED")) {
                        stage = "PLANNING";
                        activities.planning(input.jobId());
                    }
                }
                case ATTEMPT_FAILED -> activities.attemptFailed(input.jobId(), event.attempt(), event.error());
                case FAILED -> {
                    return event;
                }
                default -> {
                    if (event.type() == wanted) {
                        return event;
                    }
                }
            }
        }
    }

    private String fail(int attempt, String error) {
        stage = "FAILED";
        activities.failed(input.jobId(), attempt, error, input.reconcile());
        return "FAILED";
    }

    @Override
    public void workerEvent(WorkerEvent event) {
        if (seen.add(event.eventId())) {
            inbox.add(event);
        }
    }

    @Override
    public void validateReview(Review review) {
        if (!stage.equals("AWAITING_APPROVAL") || this.review != null) {
            throw new IllegalStateException("This plan is not awaiting approval");
        }
        if (review.reviewerId().equals(input.requestedBy())) {
            throw new IllegalArgumentException("Four-eyes rule: someone other than the requester must review this plan");
        }
    }

    @Override
    public String review(Review review) {
        this.review = review;
        Workflow.await(() -> plannedRecorded);
        activities.reviewed(input.jobId(), review, input.reconcile());
        reviewRecorded = true;
        return review.approve() ? "APPLYING" : "CANCELLED";
    }

    @Override
    public String stage() {
        return stage;
    }

    @Override
    public int eventsReceived() {
        return seen.size();
    }
}
