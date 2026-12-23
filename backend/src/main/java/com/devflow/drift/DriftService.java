package com.devflow.drift;

import com.devflow.audit.AuditLog;
import com.devflow.common.ApiException;
import com.devflow.common.RequestHash;
import com.devflow.identity.CurrentUser;
import com.devflow.messaging.Outbox;
import com.devflow.projects.ProjectService;
import com.devflow.projects.ProjectService.ProjectRef;
import com.devflow.teams.TeamRole;
import com.devflow.workflows.IdempotentRequests;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class DriftService {

    public record CheckAccepted(UUID workflowId, String status, UUID driftCheckId, UUID environmentId) {
    }

    public record ReconcileAccepted(UUID workflowId, String status, UUID environmentId, UUID provisioningJobId, boolean requiresApproval) {
    }

    public record Result<T>(T accepted, boolean created) {
    }

    public record DriftCheck(UUID id, UUID workflowId, String status, List<Map<String, Object>> terraform,
                             List<Map<String, Object>> kubernetes, String error, OffsetDateTime startedAt, OffsetDateTime finishedAt) {
    }

    private record Target(UUID id, UUID projectId, String name, String status) {
    }

    private final JdbcClient jdbc;
    private final ProjectService projects;
    private final IdempotentRequests idempotency;
    private final DriftChecks checks;
    private final Outbox outbox;
    private final AuditLog audit;
    private final JsonMapper json;

    public DriftService(JdbcClient jdbc, ProjectService projects, IdempotentRequests idempotency, DriftChecks checks, Outbox outbox,
                        AuditLog audit, JsonMapper json) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.idempotency = idempotency;
        this.checks = checks;
        this.outbox = outbox;
        this.audit = audit;
        this.json = json;
    }

    @Transactional
    public Result<CheckAccepted> requestCheck(CurrentUser user, UUID environmentId, String idempotencyKey) {
        Target env = lockEnvironment(environmentId);
        ProjectRef project = access(user, env.projectId(), TeamRole.DEVELOPER);
        String hash = RequestHash.of("drift-check", environmentId);
        Optional<UUID> replay = idempotency.begin(user, idempotencyKey, hash);
        if (replay.isPresent()) {
            return new Result<>(loadCheck(replay.get()), false);
        }
        checks.blocker(environmentId, env.status()).ifPresent(reason -> {
            throw ApiException.conflict("Drift check not possible now", reason);
        });
        DriftChecks.Created created = checks.create(environmentId, project.teamId(), env.projectId(), user.id(), idempotencyKey, hash);
        audit.record(user.id(), project.teamId(), "DRIFT_CHECK_REQUESTED", "environment", environmentId,
                Map.of("workflowId", created.workflowId().toString(), "checkId", created.checkId().toString()));
        return new Result<>(new CheckAccepted(created.workflowId(), "PENDING", created.checkId(), environmentId), true);
    }

    @SuppressWarnings("unchecked")
    public List<DriftCheck> history(CurrentUser user, UUID environmentId, int limit) {
        UUID projectId = jdbc.sql("SELECT project_id FROM environments WHERE id = :id").param("id", environmentId)
                .query(UUID.class).optional().orElseThrow(() -> ApiException.notFound("Environment"));
        access(user, projectId, TeamRole.VIEWER);
        return jdbc.sql("""
                        SELECT id, workflow_id, status, terraform_findings::text AS terraform, kubernetes_findings::text AS kubernetes,
                               error, started_at, finished_at
                        FROM drift_checks WHERE environment_id = :e ORDER BY started_at DESC, id LIMIT :limit
                        """)
                .param("e", environmentId).param("limit", Math.clamp(limit, 1, 100))
                .query((rs, n) -> new DriftCheck(rs.getObject("id", UUID.class), rs.getObject("workflow_id", UUID.class), rs.getString("status"),
                        json.readValue(rs.getString("terraform"), List.class), json.readValue(rs.getString("kubernetes"), List.class),
                        rs.getString("error"), rs.getObject("started_at", OffsetDateTime.class), rs.getObject("finished_at", OffsetDateTime.class)))
                .list();
    }

    /** Re-applies the declared state of a DRIFTED environment; the plan always needs four-eyes approval, whatever the environment. */
    @Transactional
    public Result<ReconcileAccepted> reconcile(CurrentUser user, UUID environmentId, String idempotencyKey) {
        Target env = lockEnvironment(environmentId);
        ProjectRef project = access(user, env.projectId(), TeamRole.DEVELOPER);
        String hash = RequestHash.of("reconcile", environmentId);
        Optional<UUID> replay = idempotency.begin(user, idempotencyKey, hash);
        if (replay.isPresent()) {
            return new Result<>(loadReconcile(replay.get()), false);
        }
        if (env.name().equals("production") && !project.role().atLeast(TeamRole.MAINTAINER)) {
            throw ApiException.forbidden("Production environments can only be reconciled by a MAINTAINER or OWNER of team " + project.teamSlug());
        }
        if (!env.status().equals("DRIFTED")) {
            throw ApiException.conflict("Environment not drifted", "The " + env.name() + " environment is " + env.status()
                    + "; only a DRIFTED environment can be reconciled");
        }
        Optional<String> running = jdbc.sql("""
                        SELECT type FROM workflows WHERE environment_id = :e AND status IN ('PENDING', 'RUNNING', 'AWAITING_APPROVAL') LIMIT 1
                        """)
                .param("e", environmentId).query(String.class).optional();
        if (running.isPresent()) {
            throw ApiException.conflict("Workflow in progress", "A " + running.get() + " workflow is still running in this environment");
        }
        UUID workspaceId = jdbc.sql("SELECT id FROM terraform_workspaces WHERE environment_id = :e").param("e", environmentId)
                .query(UUID.class).single();
        UUID workflowId = jdbc.sql("""
                        INSERT INTO workflows (type, status, team_id, project_id, environment_id, requested_by, idempotency_key, request_hash)
                        VALUES ('RECONCILE_ENVIRONMENT', 'PENDING', :team, :p, :e, :by, :key, :hash) RETURNING id
                        """)
                .param("team", project.teamId()).param("p", env.projectId()).param("e", environmentId)
                .param("by", user.id()).param("key", idempotencyKey).param("hash", hash)
                .query(UUID.class).single();
        UUID jobId = jdbc.sql("""
                        INSERT INTO provisioning_jobs (workflow_id, workspace_id, status, requires_approval)
                        VALUES (:w, :ws, 'QUEUED', true) RETURNING id
                        """)
                .param("w", workflowId).param("ws", workspaceId).query(UUID.class).single();
        outbox.startWorkflow(workflowId);
        audit.record(user.id(), project.teamId(), "RECONCILE_REQUESTED", "environment", environmentId,
                Map.of("workflowId", workflowId.toString(), "environment", env.name()));
        return new Result<>(new ReconcileAccepted(workflowId, "PENDING", environmentId, jobId, true), true);
    }

    private Target lockEnvironment(UUID id) {
        return jdbc.sql("SELECT id, project_id, name, status FROM environments WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query((rs, n) -> new Target(rs.getObject("id", UUID.class), rs.getObject("project_id", UUID.class), rs.getString("name"),
                        rs.getString("status")))
                .optional().orElseThrow(() -> ApiException.notFound("Environment"));
    }

    private ProjectRef access(CurrentUser user, UUID projectId, TeamRole minimum) {
        try {
            return projects.requireAccess(user, projectId, minimum);
        } catch (ApiException e) {
            throw e.status().value() == 404 ? ApiException.notFound("Environment") : e;
        }
    }

    private CheckAccepted loadCheck(UUID workflowId) {
        return jdbc.sql("SELECT w.id, w.status, d.id AS check_id, d.environment_id FROM workflows w JOIN drift_checks d ON d.workflow_id = w.id WHERE w.id = :id")
                .param("id", workflowId)
                .query((rs, n) -> new CheckAccepted(rs.getObject("id", UUID.class), rs.getString("status"), rs.getObject("check_id", UUID.class),
                        rs.getObject("environment_id", UUID.class)))
                .single();
    }

    private ReconcileAccepted loadReconcile(UUID workflowId) {
        return jdbc.sql("SELECT w.id, w.status, w.environment_id, j.id AS job_id FROM workflows w JOIN provisioning_jobs j ON j.workflow_id = w.id WHERE w.id = :id")
                .param("id", workflowId)
                .query((rs, n) -> new ReconcileAccepted(rs.getObject("id", UUID.class), rs.getString("status"), rs.getObject("environment_id", UUID.class),
                        rs.getObject("job_id", UUID.class), true))
                .single();
    }
}
