package com.devflow.deployments;

import com.devflow.audit.AuditLog;
import com.devflow.common.ApiException;
import com.devflow.common.RequestHash;
import com.devflow.identity.CurrentUser;
import com.devflow.messaging.Outbox;
import com.devflow.projects.ProjectService;
import com.devflow.projects.ProjectService.ProjectRef;
import com.devflow.teams.TeamRole;
import com.devflow.workflows.IdempotentRequests;
import com.devflow.workloads.WorkloadService;
import com.devflow.workloads.WorkloadService.Workload;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DeploymentService {

    public static final Set<String> STRATEGIES = Set.of("ROLLING", "BLUE_GREEN", "CANARY");
    // registry[:port]/path:tag or path@sha256:digest; a tag or digest is required so every release is pinned
    private static final Pattern IMAGE = Pattern.compile(
            "^(?:[a-z0-9.-]+(?::\\d{1,5})?/)?[a-z0-9]+(?:[._-][a-z0-9]+)*(?:/[a-z0-9]+(?:[._-][a-z0-9]+)*)*"
                    + "(?::([A-Za-z0-9_][A-Za-z0-9_.-]{0,127})|@(sha256:[a-f0-9]{64}))$");

    public record DeployRequest(String image, String strategy) {
    }

    public record Accepted(UUID workflowId, String status, UUID deploymentId, UUID environmentId, String image,
                           String strategy, int workloadVersion) {
    }

    public record Result(Accepted accepted, boolean created) {
    }

    public record Deployment(UUID id, UUID workflowId, String version, String image, String strategy, String status,
                             Integer workloadVersion, String gitCommit, String revertCommit, String message,
                             String failureReason, String deployedBy, OffsetDateTime startedAt, OffsetDateTime finishedAt) {
    }

    private record Target(UUID id, UUID projectId, String name, String status, int cpuMillicores, int memoryMib) {
    }

    private final JdbcClient jdbc;
    private final ProjectService projects;
    private final WorkloadService workloads;
    private final IdempotentRequests idempotency;
    private final Outbox outbox;
    private final AuditLog audit;

    public DeploymentService(JdbcClient jdbc, ProjectService projects, WorkloadService workloads, IdempotentRequests idempotency,
                             Outbox outbox, AuditLog audit) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.workloads = workloads;
        this.idempotency = idempotency;
        this.outbox = outbox;
        this.audit = audit;
    }

    /** Records the release and its workflow start in one transaction; the deployment worker changes the cluster only through Git. */
    @Transactional
    public Result request(CurrentUser user, UUID environmentId, String idempotencyKey, DeployRequest request) {
        String image = request.image() == null ? "" : request.image().trim();
        Matcher reference = IMAGE.matcher(image);
        if (image.length() > 512 || !reference.matches()) {
            throw ApiException.rejected("Invalid image", "image must be a reference with a tag or digest, e.g. registry.example.com/team/app:1.4.2", Map.of());
        }
        if ("latest".equals(reference.group(1))) {
            throw ApiException.rejected("Invalid image", "The latest tag is not allowed: use a tag that never moves, so a rollback restores the same code", Map.of());
        }
        String strategy = request.strategy() == null ? "ROLLING" : request.strategy().trim().toUpperCase(Locale.ROOT);
        if (!STRATEGIES.contains(strategy)) {
            throw ApiException.rejected("Invalid strategy", "strategy must be one of ROLLING, BLUE_GREEN or CANARY", Map.of());
        }

        Target env = lockEnvironment(environmentId);
        ProjectRef project = access(user, env.projectId(), TeamRole.DEVELOPER);
        String hash = RequestHash.of("deployment", environmentId, image, strategy);
        Optional<UUID> replay = idempotency.begin(user, idempotencyKey, hash);
        if (replay.isPresent()) {
            return new Result(load(replay.get()), false);
        }
        if (env.name().equals("production") && !project.role().atLeast(TeamRole.MAINTAINER)) {
            throw ApiException.forbidden("Production deployments can only be requested by a MAINTAINER or OWNER of team " + project.teamSlug());
        }
        if (!env.status().equals("READY")) {
            throw ApiException.conflict("Environment not ready", "The " + env.name() + " environment is " + env.status() + "; deployments need a READY environment");
        }
        Workload workload = workloads.latest(env.projectId()).orElseThrow(() -> ApiException.conflict("No workload registered",
                "Register the project's score.yaml with PUT /api/v1/projects/" + env.projectId() + "/workload first"));
        checkFits(workload, env);
        if (jdbc.sql("SELECT 1 FROM deployment_history WHERE environment_id = :e AND status IN ('PENDING', 'IN_PROGRESS')")
                .param("e", environmentId).query(Integer.class).optional().isPresent()) {
            throw ApiException.conflict("Deployment in progress", "The " + env.name() + " environment already has a deployment in progress");
        }
        // A release during a drift check would be reported as drift
        if (jdbc.sql("SELECT 1 FROM drift_checks WHERE environment_id = :e AND status = 'RUNNING'")
                .param("e", environmentId).query(Integer.class).optional().isPresent()) {
            throw ApiException.conflict("Drift check in progress", "The " + env.name() + " environment is being checked for drift; deploy when the check finishes");
        }

        UUID workflowId = jdbc.sql("""
                        INSERT INTO workflows (type, status, team_id, project_id, environment_id, requested_by, idempotency_key, request_hash)
                        VALUES ('DEPLOY', 'PENDING', :team, :p, :e, :by, :key, :hash) RETURNING id
                        """)
                .param("team", project.teamId()).param("p", env.projectId()).param("e", environmentId)
                .param("by", user.id()).param("key", idempotencyKey).param("hash", hash)
                .query(UUID.class).single();
        String version = reference.group(1) != null ? reference.group(1) : reference.group(2).substring(0, 19);
        UUID deploymentId = jdbc.sql("""
                        INSERT INTO deployment_history (environment_id, workflow_id, version, image, strategy, status, deployed_by, workload_id, message)
                        VALUES (:e, :w, :v, :image, :s, 'PENDING', :by, :workload, 'Queued for the deployment worker') RETURNING id
                        """)
                .param("e", environmentId).param("w", workflowId).param("v", version).param("image", image)
                .param("s", strategy).param("by", user.id()).param("workload", workload.id())
                .query(UUID.class).single();
        outbox.startWorkflow(workflowId);
        audit.record(user.id(), project.teamId(), "DEPLOYMENT_REQUESTED", "deployment", deploymentId,
                Map.of("project", project.name(), "environment", env.name(), "image", image, "strategy", strategy,
                        "workloadVersion", workload.version(), "workflowId", workflowId.toString()));
        return new Result(new Accepted(workflowId, "PENDING", deploymentId, environmentId, image, strategy, workload.version()), true);
    }

    public List<Deployment> history(CurrentUser user, UUID environmentId, int limit) {
        UUID projectId = jdbc.sql("SELECT project_id FROM environments WHERE id = :id").param("id", environmentId)
                .query(UUID.class).optional().orElseThrow(() -> ApiException.notFound("Environment"));
        access(user, projectId, TeamRole.VIEWER);
        return jdbc.sql("""
                        SELECT d.*, wl.version AS workload_version, u.email FROM deployment_history d
                        JOIN users u ON u.id = d.deployed_by
                        LEFT JOIN workloads wl ON wl.id = d.workload_id
                        WHERE d.environment_id = :e ORDER BY d.started_at DESC, d.id LIMIT :limit
                        """)
                .param("e", environmentId).param("limit", Math.clamp(limit, 1, 100))
                .query((rs, n) -> new Deployment(rs.getObject("id", UUID.class), rs.getObject("workflow_id", UUID.class),
                        rs.getString("version"), rs.getString("image"), rs.getString("strategy"), rs.getString("status"),
                        (Integer) rs.getObject("workload_version"), rs.getString("git_commit"), rs.getString("revert_commit"),
                        rs.getString("message"), rs.getString("failure_reason"), rs.getString("email"),
                        rs.getObject("started_at", OffsetDateTime.class), rs.getObject("finished_at", OffsetDateTime.class)))
                .list();
    }

    private void checkFits(Workload workload, Target env) {
        Object limits = workload.spec().get("limits");
        if (limits instanceof Map<?, ?> l && (((Integer) l.get("cpuMillicores")) > env.cpuMillicores() || ((Integer) l.get("memoryMib")) > env.memoryMib())) {
            throw ApiException.rejected("Workload too large",
                    "score.yaml limits (" + l.get("cpuMillicores") + "m, " + l.get("memoryMib") + "Mi) exceed the " + env.name()
                            + " environment (" + env.cpuMillicores() + "m, " + env.memoryMib() + "Mi)", Map.of());
        }
    }

    private Target lockEnvironment(UUID id) {
        return jdbc.sql("SELECT id, project_id, name, status, cpu_millicores, memory_mib FROM environments WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query((rs, n) -> new Target(rs.getObject("id", UUID.class), rs.getObject("project_id", UUID.class), rs.getString("name"),
                        rs.getString("status"), rs.getInt("cpu_millicores"), rs.getInt("memory_mib")))
                .optional().orElseThrow(() -> ApiException.notFound("Environment"));
    }

    private ProjectRef access(CurrentUser user, UUID projectId, TeamRole minimum) {
        try {
            return projects.requireAccess(user, projectId, minimum);
        } catch (ApiException e) {
            throw e.status().value() == 404 ? ApiException.notFound("Environment") : e;
        }
    }

    private Accepted load(UUID workflowId) {
        return jdbc.sql("""
                        SELECT w.id, w.status, d.id AS deployment_id, d.environment_id, d.image, d.strategy, wl.version
                        FROM workflows w JOIN deployment_history d ON d.workflow_id = w.id JOIN workloads wl ON wl.id = d.workload_id
                        WHERE w.id = :id
                        """)
                .param("id", workflowId)
                .query((rs, n) -> new Accepted(rs.getObject("id", UUID.class), rs.getString("status"), rs.getObject("deployment_id", UUID.class),
                        rs.getObject("environment_id", UUID.class), rs.getString("image"), rs.getString("strategy"), rs.getInt("version")))
                .single();
    }
}
