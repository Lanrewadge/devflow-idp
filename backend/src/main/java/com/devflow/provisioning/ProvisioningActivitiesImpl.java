package com.devflow.provisioning;

import com.devflow.audit.AuditLog;
import com.devflow.messaging.JobDispatcher;
import com.devflow.messaging.Queues;
import com.devflow.orchestration.ProvisionWorkflow;
import com.devflow.orchestration.ProvisioningActivities;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Writes the provisioning read model; every change is guarded by the job's current status, so a retried activity changes nothing. */
@Component
public class ProvisioningActivitiesImpl implements ProvisioningActivities {

    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELLED");

    record Job(UUID id, String status, UUID workflowId, UUID environmentId, UUID workspaceId, String workspace,
               UUID teamId, UUID requestedBy) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final JobMessages messages;
    private final JobDispatcher dispatcher;
    private final Queues queues;
    private final AuditLog audit;
    private final JsonMapper json;

    public ProvisioningActivitiesImpl(JdbcClient jdbc, TransactionTemplate tx, JobMessages messages, JobDispatcher dispatcher,
                                      Queues queues, AuditLog audit, JsonMapper json) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.messages = messages;
        this.dispatcher = dispatcher;
        this.queues = queues;
        this.audit = audit;
        this.json = json;
    }

    @Override
    public void dispatch(UUID jobId, String action) {
        JobMessages.Message message = messages.forJob(jobId, action);
        dispatcher.send(queues.jobs, message.groupId(), jobId + ":" + action, message.body());
    }

    @Override
    public void planning(UUID jobId) {
        tx.executeWithoutResult(s -> {
            Job job = lock(jobId);
            if (job.status().equals("QUEUED")) {
                setJob(job, "PLANNING");
                setWorkflow(job, "RUNNING", null);
                setEnvironment(job, "PROVISIONING");
                lockWorkspace(job);
            }
        });
    }

    @Override
    public void attemptFailed(UUID jobId, int attempt, String error) {
        tx.executeWithoutResult(s -> {
            Job job = lock(jobId);
            if (!TERMINAL.contains(job.status())) {
                jdbc.sql("UPDATE provisioning_jobs SET attempts = GREATEST(attempts, :a), error = :e, updated_at = now() WHERE id = :id")
                        .param("a", attempt).param("e", error).param("id", job.id()).update();
                jdbc.sql("UPDATE workflows SET attempts = GREATEST(attempts, :a), last_error = :e, updated_at = now() WHERE id = :id")
                        .param("a", attempt).param("e", error).param("id", job.workflowId()).update();
            }
        });
    }

    @Override
    public void planned(UUID jobId, String summary, List<Map<String, Object>> changes, boolean awaitingApproval) {
        tx.executeWithoutResult(s -> {
            Job job = lock(jobId);
            if (!job.status().equals("QUEUED") && !job.status().equals("PLANNING")) {
                return;
            }
            jdbc.sql("""
                            UPDATE provisioning_jobs SET plan_summary = :s, plan_changes = CAST(:c AS jsonb), plan_location = :l, updated_at = now()
                            WHERE id = :id
                            """)
                    .param("s", summary).param("c", json.writeValueAsString(changes == null ? List.of() : changes))
                    .param("l", "plans/" + job.id() + ".tfplan").param("id", job.id()).update();
            lockWorkspace(job);
            if (awaitingApproval) {
                setJob(job, "AWAITING_APPROVAL");
                setWorkflow(job, "AWAITING_APPROVAL", null);
                setEnvironment(job, "AWAITING_APPROVAL");
                audit.record(null, job.teamId(), "PLAN_AWAITING_APPROVAL", "provisioning_job", job.id(), Map.of("plan", String.valueOf(summary)));
            } else {
                setJob(job, "APPLYING");
                setWorkflow(job, "RUNNING", null);
                setEnvironment(job, "PROVISIONING");
            }
        });
    }

    @Override
    public void reviewed(UUID jobId, ProvisionWorkflow.Review review, boolean reconcile) {
        tx.executeWithoutResult(s -> {
            Job job = lock(jobId);
            if (!job.status().equals("AWAITING_APPROVAL")) {
                return;
            }
            jdbc.sql("UPDATE provisioning_jobs SET reviewed_by = :u, reviewed_at = now(), review_comment = :c WHERE id = :id")
                    .param("u", review.reviewerId()).param("c", review.comment()).param("id", jobId).update();
            Map<String, Object> details = Map.of("comment", String.valueOf(review.comment()));
            if (review.approve()) {
                jdbc.sql("UPDATE provisioning_jobs SET approved_by = :u, approved_at = now() WHERE id = :id")
                        .param("u", review.reviewerId()).param("id", jobId).update();
                setJob(job, "APPLYING");
                setWorkflow(job, "RUNNING", null);
                setEnvironment(job, "PROVISIONING");
                audit.record(review.reviewerId(), job.teamId(), "PLAN_APPROVED", "provisioning_job", jobId, details);
            } else {
                String reviewer = jdbc.sql("SELECT email FROM users WHERE id = :id").param("id", review.reviewerId()).query(String.class).single();
                jdbc.sql("UPDATE provisioning_jobs SET error = :e WHERE id = :id").param("e", "Plan rejected: " + review.comment()).param("id", jobId).update();
                setJob(job, "CANCELLED");
                setWorkflow(job, "CANCELLED", "Plan rejected by " + reviewer);
                setEnvironment(job, reconcile ? "DRIFTED" : "CANCELLED");
                unlockWorkspace(job);
                audit.record(review.reviewerId(), job.teamId(), "PLAN_REJECTED", "provisioning_job", jobId, details);
            }
        });
    }

    @Override
    public void expired(UUID jobId, boolean reconcile) {
        tx.executeWithoutResult(s -> {
            Job job = lock(jobId);
            if (!job.status().equals("AWAITING_APPROVAL")) {
                return;
            }
            String error = "Nobody reviewed the plan before it expired";
            jdbc.sql("UPDATE provisioning_jobs SET error = :e WHERE id = :id").param("e", error).param("id", jobId).update();
            setJob(job, "CANCELLED");
            setWorkflow(job, "CANCELLED", error);
            setEnvironment(job, reconcile ? "DRIFTED" : "CANCELLED");
            unlockWorkspace(job);
            audit.record(null, job.teamId(), "PLAN_EXPIRED", "provisioning_job", jobId, Map.of());
        });
    }

    @Override
    public void applied(UUID jobId, List<WorkerEvent.Resource> resources, Map<String, Object> outputs, boolean reconcile) {
        tx.executeWithoutResult(s -> {
            Job job = lock(jobId);
            if (!job.status().equals("APPLYING")) {
                return;
            }
            List<WorkerEvent.Resource> applied = resources == null ? List.of() : resources;
            Map<String, Object> values = outputs == null ? Map.of() : outputs;
            jdbc.sql("UPDATE provisioning_jobs SET outputs = CAST(:o AS jsonb), error = NULL WHERE id = :id")
                    .param("o", json.writeValueAsString(values)).param("id", job.id()).update();
            setJob(job, "SUCCEEDED");
            recordResources(job, applied);
            recordCredentials(job, values);
            unlockWorkspace(job);
            Map<String, Object> details = Map.of("workspace", job.workspace(), "resources", applied.size());
            if (reconcile) {
                // The reconcile decides when the environment is READY, after any release it restores
                audit.record(null, job.teamId(), "RECONCILE_APPLIED", "environment", job.environmentId(), details);
            } else {
                setWorkflow(job, "SUCCEEDED", null);
                setEnvironment(job, "READY");
                audit.record(null, job.teamId(), "ENVIRONMENT_READY", "environment", job.environmentId(), details);
            }
        });
    }

    @Override
    public void failed(UUID jobId, int attempt, String error, boolean reconcile) {
        tx.executeWithoutResult(s -> {
            Job job = lock(jobId);
            if (TERMINAL.contains(job.status())) {
                return;
            }
            jdbc.sql("UPDATE provisioning_jobs SET attempts = GREATEST(attempts, :a), error = :e WHERE id = :id")
                    .param("a", attempt).param("e", error).param("id", job.id()).update();
            setJob(job, "FAILED");
            setWorkflow(job, "FAILED", error);
            setEnvironment(job, reconcile ? "DRIFTED" : "FAILED");
            unlockWorkspace(job);
            audit.record(null, job.teamId(), reconcile ? "RECONCILE_FAILED" : "PROVISIONING_FAILED", "provisioning_job", job.id(),
                    Map.of("attempts", attempt, "error", String.valueOf(error)));
        });
    }

    private Job lock(UUID jobId) {
        return jdbc.sql("""
                        SELECT j.id, j.status, j.workflow_id, w.environment_id, j.workspace_id, ws.name AS workspace, w.team_id, w.requested_by
                        FROM provisioning_jobs j
                        JOIN workflows w ON w.id = j.workflow_id
                        JOIN terraform_workspaces ws ON ws.id = j.workspace_id
                        WHERE j.id = :id
                        FOR UPDATE OF j
                        """)
                .param("id", jobId)
                .query((rs, n) -> new Job(rs.getObject("id", UUID.class), rs.getString("status"), rs.getObject("workflow_id", UUID.class),
                        rs.getObject("environment_id", UUID.class), rs.getObject("workspace_id", UUID.class), rs.getString("workspace"),
                        rs.getObject("team_id", UUID.class), rs.getObject("requested_by", UUID.class)))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Unknown provisioning job " + jobId));
    }

    private void setJob(Job job, String status) {
        jdbc.sql("UPDATE provisioning_jobs SET status = :s, updated_at = now() WHERE id = :id").param("s", status).param("id", job.id()).update();
    }

    private void setWorkflow(Job job, String status, String error) {
        jdbc.sql("UPDATE workflows SET status = :s, last_error = COALESCE(:e, last_error), updated_at = now() WHERE id = :id")
                .param("s", status).param("e", error).param("id", job.workflowId()).update();
    }

    private void setEnvironment(Job job, String status) {
        jdbc.sql("UPDATE environments SET status = :s, updated_at = now() WHERE id = :id").param("s", status).param("id", job.environmentId()).update();
    }

    private void lockWorkspace(Job job) {
        jdbc.sql("UPDATE terraform_workspaces SET lock_owner = :o, locked_at = now() WHERE id = :id AND lock_owner IS NULL")
                .param("o", "job:" + job.id()).param("id", job.workspaceId()).update();
    }

    private void unlockWorkspace(Job job) {
        jdbc.sql("UPDATE terraform_workspaces SET lock_owner = NULL, locked_at = NULL WHERE id = :id AND lock_owner = :o")
                .param("o", "job:" + job.id()).param("id", job.workspaceId()).update();
    }

    private void recordResources(Job job, List<WorkerEvent.Resource> resources) {
        for (WorkerEvent.Resource r : resources) {
            jdbc.sql("""
                            INSERT INTO infrastructure_resources (environment_id, workspace_id, terraform_address, resource_type, provider_id, status)
                            VALUES (:e, :w, :a, :t, :p, 'ACTIVE')
                            ON CONFLICT (workspace_id, terraform_address) DO UPDATE
                                SET resource_type = EXCLUDED.resource_type, provider_id = EXCLUDED.provider_id, status = 'ACTIVE', updated_at = now()
                            """)
                    .param("e", job.environmentId()).param("w", job.workspaceId()).param("a", r.address())
                    .param("t", r.type()).param("p", r.providerId()).update();
        }
        List<String> addresses = resources.stream().map(WorkerEvent.Resource::address).toList();
        jdbc.sql("""
                        UPDATE infrastructure_resources SET status = 'DESTROYED', updated_at = now()
                        WHERE workspace_id = :w AND status <> 'DESTROYED' AND NOT (terraform_address = ANY (CAST(:a AS text[])))
                        """)
                .param("w", job.workspaceId()).param("a", addresses.toArray(String[]::new)).update();
    }

    // Only the Vault path is stored; the credentials themselves never leave Vault and the workload's Secret
    private void recordCredentials(Job job, Map<String, Object> outputs) {
        Object path = outputs.get("database_credentials_path");
        if (path == null || String.valueOf(path).isBlank()) {
            return;
        }
        Integer ttl = outputs.get("database_credentials_ttl") instanceof Number n ? n.intValue() : null;
        jdbc.sql("""
                        INSERT INTO secrets_metadata (environment_id, name, provider, external_ref, lease_ttl_seconds, created_by)
                        VALUES (:e, 'DATABASE_CREDENTIALS', 'VAULT', :ref, :ttl, :by)
                        ON CONFLICT (environment_id, name) DO UPDATE
                            SET provider = EXCLUDED.provider, external_ref = EXCLUDED.external_ref, lease_ttl_seconds = EXCLUDED.lease_ttl_seconds
                        """)
                .param("e", job.environmentId()).param("ref", String.valueOf(path)).param("ttl", ttl).param("by", job.requestedBy())
                .update();
    }
}
