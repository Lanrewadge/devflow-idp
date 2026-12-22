package com.devflow.deployments;

import com.devflow.audit.AuditLog;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Applies deployment worker events; only an active (PENDING or IN_PROGRESS) deployment can move, so late or repeated events change nothing. */
@Service
public class DeploymentStateMachine {

    private static final Logger log = LoggerFactory.getLogger(DeploymentStateMachine.class);

    record Release(UUID id, String status, UUID workflowId, UUID environmentId, UUID teamId, String image, String strategy) {

        boolean active() {
            return status.equals("PENDING") || status.equals("IN_PROGRESS");
        }
    }

    private final JdbcClient jdbc;
    private final AuditLog audit;

    public DeploymentStateMachine(JdbcClient jdbc, AuditLog audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional
    public void handle(DeploymentEvent event) {
        int fresh = jdbc.sql("INSERT INTO processed_events (event_id, deployment_id, type) VALUES (:e, :d, :t) ON CONFLICT DO NOTHING")
                .param("e", event.eventId()).param("d", event.deploymentId()).param("t", event.type().name()).update();
        if (fresh == 0) {
            log.info("Duplicate event {} for deployment {} ignored", event.eventId(), event.deploymentId());
            return;
        }
        Release release = lock(event.deploymentId());
        if (!release.active()) {
            log.info("Event {} ignored: deployment {} is already {}", event.type(), release.id(), release.status());
            return;
        }
        switch (event.type()) {
            case STARTED, PROGRESS -> progress(release, event.message());
            case COMMITTED -> {
                jdbc.sql("UPDATE deployment_history SET git_commit = :c WHERE id = :id").param("c", event.gitCommit()).param("id", release.id()).update();
                progress(release, event.message());
            }
            case SUCCEEDED -> {
                finish(release, "SUCCEEDED", event, null);
                setWorkflow(release, "SUCCEEDED", null);
                audit.record(null, release.teamId(), "DEPLOYMENT_SUCCEEDED", "deployment", release.id(),
                        details(release, "commit", event.gitCommit()));
            }
            case ROLLED_BACK -> {
                finish(release, "ROLLED_BACK", event, event.error());
                setWorkflow(release, "FAILED", "Rolled back: " + event.error());
                Map<String, Object> details = details(release, "reason", event.error());
                details.put("revertCommit", String.valueOf(event.revertCommit()));
                audit.record(null, release.teamId(), "DEPLOYMENT_ROLLED_BACK", "deployment", release.id(), details);
            }
            case ATTEMPT_FAILED -> {
                jdbc.sql("UPDATE deployment_history SET attempts = GREATEST(attempts, :a), message = :m, updated_at = now() WHERE id = :id")
                        .param("a", event.attempt()).param("m", "Attempt " + event.attempt() + " failed, retrying: " + event.error())
                        .param("id", release.id()).update();
                jdbc.sql("UPDATE workflows SET attempts = GREATEST(attempts, :a), last_error = :e, updated_at = now() WHERE id = :id")
                        .param("a", event.attempt()).param("e", event.error()).param("id", release.workflowId()).update();
            }
            case FAILED -> {
                finish(release, "FAILED", event, event.error());
                setWorkflow(release, "FAILED", event.error());
                audit.record(null, release.teamId(), "DEPLOYMENT_FAILED", "deployment", release.id(),
                        details(release, "error", event.error()));
            }
        }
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

    private void progress(Release release, String message) {
        jdbc.sql("UPDATE deployment_history SET status = 'IN_PROGRESS', message = COALESCE(:m, message), updated_at = now() WHERE id = :id")
                .param("m", message).param("id", release.id()).update();
        setWorkflow(release, "RUNNING", null);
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
