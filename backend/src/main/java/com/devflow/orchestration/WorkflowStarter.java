package com.devflow.orchestration;

import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Starts the Temporal workflow for a workflows row; the id comes from the row, so a repeated start is a no-op. */
@Component
public class WorkflowStarter {

    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELLED");

    private record Row(UUID id, String type, String status, UUID requestedBy, UUID jobId, boolean requiresApproval,
                       UUID deploymentId, UUID checkId) {
    }

    private final JdbcClient jdbc;
    private final WorkflowClient client;
    private final TemporalProperties properties;

    public WorkflowStarter(JdbcClient jdbc, WorkflowClient client, TemporalProperties properties) {
        this.jdbc = jdbc;
        this.client = client;
        this.properties = properties;
    }

    public void start(UUID workflowId) {
        Row row = jdbc.sql("""
                        SELECT w.id, w.type, w.status, w.requested_by, j.id AS job_id, COALESCE(j.requires_approval, false) AS requires_approval,
                               (SELECT d.id FROM deployment_history d WHERE d.workflow_id = w.id ORDER BY d.started_at LIMIT 1) AS deployment_id,
                               dc.id AS check_id
                        FROM workflows w
                        LEFT JOIN provisioning_jobs j ON j.workflow_id = w.id
                        LEFT JOIN drift_checks dc ON dc.workflow_id = w.id
                        WHERE w.id = :id
                        """)
                .param("id", workflowId)
                .query((rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getString("type"), rs.getString("status"),
                        rs.getObject("requested_by", UUID.class), rs.getObject("job_id", UUID.class), rs.getBoolean("requires_approval"),
                        rs.getObject("deployment_id", UUID.class), rs.getObject("check_id", UUID.class)))
                .optional().orElseThrow(() -> new IllegalArgumentException("Unknown workflow " + workflowId));
        if (TERMINAL.contains(row.status())) {
            return;
        }
        String engineId = WorkflowIds.forType(row.type(), row.id());
        WorkflowOptions options = WorkflowOptions.newBuilder()
                .setTaskQueue(WorkflowIds.TASK_QUEUE)
                .setWorkflowId(engineId)
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
                .build();
        Timeouts timeouts = properties.toTimeouts();
        try {
            switch (row.type()) {
                case "PROVISION_ENVIRONMENT" -> WorkflowClient.start(client.newWorkflowStub(ProvisionWorkflow.class, options)::run,
                        new ProvisionWorkflow.Input(row.id(), row.jobId(), row.requestedBy(), row.requiresApproval(), false, timeouts));
                case "DEPLOY" -> WorkflowClient.start(client.newWorkflowStub(DeployWorkflow.class, options)::run,
                        new DeployWorkflow.Input(row.id(), row.deploymentId(), false, timeouts));
                case "DRIFT_CHECK" -> WorkflowClient.start(client.newWorkflowStub(DriftCheckWorkflow.class, options)::run,
                        new DriftCheckWorkflow.Input(row.id(), row.checkId(), timeouts));
                case "RECONCILE_ENVIRONMENT" -> WorkflowClient.start(client.newWorkflowStub(ReconcileWorkflow.class, options)::run,
                        new ReconcileWorkflow.Input(row.id(), row.jobId(), row.requestedBy(), timeouts));
                default -> throw new IllegalArgumentException("No Temporal workflow for type " + row.type());
            }
        } catch (WorkflowExecutionAlreadyStarted e) {
            // Started by an earlier relay attempt whose outbox update did not commit
        }
        jdbc.sql("UPDATE workflows SET engine_workflow_id = :e WHERE id = :id AND engine_workflow_id IS NULL")
                .param("e", engineId).param("id", row.id()).update();
    }
}
