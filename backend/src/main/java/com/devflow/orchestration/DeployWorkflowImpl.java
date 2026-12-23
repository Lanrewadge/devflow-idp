package com.devflow.orchestration;

import com.devflow.deployments.DeploymentEvent;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public class DeployWorkflowImpl implements DeployWorkflow {

    private final DeploymentActivities activities = Workflow.newActivityStub(DeploymentActivities.class, ActivityDefaults.OPTIONS);
    private final Deque<DeploymentEvent> inbox = new ArrayDeque<>();
    private final Set<UUID> seen = new HashSet<>();

    @Override
    public String run(Input input) {
        activities.dispatch(input.deploymentId());
        long deadline = Workflow.currentTimeMillis() + input.timeouts().deploySeconds() * 1000;
        while (true) {
            long left = deadline - Workflow.currentTimeMillis();
            if (left <= 0 || !Workflow.await(Duration.ofMillis(left), () -> !inbox.isEmpty())) {
                activities.timedOut(input.deploymentId(), "The deployment worker reported no result within "
                        + Durations.describe(input.timeouts().deploySeconds()), input.reconcile());
                return "FAILED";
            }
            DeploymentEvent event = inbox.poll();
            switch (event.type()) {
                case STARTED, COMMITTED, PROGRESS, ATTEMPT_FAILED -> activities.progress(input.deploymentId(), event);
                case SUCCEEDED, ROLLED_BACK, FAILED -> {
                    activities.finished(input.deploymentId(), event, input.reconcile());
                    return event.type().name();
                }
                case DRIFT_CHECKED -> {
                    // Drift results belong to drift workflows; one routed here is ignored
                }
            }
        }
    }

    @Override
    public void deploymentEvent(DeploymentEvent event) {
        if (seen.add(event.eventId())) {
            inbox.add(event);
        }
    }

    @Override
    public int eventsReceived() {
        return seen.size();
    }
}
