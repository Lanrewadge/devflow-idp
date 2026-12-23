package com.devflow.orchestration;

import com.devflow.provisioning.WorkerEvent;
import io.temporal.activity.ActivityInterface;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Database and queue side effects of a provisioning workflow; each one is safe to run twice. */
@ActivityInterface(namePrefix = "Provisioning")
public interface ProvisioningActivities {

    /** Sends PLAN or APPLY to the Terraform workers, deduplicated per job and action. */
    void dispatch(UUID jobId, String action);

    void planning(UUID jobId);

    void attemptFailed(UUID jobId, int attempt, String error);

    /** Stores the plan, then either waits for review or starts the apply. */
    void planned(UUID jobId, String summary, List<Map<String, Object>> changes, boolean awaitingApproval);

    void reviewed(UUID jobId, ProvisionWorkflow.Review review, boolean reconcile);

    void expired(UUID jobId, boolean reconcile);

    void applied(UUID jobId, List<WorkerEvent.Resource> resources, Map<String, Object> outputs, boolean reconcile);

    void failed(UUID jobId, int attempt, String error, boolean reconcile);
}
