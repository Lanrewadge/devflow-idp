package com.devflow.drift;

import com.devflow.messaging.Outbox;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Creates drift checks for the API and the scheduled sweep; call inside a transaction that holds the environment row lock. */
@Component
public class DriftChecks {

    public record Created(UUID workflowId, UUID checkId) {
    }

    private final JdbcClient jdbc;
    private final Outbox outbox;

    public DriftChecks(JdbcClient jdbc, Outbox outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    /** Why a check cannot start now: it only runs on a settled environment, never beside another workflow that changes it. */
    public Optional<String> blocker(UUID environmentId, String environmentStatus) {
        if (!environmentStatus.equals("READY") && !environmentStatus.equals("DRIFTED")) {
            return Optional.of("The environment is " + environmentStatus + "; drift checks need a READY or DRIFTED environment");
        }
        return jdbc.sql("""
                        SELECT type FROM workflows
                        WHERE environment_id = :e AND status IN ('PENDING', 'RUNNING', 'AWAITING_APPROVAL')
                        ORDER BY created_at LIMIT 1
                        """)
                .param("e", environmentId).query(String.class).optional()
                .map(type -> "A " + type + " workflow is still running in this environment");
    }

    /** requestedBy is null for the scheduled sweep, whose idempotency key is then unique on its own. */
    public Created create(UUID environmentId, UUID teamId, UUID projectId, UUID requestedBy, String idempotencyKey, String requestHash) {
        UUID workflowId = jdbc.sql("""
                        INSERT INTO workflows (type, status, team_id, project_id, environment_id, requested_by, idempotency_key, request_hash)
                        VALUES ('DRIFT_CHECK', 'PENDING', :team, :p, :e, :by, :key, :hash) RETURNING id
                        """)
                .param("team", teamId).param("p", projectId).param("e", environmentId).param("by", requestedBy)
                .param("key", idempotencyKey).param("hash", requestHash)
                .query(UUID.class).single();
        UUID checkId = jdbc.sql("INSERT INTO drift_checks (environment_id, workflow_id, status) VALUES (:e, :w, 'RUNNING') RETURNING id")
                .param("e", environmentId).param("w", workflowId).query(UUID.class).single();
        outbox.startWorkflow(workflowId);
        return new Created(workflowId, checkId);
    }
}
