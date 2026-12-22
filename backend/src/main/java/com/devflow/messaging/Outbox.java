package com.devflow.messaging;

import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Transactional outbox: a message is stored in the same transaction as the change that caused it, then relayed to SQS. */
@Component
public class Outbox {

    public static final String PROVISIONING_JOBS = "provisioning-jobs";
    public static final String DEPLOYMENT_JOBS = "deployment-jobs";

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public Outbox(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void enqueue(String queue, String groupId, Map<String, ?> payload) {
        jdbc.sql("INSERT INTO outbox_events (queue, group_id, payload) VALUES (:q, :g, CAST(:p AS jsonb))")
                .param("q", queue).param("g", groupId).param("p", json.writeValueAsString(payload))
                .update();
    }
}
