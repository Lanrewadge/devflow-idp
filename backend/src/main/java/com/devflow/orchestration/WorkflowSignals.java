package com.devflow.orchestration;

import com.devflow.deployments.DeploymentEvent;
import com.devflow.provisioning.WorkerEvent;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowNotFoundException;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Routes worker events to the Temporal workflow waiting for them; the workflow drops a repeated eventId. */
@Component
public class WorkflowSignals {

    private static final Logger log = LoggerFactory.getLogger(WorkflowSignals.class);

    /** finished: the job, release or check the event is about is already settled, so a closed workflow is expected. */
    private record Target(String engineId, boolean finished) {
    }

    private final JdbcClient jdbc;
    private final WorkflowClient client;

    public WorkflowSignals(JdbcClient jdbc, WorkflowClient client) {
        this.jdbc = jdbc;
        this.client = client;
    }

    public void workerEvent(WorkerEvent event) {
        // A drift check reuses the job id field for its check id
        Optional<Target> target = jdbc.sql("""
                        SELECT j.workflow_id, j.status IN ('SUCCEEDED', 'FAILED', 'CANCELLED') AS finished
                        FROM provisioning_jobs j WHERE j.id = :id
                        """)
                .param("id", event.jobId())
                .query((rs, n) -> new Target(WorkflowIds.provision(rs.getObject("workflow_id", UUID.class)), rs.getBoolean("finished")))
                .optional()
                .or(() -> driftCheck(event.jobId()));
        signal(target, "workerEvent", event, event.eventId(), event.jobId());
    }

    public void deploymentEvent(DeploymentEvent event) {
        Optional<Target> target = event.checkId() != null ? driftCheck(event.checkId()) : jdbc.sql("""
                        SELECT d.workflow_id, d.status NOT IN ('PENDING', 'IN_PROGRESS') AS finished
                        FROM deployment_history d WHERE d.id = :id
                        """)
                .param("id", event.deploymentId())
                .query((rs, n) -> new Target(WorkflowIds.deploy(rs.getObject("workflow_id", UUID.class)), rs.getBoolean("finished")))
                .optional();
        signal(target, "deploymentEvent", event, event.eventId(), event.checkId() != null ? event.checkId() : event.deploymentId());
    }

    private Optional<Target> driftCheck(UUID checkId) {
        return jdbc.sql("SELECT workflow_id, status <> 'RUNNING' AS finished FROM drift_checks WHERE id = :id")
                .param("id", checkId)
                .query((rs, n) -> new Target(WorkflowIds.drift(rs.getObject("workflow_id", UUID.class)), rs.getBoolean("finished")))
                .optional();
    }

    private void signal(Optional<Target> target, String name, Object event, UUID eventId, UUID subjectId) {
        if (target.isEmpty()) {
            log.warn("Event {} dropped: nothing is known about {}", eventId, subjectId);
            return;
        }
        try {
            client.newUntypedWorkflowStub(target.get().engineId(), Optional.empty(), Optional.empty()).signal(name, event);
        } catch (WorkflowNotFoundException e) {
            if (!target.get().finished()) {
                throw new IllegalStateException("Workflow " + target.get().engineId() + " is not running yet", e);
            }
            log.info("Event {} dropped: workflow {} already finished", eventId, target.get().engineId());
        }
    }
}
