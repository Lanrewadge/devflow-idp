package com.devflow.messaging;

import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Transactional outbox: a workflow start is stored in the same transaction as the request that caused it, then relayed to Temporal. */
@Component
public class Outbox {

    public static final String WORKFLOW_STARTS = "workflow-starts";

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public Outbox(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void startWorkflow(UUID workflowId) {
        jdbc.sql("INSERT INTO outbox_events (queue, group_id, payload) VALUES (:q, :g, CAST(:p AS jsonb))")
                .param("q", WORKFLOW_STARTS).param("g", workflowId.toString())
                .param("p", json.writeValueAsString(Map.of("workflowId", workflowId.toString())))
                .update();
    }
}
