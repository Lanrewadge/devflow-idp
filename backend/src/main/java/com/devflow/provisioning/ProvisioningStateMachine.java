package com.devflow.provisioning;

import com.devflow.audit.AuditLog;
import com.devflow.messaging.Outbox;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Applies worker events to jobs, workflows and environments; every transition is guarded by the job's current status. */
@Service
public class ProvisioningStateMachine {

    private static final Logger log = LoggerFactory.getLogger(ProvisioningStateMachine.class);
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELLED");

    record Job(UUID id, String status, UUID workflowId, UUID environmentId, UUID workspaceId, String workspace,
               UUID teamId, UUID requestedBy, boolean requiresApproval) {
    }

    private final JdbcClient jdbc;
    private final Outbox outbox;
    private final AuditLog audit;
    private final JsonMapper json;

    public ProvisioningStateMachine(JdbcClient jdbc, Outbox outbox, AuditLog audit, JsonMapper json) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.audit = audit;
        this.json = json;
    }

    @Transactional
    public void handle(WorkerEvent event) {
        int fresh = jdbc.sql("INSERT INTO processed_events (event_id, job_id, type) VALUES (:e, :j, :t) ON CONFLICT DO NOTHING")
                .param("e", event.eventId()).param("j", event.jobId()).param("t", event.type().name()).update();
        if (fresh == 0) {
            log.info("Duplicate event {} for job {} ignored", event.eventId(), event.jobId());
            return;
        }
        Job job = lockJob(event.jobId());
        switch (event.type()) {
            case PLAN_STARTED -> {
                if (job.status().equals("QUEUED")) {
                    setJob(job, "PLANNING");
                    setWorkflow(job, "RUNNING", null);
                    setEnvironment(job, "PROVISIONING");
                    lockWorkspace(job);
                }
            }
            case PLANNED -> {
                if (job.status().equals("QUEUED") || job.status().equals("PLANNING")) {
                    jdbc.sql("""
                                    UPDATE provisioning_jobs SET plan_summary = :s, plan_changes = CAST(:c AS jsonb), plan_location = :l, updated_at = now()
                                    WHERE id = :id
                                    """)
                            .param("s", event.planSummary()).param("c", json.writeValueAsString(event.planChanges() == null ? List.of() : event.planChanges()))
                            .param("l", "plans/" + job.id() + ".tfplan").param("id", job.id()).update();
                    lockWorkspace(job);
                    if (job.requiresApproval()) {
                        setJob(job, "AWAITING_APPROVAL");
                        setWorkflow(job, "AWAITING_APPROVAL", null);
                        setEnvironment(job, "AWAITING_APPROVAL");
                        audit.record(null, job.teamId(), "PLAN_AWAITING_APPROVAL", "provisioning_job", job.id(), Map.of("plan", String.valueOf(event.planSummary())));
                    } else {
                        startApply(job);
                    }
                }
            }
            case APPLY_STARTED -> {
                // Informational: the job is already APPLYING when the APPLY message was queued
            }
            case APPLIED -> {
                if (job.status().equals("APPLYING")) {
                    jdbc.sql("UPDATE provisioning_jobs SET outputs = CAST(:o AS jsonb), error = NULL WHERE id = :id")
                            .param("o", json.writeValueAsString(event.outputs() == null ? Map.of() : event.outputs())).param("id", job.id()).update();
                    setJob(job, "SUCCEEDED");
                    setWorkflow(job, "SUCCEEDED", null);
                    setEnvironment(job, "READY");
                    recordResources(job, event.resources() == null ? List.of() : event.resources());
                    unlockWorkspace(job);
                    audit.record(null, job.teamId(), "ENVIRONMENT_READY", "environment", job.environmentId(),
                            Map.of("workspace", job.workspace(), "resources", event.resources() == null ? 0 : event.resources().size()));
                }
            }
            case ATTEMPT_FAILED -> {
                if (!TERMINAL.contains(job.status())) {
                    jdbc.sql("UPDATE provisioning_jobs SET attempts = GREATEST(attempts, :a), error = :e, updated_at = now() WHERE id = :id")
                            .param("a", event.attempt()).param("e", event.error()).param("id", job.id()).update();
                    jdbc.sql("UPDATE workflows SET attempts = GREATEST(attempts, :a), last_error = :e, updated_at = now() WHERE id = :id")
                            .param("a", event.attempt()).param("e", event.error()).param("id", job.workflowId()).update();
                }
            }
            case FAILED -> {
                if (!TERMINAL.contains(job.status())) {
                    jdbc.sql("UPDATE provisioning_jobs SET attempts = GREATEST(attempts, :a), error = :e WHERE id = :id")
                            .param("a", event.attempt()).param("e", event.error()).param("id", job.id()).update();
                    setJob(job, "FAILED");
                    setWorkflow(job, "FAILED", event.error());
                    setEnvironment(job, "FAILED");
                    unlockWorkspace(job);
                    audit.record(null, job.teamId(), "PROVISIONING_FAILED", "provisioning_job", job.id(),
                            Map.of("attempts", event.attempt(), "error", String.valueOf(event.error())));
                }
            }
        }
    }

    Job lockJob(UUID jobId) {
        return jdbc.sql("""
                        SELECT j.id, j.status, j.workflow_id, w.environment_id, j.workspace_id, ws.name AS workspace, w.team_id, w.requested_by, j.requires_approval
                        FROM provisioning_jobs j
                        JOIN workflows w ON w.id = j.workflow_id
                        JOIN terraform_workspaces ws ON ws.id = j.workspace_id
                        WHERE j.id = :id
                        FOR UPDATE OF j
                        """)
                .param("id", jobId)
                .query((rs, n) -> new Job(rs.getObject("id", UUID.class), rs.getString("status"), rs.getObject("workflow_id", UUID.class),
                        rs.getObject("environment_id", UUID.class), rs.getObject("workspace_id", UUID.class), rs.getString("workspace"),
                        rs.getObject("team_id", UUID.class), rs.getObject("requested_by", UUID.class), rs.getBoolean("requires_approval")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Unknown provisioning job " + jobId));
    }

    void startApply(Job job) {
        setJob(job, "APPLYING");
        setWorkflow(job, "RUNNING", null);
        setEnvironment(job, "PROVISIONING");
        outbox.enqueue(Outbox.PROVISIONING_JOBS, job.workspace(), Map.of("jobId", job.id().toString(), "action", "APPLY"));
    }

    void setJob(Job job, String status) {
        jdbc.sql("UPDATE provisioning_jobs SET status = :s, updated_at = now() WHERE id = :id").param("s", status).param("id", job.id()).update();
    }

    void setWorkflow(Job job, String status, String error) {
        jdbc.sql("UPDATE workflows SET status = :s, last_error = COALESCE(:e, last_error), updated_at = now() WHERE id = :id")
                .param("s", status).param("e", error).param("id", job.workflowId()).update();
    }

    void setEnvironment(Job job, String status) {
        jdbc.sql("UPDATE environments SET status = :s, updated_at = now() WHERE id = :id").param("s", status).param("id", job.environmentId()).update();
    }

    void lockWorkspace(Job job) {
        jdbc.sql("UPDATE terraform_workspaces SET lock_owner = :o, locked_at = now() WHERE id = :id AND lock_owner IS NULL")
                .param("o", "job:" + job.id()).param("id", job.workspaceId()).update();
    }

    void unlockWorkspace(Job job) {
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
}
