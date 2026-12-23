package com.devflow.orchestration;

import io.temporal.activity.ActivityInterface;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Side effects of drift checks, the scheduled sweep and reconciles; each one is safe to run twice. */
@ActivityInterface(namePrefix = "Drift")
public interface DriftActivities {

    /** Sends the Terraform check, and the Kubernetes check when something was released; returns whether the latter was sent. */
    boolean dispatch(UUID checkId);

    /** Stores the findings and marks the environment DRIFTED or READY; an error fails the check without changing the environment. */
    void record(UUID checkId, List<Map<String, Object>> terraform, List<Map<String, Object>> kubernetes, String error);

    /** Queues a drift check for every environment that is idle; returns how many were queued. */
    int scheduleSweep(String sweepId);

    /** Creates the release that restores the last image DevFlow deployed when the cluster drifted; null when it did not. */
    UUID restoreDeployment(UUID workflowId);

    void reconciled(UUID workflowId, boolean succeeded, String error);
}
