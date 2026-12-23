package com.devflow.workflows;

import com.devflow.common.ApiException;
import com.devflow.identity.CurrentUser;
import com.devflow.teams.TeamRole;
import com.devflow.teams.TeamService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
public class WorkflowService {

    public static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELLED");

    public record Review(String reviewedBy, OffsetDateTime reviewedAt, String comment, String approvedBy) {
    }

    public record Job(UUID id, String status, boolean requiresApproval, String workspace, String planSummary,
                      List<Map<String, Object>> planChanges, Map<String, Object> outputs, Review review, String error) {
    }

    public record Deployment(UUID id, String status, String image, String strategy, String gitCommit, String revertCommit,
                             String message, String failureReason) {
    }

    public record DriftCheck(UUID id, String status, List<Map<String, Object>> terraform, List<Map<String, Object>> kubernetes, String error) {
    }

    public record Workflow(UUID id, String type, String status, String team, UUID projectId, String project,
                           UUID environmentId, String environment, String engineWorkflowId, Job provisioningJob, Deployment deployment,
                           DriftCheck driftCheck, int attempts, String lastError, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    private final JdbcClient jdbc;
    private final TeamService teams;
    private final JsonMapper json;

    public WorkflowService(JdbcClient jdbc, TeamService teams, JsonMapper json) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.json = json;
    }

    public Workflow get(CurrentUser user, UUID id) {
        Workflow workflow = find(id).orElseThrow(() -> ApiException.notFound("Workflow"));
        UUID teamId = jdbc.sql("SELECT team_id FROM workflows WHERE id = :id").param("id", id).query(UUID.class).single();
        try {
            teams.requireRole(user, teamId, workflow.team(), TeamRole.VIEWER);
        } catch (ApiException e) {
            throw e.status().value() == 404 ? ApiException.notFound("Workflow") : e;
        }
        return workflow;
    }

    /** Unchecked read used by the status stream after access was verified once. */
    @SuppressWarnings("unchecked")
    public Optional<Workflow> find(UUID id) {
        return jdbc.sql("""
                        SELECT w.id, w.type, w.status, t.slug, w.project_id, p.name AS project, w.environment_id, e.name AS environment,
                               w.engine_workflow_id, w.attempts, w.last_error, w.created_at, w.updated_at,
                               j.id AS job_id, j.status AS job_status, j.requires_approval, ws.name AS workspace, j.plan_summary, j.error,
                               j.plan_changes::text AS plan_changes, j.outputs::text AS outputs, rv.email AS reviewed_by, j.reviewed_at,
                               j.review_comment, ap.email AS approved_by,
                               d.id AS deployment_id, d.status AS deployment_status, d.image, d.strategy, d.git_commit, d.revert_commit,
                               d.message AS deployment_message, d.failure_reason,
                               dc.id AS check_id, dc.status AS check_status, dc.terraform_findings::text AS terraform_findings,
                               dc.kubernetes_findings::text AS kubernetes_findings, dc.error AS check_error
                        FROM workflows w
                        JOIN teams t ON t.id = w.team_id
                        JOIN projects p ON p.id = w.project_id
                        LEFT JOIN environments e ON e.id = w.environment_id
                        LEFT JOIN provisioning_jobs j ON j.workflow_id = w.id
                        LEFT JOIN terraform_workspaces ws ON ws.id = j.workspace_id
                        LEFT JOIN users rv ON rv.id = j.reviewed_by
                        LEFT JOIN users ap ON ap.id = j.approved_by
                        LEFT JOIN deployment_history d ON d.workflow_id = w.id
                        LEFT JOIN drift_checks dc ON dc.workflow_id = w.id
                        WHERE w.id = :id
                        """)
                .param("id", id)
                .query((rs, n) -> new Workflow(rs.getObject("id", UUID.class), rs.getString("type"), rs.getString("status"),
                        rs.getString("slug"), rs.getObject("project_id", UUID.class), rs.getString("project"),
                        rs.getObject("environment_id", UUID.class), rs.getString("environment"), rs.getString("engine_workflow_id"),
                        rs.getObject("job_id") == null ? null : new Job(rs.getObject("job_id", UUID.class), rs.getString("job_status"),
                                rs.getBoolean("requires_approval"), rs.getString("workspace"), rs.getString("plan_summary"),
                                rs.getString("plan_changes") == null ? List.of() : json.readValue(rs.getString("plan_changes"), List.class),
                                rs.getString("outputs") == null ? Map.of() : json.readValue(rs.getString("outputs"), Map.class),
                                rs.getString("reviewed_by") == null ? null : new Review(rs.getString("reviewed_by"),
                                        rs.getObject("reviewed_at", OffsetDateTime.class), rs.getString("review_comment"), rs.getString("approved_by")),
                                rs.getString("error")),
                        rs.getObject("deployment_id") == null ? null : new Deployment(rs.getObject("deployment_id", UUID.class),
                                rs.getString("deployment_status"), rs.getString("image"), rs.getString("strategy"), rs.getString("git_commit"),
                                rs.getString("revert_commit"), rs.getString("deployment_message"), rs.getString("failure_reason")),
                        rs.getObject("check_id") == null ? null : new DriftCheck(rs.getObject("check_id", UUID.class), rs.getString("check_status"),
                                json.readValue(rs.getString("terraform_findings"), List.class), json.readValue(rs.getString("kubernetes_findings"), List.class),
                                rs.getString("check_error")),
                        rs.getInt("attempts"), rs.getString("last_error"),
                        rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class)))
                .optional();
    }
}
