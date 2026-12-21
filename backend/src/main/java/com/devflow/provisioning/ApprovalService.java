package com.devflow.provisioning;

import com.devflow.audit.AuditLog;
import com.devflow.common.ApiException;
import com.devflow.identity.CurrentUser;
import com.devflow.teams.TeamRole;
import com.devflow.teams.TeamService;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ApprovalService {

    public enum Decision { APPROVE, REJECT }

    private final JdbcClient jdbc;
    private final TeamService teams;
    private final ProvisioningStateMachine stateMachine;
    private final AuditLog audit;

    public ApprovalService(JdbcClient jdbc, TeamService teams, ProvisioningStateMachine stateMachine, AuditLog audit) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.stateMachine = stateMachine;
        this.audit = audit;
    }

    /** Four-eyes rule: a MAINTAINER or OWNER other than the requester reviews the stored plan before it is applied. */
    @Transactional
    public UUID decide(CurrentUser user, UUID jobId, Decision decision, String comment) {
        String teamSlug = jdbc.sql("""
                        SELECT t.slug FROM provisioning_jobs j JOIN workflows w ON w.id = j.workflow_id JOIN teams t ON t.id = w.team_id
                        WHERE j.id = :id
                        """)
                .param("id", jobId).query(String.class).optional().orElseThrow(() -> ApiException.notFound("Provisioning job"));
        ProvisioningStateMachine.Job job = stateMachine.lockJob(jobId);
        try {
            teams.requireRole(user, job.teamId(), teamSlug, TeamRole.MAINTAINER);
        } catch (ApiException e) {
            throw e.status().value() == 404 ? ApiException.notFound("Provisioning job") : e;
        }
        if (!job.status().equals("AWAITING_APPROVAL")) {
            throw ApiException.conflict("Not awaiting approval", "This job is " + job.status() + ", so it cannot be reviewed");
        }
        if (job.requestedBy().equals(user.id())) {
            throw ApiException.forbidden("Four-eyes rule: someone other than the requester must review this plan");
        }
        jdbc.sql("UPDATE provisioning_jobs SET reviewed_by = :u, reviewed_at = now(), review_comment = :c WHERE id = :id")
                .param("u", user.id()).param("c", comment).param("id", jobId).update();
        if (decision == Decision.APPROVE) {
            jdbc.sql("UPDATE provisioning_jobs SET approved_by = :u, approved_at = now() WHERE id = :id").param("u", user.id()).param("id", jobId).update();
            stateMachine.startApply(job);
            audit.record(user.id(), job.teamId(), "PLAN_APPROVED", "provisioning_job", jobId, Map.of("comment", String.valueOf(comment)));
        } else {
            jdbc.sql("UPDATE provisioning_jobs SET error = :e WHERE id = :id").param("e", "Plan rejected: " + comment).param("id", jobId).update();
            stateMachine.setJob(job, "CANCELLED");
            stateMachine.setWorkflow(job, "CANCELLED", "Plan rejected by " + user.email());
            stateMachine.setEnvironment(job, "CANCELLED");
            stateMachine.unlockWorkspace(job);
            audit.record(user.id(), job.teamId(), "PLAN_REJECTED", "provisioning_job", jobId, Map.of("comment", String.valueOf(comment)));
        }
        return job.workflowId();
    }
}
