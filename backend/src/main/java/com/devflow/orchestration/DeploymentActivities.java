package com.devflow.orchestration;

import com.devflow.deployments.DeploymentEvent;
import io.temporal.activity.ActivityInterface;
import java.util.UUID;

/** Database and queue side effects of a deploy workflow; each one is safe to run twice. */
@ActivityInterface(namePrefix = "Deployment")
public interface DeploymentActivities {

    void dispatch(UUID deploymentId);

    /** STARTED, COMMITTED, PROGRESS and ATTEMPT_FAILED. */
    void progress(UUID deploymentId, DeploymentEvent event);

    /** SUCCEEDED, ROLLED_BACK and FAILED. */
    void finished(UUID deploymentId, DeploymentEvent event, boolean reconcile);

    void timedOut(UUID deploymentId, String reason, boolean reconcile);
}
