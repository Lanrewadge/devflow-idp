package com.devflow.workflows;

import com.devflow.common.ApiException;
import com.devflow.identity.CurrentUser;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Idempotency-Key handling shared by every asynchronous command; call inside the command's transaction. */
@Component
public class IdempotentRequests {

    private final JdbcClient jdbc;

    public IdempotentRequests(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Locks (user, key) until the transaction ends and returns the workflow an earlier identical request created. */
    public Optional<UUID> begin(CurrentUser user, String key, String requestHash) {
        if (key == null || key.isBlank() || key.length() > 255) {
            throw ApiException.badRequest("Idempotency-Key header must be 1-255 characters");
        }
        // Serialises retries of the same key, so parallel duplicates replay instead of racing
        jdbc.sql("SELECT true FROM pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", user.id() + ":" + key).query(Boolean.class).single();
        record Seen(UUID workflowId, String requestHash) {
        }
        Optional<Seen> seen = jdbc.sql("SELECT id, request_hash FROM workflows WHERE requested_by = :u AND idempotency_key = :k")
                .param("u", user.id()).param("k", key)
                .query((rs, n) -> new Seen(rs.getObject("id", UUID.class), rs.getString("request_hash")))
                .optional();
        if (seen.isPresent() && !seen.get().requestHash().equals(requestHash)) {
            throw ApiException.conflict("Idempotency key reused", "This Idempotency-Key was already used for a different request");
        }
        return seen.map(Seen::workflowId);
    }
}
