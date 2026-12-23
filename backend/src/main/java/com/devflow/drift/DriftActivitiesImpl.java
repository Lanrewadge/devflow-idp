package com.devflow.drift;

import com.devflow.audit.AuditLog;
import com.devflow.common.SafeLog;
import com.devflow.deployments.DeploymentMessages;
import com.devflow.messaging.JobDispatcher;
import com.devflow.messaging.Queues;
import com.devflow.orchestration.DriftActivities;
import com.devflow.provisioning.JobMessages;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Drift checks, the scheduled sweep and the end of a reconcile; every write is guarded by the current status, so retries change nothing. */
@Component
public class DriftActivitiesImpl implements DriftActivities {

    private static final Logger log = LoggerFactory.getLogger(DriftActivitiesImpl.class);

    private record Check(UUID id, String status, UUID workflowId, UUID environmentId, UUID teamId) {
    }

    private record Candidate(UUID environmentId, UUID teamId, UUID projectId) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final JobMessages jobMessages;
    private final DeploymentMessages deploymentMessages;
    private final JobDispatcher dispatcher;
    private final Queues queues;
    private final DriftChecks checks;
    private final AuditLog audit;
    private final JsonMapper json;

    public DriftActivitiesImpl(JdbcClient jdbc, TransactionTemplate tx, JobMessages jobMessages, DeploymentMessages deploymentMessages,
                               JobDispatcher dispatcher, Queues queues, DriftChecks checks, AuditLog audit, JsonMapper json) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.jobMessages = jobMessages;
        this.deploymentMessages = deploymentMessages;
        this.dispatcher = dispatcher;
        this.queues = queues;
        this.checks = checks;
        this.audit = audit;
        this.json = json;
    }

    @Override
    public boolean dispatch(UUID checkId) {
        jdbc.sql("""
                        UPDATE workflows SET status = 'RUNNING', updated_at = now()
                        WHERE id = (SELECT workflow_id FROM drift_checks WHERE id = :id) AND status = 'PENDING'
                        """)
                .param("id", checkId).update();
        JobMessages.Message terraform = jobMessages.forDriftCheck(checkId);
        dispatcher.send(queues.jobs, terraform.groupId(), checkId + ":DRIFT_CHECK", terraform.body());
        Optional<DeploymentMessages.Message> cluster = deploymentMessages.forDriftCheck(checkId);
        cluster.ifPresent(m -> dispatcher.send(queues.deploymentJobs, m.groupId(), checkId + ":DRIFT_CHECK", m.body()));
        return cluster.isPresent();
    }

    @Override
    public void record(UUID checkId, List<Map<String, Object>> terraform, List<Map<String, Object>> kubernetes, String error) {
        tx.executeWithoutResult(s -> {
            Check check = lock(checkId);
            if (!check.status().equals("RUNNING")) {
                return;
            }
            String environmentStatus = jdbc.sql("SELECT status FROM environments WHERE id = :id FOR UPDATE")
                    .param("id", check.environmentId()).query(String.class).single();
            if (error != null) {
                jdbc.sql("UPDATE drift_checks SET status = 'FAILED', error = :e, finished_at = now() WHERE id = :id")
                        .param("e", error).param("id", checkId).update();
                setWorkflow(check.workflowId(), "FAILED", error);
                audit.record(null, check.teamId(), "DRIFT_CHECK_FAILED", "environment", check.environmentId(), Map.of("error", error));
                return;
            }
            boolean drifted = !terraform.isEmpty() || !kubernetes.isEmpty();
            jdbc.sql("""
                            UPDATE drift_checks SET status = :s, terraform_findings = CAST(:t AS jsonb), kubernetes_findings = CAST(:k AS jsonb),
                                   finished_at = now()
                            WHERE id = :id
                            """)
                    .param("s", drifted ? "DRIFTED" : "CLEAN").param("t", json.writeValueAsString(terraform))
                    .param("k", json.writeValueAsString(kubernetes)).param("id", checkId).update();
            List<String> addresses = terraform.stream().map(f -> f.get("address")).filter(Objects::nonNull).map(String::valueOf).toList();
            jdbc.sql("""
                            UPDATE infrastructure_resources
                            SET status = CASE WHEN terraform_address = ANY (CAST(:a AS text[])) THEN 'DRIFTED' ELSE 'ACTIVE' END, updated_at = now()
                            WHERE environment_id = :e AND status <> 'DESTROYED'
                            """)
                    .param("a", addresses.toArray(String[]::new)).param("e", check.environmentId()).update();
            setWorkflow(check.workflowId(), "SUCCEEDED", null);
            // Only a settled environment changes; one that started provisioning meanwhile keeps its status
            if (environmentStatus.equals("READY") || environmentStatus.equals("DRIFTED")) {
                jdbc.sql("UPDATE environments SET status = :s, updated_at = now() WHERE id = :id")
                        .param("s", drifted ? "DRIFTED" : "READY").param("id", check.environmentId()).update();
            }
            if (drifted) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("checkId", checkId.toString());
                details.put("terraform", terraform.size());
                details.put("kubernetes", kubernetes.size());
                details.put("addresses", addresses);
                audit.record(null, check.teamId(), "DRIFT_DETECTED", "environment", check.environmentId(), details);
            } else if (environmentStatus.equals("DRIFTED")) {
                audit.record(null, check.teamId(), "DRIFT_RESOLVED", "environment", check.environmentId(), Map.of("checkId", checkId.toString()));
            }
        });
    }

    @Override
    public int scheduleSweep(String sweepId) {
        List<Candidate> candidates = jdbc.sql("""
                        SELECT e.id, p.team_id, e.project_id FROM environments e JOIN projects p ON p.id = e.project_id
                        WHERE e.status IN ('READY', 'DRIFTED') ORDER BY e.id
                        """)
                .query((rs, n) -> new Candidate(rs.getObject("id", UUID.class), rs.getObject("team_id", UUID.class), rs.getObject("project_id", UUID.class)))
                .list();
        int queued = 0;
        for (Candidate candidate : candidates) {
            String key = "sweep:" + sweepId + ":" + candidate.environmentId();
            try {
                Boolean created = tx.execute(s -> {
                    if (jdbc.sql("SELECT 1 FROM workflows WHERE requested_by IS NULL AND idempotency_key = :k").param("k", key)
                            .query(Integer.class).optional().isPresent()) {
                        return false;
                    }
                    String status = jdbc.sql("SELECT status FROM environments WHERE id = :id FOR UPDATE")
                            .param("id", candidate.environmentId()).query(String.class).single();
                    if (checks.blocker(candidate.environmentId(), status).isPresent()) {
                        return false;
                    }
                    checks.create(candidate.environmentId(), candidate.teamId(), candidate.projectId(), null, key, "drift-sweep");
                    return true;
                });
                if (Boolean.TRUE.equals(created)) {
                    queued++;
                }
            } catch (DuplicateKeyException e) {
                // Another replica queued this environment first
                log.info("Drift check for environment {} already queued: {}", candidate.environmentId(), SafeLog.describe(e));
            }
        }
        log.info("Drift sweep {} queued {} of {} environments", sweepId, queued, candidates.size());
        return queued;
    }

    @Override
    public UUID restoreDeployment(UUID workflowId) {
        return tx.execute(s -> {
            Optional<UUID> existing = jdbc.sql("SELECT id FROM deployment_history WHERE workflow_id = :w").param("w", workflowId)
                    .query(UUID.class).optional();
            if (existing.isPresent()) {
                return existing.get();
            }
            record Reconcile(UUID environmentId, UUID teamId, UUID requestedBy) {
            }
            Reconcile reconcile = jdbc.sql("SELECT environment_id, team_id, requested_by FROM workflows WHERE id = :id")
                    .param("id", workflowId)
                    .query((rs, n) -> new Reconcile(rs.getObject("environment_id", UUID.class), rs.getObject("team_id", UUID.class),
                            rs.getObject("requested_by", UUID.class)))
                    .single();
            boolean clusterDrifted = jdbc.sql("""
                            SELECT jsonb_array_length(kubernetes_findings) > 0 FROM drift_checks
                            WHERE environment_id = :e AND status IN ('CLEAN', 'DRIFTED') ORDER BY finished_at DESC LIMIT 1
                            """)
                    .param("e", reconcile.environmentId()).query(Boolean.class).optional().orElse(false);
            if (!clusterDrifted) {
                return null;
            }
            record Release(UUID id, String version, String image, String strategy, UUID workloadId) {
            }
            Optional<Release> last = jdbc.sql("""
                            SELECT id, version, image, strategy, workload_id FROM deployment_history
                            WHERE environment_id = :e AND status = 'SUCCEEDED' ORDER BY finished_at DESC LIMIT 1
                            """)
                    .param("e", reconcile.environmentId())
                    .query((rs, n) -> new Release(rs.getObject("id", UUID.class), rs.getString("version"), rs.getString("image"),
                            rs.getString("strategy"), rs.getObject("workload_id", UUID.class)))
                    .optional();
            if (last.isEmpty()) {
                return null;
            }
            Release release = last.get();
            UUID deploymentId = jdbc.sql("""
                            INSERT INTO deployment_history (environment_id, workflow_id, version, image, strategy, status, deployed_by, workload_id, message)
                            VALUES (:e, :w, :v, :image, :s, 'PENDING', :by, :workload, 'Restoring the last release after drift') RETURNING id
                            """)
                    .param("e", reconcile.environmentId()).param("w", workflowId).param("v", release.version())
                    .param("image", release.image()).param("s", release.strategy()).param("by", reconcile.requestedBy())
                    .param("workload", release.workloadId())
                    .query(UUID.class).single();
            audit.record(null, reconcile.teamId(), "DRIFT_RELEASE_RESTORING", "deployment", deploymentId,
                    Map.of("image", release.image(), "restores", release.id().toString(), "workflowId", workflowId.toString()));
            return deploymentId;
        });
    }

    @Override
    public void reconciled(UUID workflowId, boolean succeeded, String error) {
        tx.executeWithoutResult(s -> {
            record Reconcile(String status, UUID environmentId, UUID teamId) {
            }
            Reconcile reconcile = jdbc.sql("SELECT status, environment_id, team_id FROM workflows WHERE id = :id FOR UPDATE")
                    .param("id", workflowId)
                    .query((rs, n) -> new Reconcile(rs.getString("status"), rs.getObject("environment_id", UUID.class), rs.getObject("team_id", UUID.class)))
                    .single();
            if (reconcile.status().equals("SUCCEEDED") || reconcile.status().equals("FAILED") || reconcile.status().equals("CANCELLED")) {
                return;
            }
            setWorkflow(workflowId, succeeded ? "SUCCEEDED" : "FAILED", error);
            jdbc.sql("UPDATE environments SET status = :s, updated_at = now() WHERE id = :id")
                    .param("s", succeeded ? "READY" : "DRIFTED").param("id", reconcile.environmentId()).update();
            if (succeeded) {
                jdbc.sql("UPDATE infrastructure_resources SET status = 'ACTIVE', updated_at = now() WHERE environment_id = :e AND status = 'DRIFTED'")
                        .param("e", reconcile.environmentId()).update();
                audit.record(null, reconcile.teamId(), "ENVIRONMENT_RECONCILED", "environment", reconcile.environmentId(),
                        Map.of("workflowId", workflowId.toString()));
            } else {
                audit.record(null, reconcile.teamId(), "RECONCILE_FAILED", "environment", reconcile.environmentId(),
                        Map.of("workflowId", workflowId.toString(), "error", String.valueOf(error)));
            }
        });
    }

    private Check lock(UUID checkId) {
        return jdbc.sql("""
                        SELECT d.id, d.status, d.workflow_id, d.environment_id, w.team_id
                        FROM drift_checks d JOIN workflows w ON w.id = d.workflow_id
                        WHERE d.id = :id FOR UPDATE OF d
                        """)
                .param("id", checkId)
                .query((rs, n) -> new Check(rs.getObject("id", UUID.class), rs.getString("status"), rs.getObject("workflow_id", UUID.class),
                        rs.getObject("environment_id", UUID.class), rs.getObject("team_id", UUID.class)))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Unknown drift check " + checkId));
    }

    private void setWorkflow(UUID workflowId, String status, String error) {
        jdbc.sql("UPDATE workflows SET status = :s, last_error = COALESCE(:e, last_error), updated_at = now() WHERE id = :id")
                .param("s", status).param("e", error).param("id", workflowId).update();
    }
}
