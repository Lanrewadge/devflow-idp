package com.devflow.deployments;

import com.devflow.audit.AuditLog;
import com.devflow.messaging.JobDispatcher;
import com.devflow.messaging.Queues;
import com.devflow.orchestration.DeploymentActivities;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Writes the deployment read model; only an active (PENDING or IN_PROGRESS) release moves, so a retried activity changes nothing. */
@Component
public class DeploymentActivitiesImpl implements DeploymentActivities {

    record Release(UUID id, String status, UUID workflowId, UUID environmentId, UUID teamId, String image, String strategy) {

        boolean active() {
            return status.equals("PENDING") || status.equals("IN_PROGRESS");
        }
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final DeploymentMessages messages;
    private final JobDispatcher dispatcher;
    private final Queues queues;
    private final AuditLog audit;

    public DeploymentActivitiesImpl(JdbcClient jdbc, TransactionTemplate tx, DeploymentMessages messages, JobDispatcher dispatcher,
                                    Queues queues, AuditLog audit) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.messages = messages;
        this.dispatcher = dispatcher;
        this.queues = queues;
        this.audit = audit;
    }

    @Override
    public void dispatch(UUID deploymentId) {
        DeploymentMessages.Message message = messages.forDeployment(deploymentId);
        dispatcher.send(queues.deploymentJobs, message.groupId(), deploymentId + ":DEPLOY", message.body());
    }

    @Override
    public void progress(UUID deploymentId, DeploymentEvent event) {
        tx.executeWithoutResult(s -> {
            Release release = lock(deploymentId);
            if (!release.active()) {
                return;
            }
            switch (event.type()) {
                case COMMITTED -> {
                    jdbc.sql("UPDATE deployment_history SET git_commit = :c WHERE id = :id").param("c", event.gitCommit()).param("id", release.id()).update();
                    markInProgress(release, event.message());
                }
                case ATTEMPT_FAILED -> {
                    jdbc.sql("UPDATE deployment_history SET attempts = GREATEST(attempts, :a), message = :m, updated_at = now() WHERE id = :id")
                            .param("a", event.attempt()).param("m", "Attempt " + event.attempt() + " failed, retrying: " + event.error())
                            .param("id", release.id()).update();
                    jdbc.sql("UPDATE workflows SET attempts = GREATEST(attempts, :a), last_error = :e, updated_at = now() WHERE id = :id")
                            .param("a", event.attempt()).param("e", event.error()).param("id", release.workflowId()).update();
                }
                default -> markInProgress(release, event.message());
            }
        });
    }

    @Override
    public void finished(UUID deploymentId, DeploymentEvent event, boolean reconcile) {
        tx.executeWithoutResult(s -> {
            Release release = lock(deploymentId);
            if (!release.active()) {
                return;
            }
            switch (event.type()) {
                case SUCCEEDED -> {
                    finish(release, "SUCCEEDED", event, null);
                    if (!reconcile) {
                        setWorkflow(release, "SUCCEEDED", null);
                    }
                    audit.record(null, release.teamId(), "DEPLOYMENT_SUCCEEDED", "deployment", release.id(),
                            details(release, "commit", event.gitCommit()));
                }
                case ROLLED_BACK -> {
                    finish(release, "ROLLED_BACK", event, event.error());
                    if (!reconcile) {
                        setWorkflow(release, "FAILED", "Rolled back: " + event.error());
                    }
                    Map<String, Object> details = details(release, "reason", event.error());
                    details.put("revertCommit", String.valueOf(event.revertCommit()));
                    audit.record(null, release.teamId(), "DEPLOYMENT_ROLLED_BACK", "deployment", release.id(), details);
                }
                default -> {
                    finish(release, "FAILED", event, event.error());
                    if (!reconcile) {
                        setWorkflow(release, "FAILED", event.error());
                    }
                    audit.record(null, release.teamId(), "DEPLOYMENT_FAILED", "deployment", release.id(),
                            details(release, "error", event.error()));
                }
            }
        });
    }

    @Override
    public void timedOut(UUID deploymentId, String reason, boolean reconcile) {
        tx.executeWithoutResult(s -> {
            Release release = lock(deploymentId);
            if (!release.active()) {
                return;
            }
            jdbc.sql("""
                            UPDATE deployment_history SET status = 'FAILED', failure_reason = :r, finished_at = now(), updated_at = now()
                            WHERE id = :id
                            """)
                    .param("r", reason).param("id", release.id()).update();
            if (!reconcile) {
                setWorkflow(release, "FAILED", reason);
            }
            audit.record(null, release.teamId(), "DEPLOYMENT_FAILED", "deployment", release.id(), details(release, "error", reason));
        });
    }

    private Release lock(UUID deploymentId) {
        return jdbc.sql("""
                        SELECT d.id, d.status, d.workflow_id, d.environment_id, w.team_id, d.image, d.strategy
                        FROM deployment_history d JOIN workflows w ON w.id = d.workflow_id
                        WHERE d.id = :id FOR UPDATE OF d
                        """)
                .param("id", deploymentId)
                .query((rs, n) -> new Release(rs.getObject("id", UUID.class), rs.getString("status"), rs.getObject("workflow_id", UUID.class),
                        rs.getObject("environment_id", UUID.class), rs.getObject("team_id", UUID.class), rs.getString("image"), rs.getString("strategy")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Unknown deployment " + deploymentId));
    }

    private void markInProgress(Release release, String message) {
        jdbc.sql("UPDATE deployment_history SET status = 'IN_PROGRESS', message = COALESCE(:m, message), updated_at = now() WHERE id = :id")
                .param("m", message).param("id", release.id()).update();
        jdbc.sql("UPDATE workflows SET status = 'RUNNING', updated_at = now() WHERE id = :id AND status = 'PENDING'")
                .param("id", release.workflowId()).update();
    }

    private void finish(Release release, String status, DeploymentEvent event, String reason) {
        jdbc.sql("""
                        UPDATE deployment_history SET status = :s, message = COALESCE(:m, message), failure_reason = :r,
                               git_commit = COALESCE(:c, git_commit), revert_commit = :rc, attempts = GREATEST(attempts, :a),
                               finished_at = now(), updated_at = now()
                        WHERE id = :id
                        """)
                .param("s", status).param("m", event.message()).param("r", reason).param("c", event.gitCommit())
                .param("rc", event.revertCommit()).param("a", event.attempt()).param("id", release.id()).update();
    }

    private void setWorkflow(Release release, String status, String error) {
        jdbc.sql("UPDATE workflows SET status = :s, last_error = COALESCE(:e, last_error), updated_at = now() WHERE id = :id")
                .param("s", status).param("e", error).param("id", release.workflowId()).update();
    }

    private static Map<String, Object> details(Release release, String key, String value) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("image", release.image());
        details.put("strategy", release.strategy());
        details.put(key, String.valueOf(value));
        return details;
    }
}
