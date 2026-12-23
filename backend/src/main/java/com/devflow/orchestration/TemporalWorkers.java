package com.devflow.orchestration;

import io.temporal.client.WorkflowClient;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** Runs every DevFlow workflow and activity in this API replica; several replicas share the task queue. */
@Component
@ConditionalOnProperty(name = "devflow.temporal.worker-enabled", havingValue = "true", matchIfMissing = true)
public class TemporalWorkers implements SmartLifecycle {

    private final WorkflowClient client;
    private final ProvisioningActivities provisioning;
    private final DeploymentActivities deployments;
    private final DriftActivities drift;
    private volatile WorkerFactory factory;

    public TemporalWorkers(WorkflowClient client, ProvisioningActivities provisioning, DeploymentActivities deployments, DriftActivities drift) {
        this.client = client;
        this.provisioning = provisioning;
        this.deployments = deployments;
        this.drift = drift;
    }

    @Override
    public void start() {
        WorkerFactory created = WorkerFactory.newInstance(client);
        Worker worker = created.newWorker(WorkflowIds.TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(ProvisionWorkflowImpl.class, DeployWorkflowImpl.class, DriftCheckWorkflowImpl.class,
                DriftSweepWorkflow.Impl.class, ReconcileWorkflow.Impl.class);
        worker.registerActivitiesImplementations(provisioning, deployments, drift);
        created.start();
        factory = created;
    }

    // Running activities finish before the database pool closes; unfinished ones are retried by another replica
    @Override
    public void stop() {
        WorkerFactory running = factory;
        factory = null;
        if (running != null) {
            running.shutdown();
            running.awaitTermination(20, TimeUnit.SECONDS);
        }
    }

    @Override
    public boolean isRunning() {
        return factory != null;
    }
}
