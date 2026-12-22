package com.devflow.provisioning;

import com.devflow.audit.AuditLog;
import com.devflow.catalog.Catalog;
import com.devflow.common.ApiException;
import com.devflow.common.RequestHash;
import com.devflow.identity.CurrentUser;
import com.devflow.messaging.Outbox;
import com.devflow.projects.ProjectService;
import com.devflow.projects.ProjectService.ProjectRef;
import com.devflow.teams.TeamRole;
import com.devflow.workflows.IdempotentRequests;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProvisioningService {

    public record EnvironmentRequest(String environment, String cloud, String region, String cpu, String memory) {
    }

    public record Accepted(UUID workflowId, String status, UUID projectId, UUID environmentId, UUID provisioningJobId,
                           String workspace, boolean requiresApproval) {
    }

    public record Result(Accepted accepted, boolean created) {
    }

    private final JdbcClient jdbc;
    private final ProjectService projects;
    private final Catalog catalog;
    private final AuditLog audit;
    private final Outbox outbox;
    private final IdempotentRequests idempotency;

    public ProvisioningService(JdbcClient jdbc, ProjectService projects, Catalog catalog, AuditLog audit, Outbox outbox,
                               IdempotentRequests idempotency) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.catalog = catalog;
        this.audit = audit;
        this.outbox = outbox;
        this.idempotency = idempotency;
    }

    /** Records the request and queues a PLAN message in the same transaction; a Terraform worker picks it up, so this returns at once. */
    @Transactional
    public Result requestEnvironment(CurrentUser user, UUID projectId, String idempotencyKey, EnvironmentRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 255) {
            throw ApiException.badRequest("Idempotency-Key header must be 1-255 characters");
        }
        catalog.requireEnvironment(request.environment());
        catalog.requireCloudRegion(request.cloud(), request.region());
        ResourceSpec resources = ResourceSpec.parse(request.cpu(), request.memory());
        ProjectRef project = projects.requireAccess(user, projectId, TeamRole.DEVELOPER);

        String hash = RequestHash.of("environment", projectId, request.environment(), request.cloud(), request.region(),
                resources.cpuMillicores(), resources.memoryMib());
        Optional<UUID> replay = idempotency.begin(user, idempotencyKey, hash);
        if (replay.isPresent()) {
            return new Result(load(replay.get()), false);
        }

        boolean production = request.environment().equals("production");
        if (production && !project.role().atLeast(TeamRole.MAINTAINER)) {
            throw ApiException.forbidden("Production environments can only be requested by a MAINTAINER or OWNER of team " + project.teamSlug());
        }
        if (jdbc.sql("SELECT 1 FROM environments WHERE project_id = :p AND name = :n")
                .param("p", projectId).param("n", request.environment()).query(Integer.class).optional().isPresent()) {
            throw ApiException.conflict("Environment already exists",
                    "Project " + project.name() + " already has a " + request.environment() + " environment");
        }

        UUID environmentId = jdbc.sql("""
                        INSERT INTO environments (project_id, name, cloud, region, cpu_millicores, memory_mib, status)
                        VALUES (:p, :n, :cloud, :region, :cpu, :mem, 'REQUESTED') RETURNING id
                        """)
                .param("p", projectId).param("n", request.environment()).param("cloud", request.cloud())
                .param("region", request.region()).param("cpu", resources.cpuMillicores()).param("mem", resources.memoryMib())
                .query(UUID.class).single();
        String workspace = project.teamSlug() + "-" + project.name() + "-" + request.environment();
        UUID workspaceId = jdbc.sql("""
                        INSERT INTO terraform_workspaces (environment_id, name, state_backend, state_key)
                        VALUES (:e, :name, 's3', :key) RETURNING id
                        """)
                .param("e", environmentId).param("name", workspace)
                .param("key", "devflow/" + project.teamSlug() + "/" + project.name() + "/" + request.environment() + "/terraform.tfstate")
                .query(UUID.class).single();
        UUID workflowId = jdbc.sql("""
                        INSERT INTO workflows (type, status, team_id, project_id, environment_id, requested_by, idempotency_key, request_hash)
                        VALUES ('PROVISION_ENVIRONMENT', 'PENDING', :team, :p, :e, :by, :key, :hash) RETURNING id
                        """)
                .param("team", project.teamId()).param("p", projectId).param("e", environmentId)
                .param("by", user.id()).param("key", idempotencyKey).param("hash", hash)
                .query(UUID.class).single();
        UUID jobId = jdbc.sql("""
                        INSERT INTO provisioning_jobs (workflow_id, workspace_id, status, requires_approval)
                        VALUES (:w, :ws, 'QUEUED', :approval) RETURNING id
                        """)
                .param("w", workflowId).param("ws", workspaceId).param("approval", production)
                .query(UUID.class).single();
        outbox.enqueue(Outbox.PROVISIONING_JOBS, workspace, Map.of("jobId", jobId.toString(), "action", "PLAN"));
        audit.record(user.id(), project.teamId(), "ENVIRONMENT_REQUESTED", "environment", environmentId,
                Map.of("project", project.name(), "environment", request.environment(), "cloud", request.cloud(),
                        "region", request.region(), "workflowId", workflowId.toString(), "requiresApproval", production));
        return new Result(new Accepted(workflowId, "PENDING", projectId, environmentId, jobId, workspace, production), true);
    }

    private Accepted load(UUID workflowId) {
        return jdbc.sql("""
                        SELECT w.id, w.status, w.project_id, w.environment_id, j.id AS job_id, ws.name AS workspace, j.requires_approval
                        FROM workflows w
                        JOIN provisioning_jobs j ON j.workflow_id = w.id
                        JOIN terraform_workspaces ws ON ws.id = j.workspace_id
                        WHERE w.id = :id
                        """)
                .param("id", workflowId)
                .query((rs, n) -> new Accepted(rs.getObject("id", UUID.class), rs.getString("status"),
                        rs.getObject("project_id", UUID.class), rs.getObject("environment_id", UUID.class),
                        rs.getObject("job_id", UUID.class), rs.getString("workspace"), rs.getBoolean("requires_approval")))
                .single();
    }
}
