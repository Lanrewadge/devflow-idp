package com.devflow.messaging;

import com.devflow.common.SafeLog;
import com.devflow.orchestration.WorkflowStarter;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Starts the Temporal workflow of each outbox row; SKIP LOCKED lets several replicas relay in parallel, and starts are idempotent. */
@Component
@ConditionalOnProperty(name = "devflow.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private record Row(UUID id, UUID workflowId) {
    }

    private final JdbcClient jdbc;
    private final WorkflowStarter starter;

    public OutboxRelay(JdbcClient jdbc, WorkflowStarter starter) {
        this.jdbc = jdbc;
        this.starter = starter;
    }

    @Scheduled(fixedDelayString = "${devflow.messaging.outbox-interval:PT0.5S}")
    @Transactional
    public void relay() {
        List<Row> rows = jdbc.sql("""
                        SELECT id, (payload->>'workflowId')::uuid AS workflow_id FROM outbox_events
                        WHERE published_at IS NULL AND queue = 'workflow-starts' ORDER BY created_at LIMIT 20 FOR UPDATE SKIP LOCKED
                        """)
                .query((rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getObject("workflow_id", UUID.class)))
                .list();
        for (Row row : rows) {
            try {
                starter.start(row.workflowId());
                jdbc.sql("UPDATE outbox_events SET published_at = now(), attempts = attempts + 1 WHERE id = :id").param("id", row.id()).update();
            } catch (RuntimeException e) {
                log.warn("Workflow {} not started yet: {}", row.workflowId(), SafeLog.describe(e));
                jdbc.sql("UPDATE outbox_events SET attempts = attempts + 1, last_error = :e WHERE id = :id")
                        .param("e", String.valueOf(e.getMessage())).param("id", row.id()).update();
            }
        }
    }
}
