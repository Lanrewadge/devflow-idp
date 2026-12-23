package com.devflow.orchestration;

import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/** Started by a Temporal Schedule; queues one drift check per idle environment through the outbox. */
@WorkflowInterface
public interface DriftSweepWorkflow {

    @WorkflowMethod
    int run();

    class Impl implements DriftSweepWorkflow {

        private final DriftActivities activities = Workflow.newActivityStub(DriftActivities.class, ActivityDefaults.OPTIONS);

        // The schedule gives every run a unique id, which makes the sweep's checks idempotent
        @Override
        public int run() {
            return activities.scheduleSweep(Workflow.getInfo().getWorkflowId());
        }
    }
}
