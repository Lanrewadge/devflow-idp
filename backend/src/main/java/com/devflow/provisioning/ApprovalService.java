package com.devflow.provisioning;

import com.devflow.common.ApiException;
import com.devflow.identity.CurrentUser;
import com.devflow.orchestration.ProvisionWorkflow;
import com.devflow.orchestration.WorkflowIds;
import com.devflow.teams.TeamRole;
import com.devflow.teams.TeamService;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowUpdateException;
import io.temporal.failure.ApplicationFailure;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class ApprovalService {

    public enum Decision { APPROVE, REJECT }

    private record Job(UUID workflowId, String status, UUID teamId, String teamSlug, UUID requestedBy) {
    }

    private final JdbcClient jdbc;
    private final TeamService teams;
    private final WorkflowClient client;

    public ApprovalService(JdbcClient jdbc, TeamService teams, WorkflowClient client) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.client = client;
    }

    /**
     * Four-eyes rule: a MAINTAINER or OWNER other than the requester reviews the stored plan before it is applied.
     * Sent as a Temporal update, which the workflow validates and records before answering; no row lock is held meanwhile.
     */
    public UUID decide(CurrentUser user, UUID jobId, Decision decision, String comment) {
        Job job = jdbc.sql("""
                        SELECT j.workflow_id, j.status, w.team_id, t.slug, w.requested_by
                        FROM provisioning_jobs j JOIN workflows w ON w.id = j.workflow_id JOIN teams t ON t.id = w.team_id
                        WHERE j.id = :id
                        """)
                .param("id", jobId)
                .query((rs, n) -> new Job(rs.getObject("workflow_id", UUID.class), rs.getString("status"), rs.getObject("team_id", UUID.class),
                        rs.getString("slug"), rs.getObject("requested_by", UUID.class)))
                .optional().orElseThrow(() -> ApiException.notFound("Provisioning job"));
        try {
            teams.requireRole(user, job.teamId(), job.teamSlug(), TeamRole.MAINTAINER);
        } catch (ApiException e) {
            throw e.status().value() == 404 ? ApiException.notFound("Provisioning job") : e;
        }
        if (!job.status().equals("AWAITING_APPROVAL")) {
            throw notAwaiting(job.status());
        }
        if (user.id().equals(job.requestedBy())) {
            throw ApiException.forbidden("Four-eyes rule: someone other than the requester must review this plan");
        }
        try {
            client.newUntypedWorkflowStub(WorkflowIds.provision(job.workflowId()), Optional.empty(), Optional.empty())
                    .update("review", String.class, new ProvisionWorkflow.Review(user.id(), decision == Decision.APPROVE, comment));
        } catch (WorkflowUpdateException e) {
            // The validator re-checks both rules against the workflow's own state, which wins any race with another reviewer
            if (e.getCause() instanceof ApplicationFailure failure && failure.getType().equals(IllegalArgumentException.class.getName())) {
                throw ApiException.forbidden(failure.getOriginalMessage());
            }
            throw notAwaiting(currentStatus(jobId));
        } catch (WorkflowNotFoundException e) {
            throw notAwaiting(currentStatus(jobId));
        }
        return job.workflowId();
    }

    private String currentStatus(UUID jobId) {
        return jdbc.sql("SELECT status FROM provisioning_jobs WHERE id = :id").param("id", jobId).query(String.class).single();
    }

    private static ApiException notAwaiting(String status) {
        return ApiException.conflict("Not awaiting approval", "This job is " + status + ", so it cannot be reviewed");
    }
}
