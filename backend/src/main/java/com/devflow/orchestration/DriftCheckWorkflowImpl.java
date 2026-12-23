package com.devflow.orchestration;

import com.devflow.deployments.DeploymentEvent;
import com.devflow.provisioning.WorkerEvent;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class DriftCheckWorkflowImpl implements DriftCheckWorkflow {

    private final DriftActivities activities = Workflow.newActivityStub(DriftActivities.class, ActivityDefaults.OPTIONS);
    private List<Map<String, Object>> terraform;
    private List<Map<String, Object>> kubernetes;
    private final List<String> errors = new ArrayList<>();
    private boolean terraformDone;
    private boolean kubernetesDone;

    @Override
    public String run(Input input) {
        boolean kubernetesSent = activities.dispatch(input.checkId());
        kubernetesDone = !kubernetesSent;
        boolean finished = Workflow.await(Duration.ofSeconds(input.timeouts().driftSeconds()), () -> terraformDone && kubernetesDone);
        if (!finished) {
            errors.add("No drift result within " + Durations.describe(input.timeouts().driftSeconds()));
        }
        String error = errors.isEmpty() ? null : String.join("; ", errors);
        activities.record(input.checkId(), terraform == null ? List.of() : terraform, kubernetes == null ? List.of() : kubernetes, error);
        if (error != null) {
            return "FAILED";
        }
        return terraform.isEmpty() && (kubernetes == null || kubernetes.isEmpty()) ? "CLEAN" : "DRIFTED";
    }

    // Results are idempotent, so a repeated event only overwrites the same findings
    @Override
    public void workerEvent(WorkerEvent event) {
        if (terraformDone) {
            return;
        }
        if (event.type() == WorkerEvent.Type.DRIFT_CHECKED) {
            terraform = event.drift() == null ? List.of() : event.drift();
            terraformDone = true;
        } else if (event.type() == WorkerEvent.Type.FAILED) {
            errors.add("Terraform drift check failed: " + event.error());
            terraformDone = true;
        }
    }

    @Override
    public void deploymentEvent(DeploymentEvent event) {
        if (kubernetesDone) {
            return;
        }
        if (event.type() == DeploymentEvent.Type.DRIFT_CHECKED) {
            kubernetes = event.drift() == null ? List.of() : event.drift();
            kubernetesDone = true;
        } else if (event.type() == DeploymentEvent.Type.FAILED) {
            errors.add("Kubernetes drift check failed: " + event.error());
            kubernetesDone = true;
        }
    }
}
