package com.devflow.messaging;

import com.devflow.common.SafeLog;
import com.devflow.deployments.DeploymentMessages;
import com.devflow.provisioning.JobMessages;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.services.sqs.SqsClient;

/** Publishes outbox rows to SQS; SKIP LOCKED lets several control-plane replicas relay in parallel without double-sending. */
@Component
@ConditionalOnProperty(name = "devflow.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private record Row(UUID id, String queue, String groupId, String payload) {
    }

    private final JdbcClient jdbc;
    private final SqsClient sqs;
    private final Queues queues;
    private final JobMessages jobMessages;
    private final DeploymentMessages deploymentMessages;
    private final JsonMapper json;

    public OutboxRelay(JdbcClient jdbc, SqsClient sqs, Queues queues, JobMessages jobMessages, DeploymentMessages deploymentMessages,
                       JsonMapper json) {
        this.jdbc = jdbc;
        this.sqs = sqs;
        this.queues = queues;
        this.jobMessages = jobMessages;
        this.deploymentMessages = deploymentMessages;
        this.json = json;
    }

    @Scheduled(fixedDelayString = "${devflow.messaging.outbox-interval:PT0.5S}")
    @Transactional
    @SuppressWarnings("unchecked")
    public void relay() {
        List<Row> rows = jdbc.sql("""
                        SELECT id, queue, group_id, payload::text AS payload FROM outbox_events
                        WHERE published_at IS NULL ORDER BY created_at LIMIT 20 FOR UPDATE SKIP LOCKED
                        """)
                .query((rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getString("queue"), rs.getString("group_id"), rs.getString("payload")))
                .list();
        for (Row row : rows) {
            try {
                Map<String, Object> payload = json.readValue(row.payload(), Map.class);
                boolean deployment = row.queue().equals(Outbox.DEPLOYMENT_JOBS);
                Map<String, Object> message = deployment ? deploymentMessages.build(row.id(), payload) : jobMessages.build(row.id(), payload);
                String queue = queues.url(deployment ? queues.deploymentJobs : queues.jobs);
                sqs.sendMessage(r -> r.queueUrl(queue).messageGroupId(row.groupId())
                        .messageDeduplicationId(row.id().toString()).messageBody(json.writeValueAsString(message)));
                jdbc.sql("UPDATE outbox_events SET published_at = now(), attempts = attempts + 1 WHERE id = :id").param("id", row.id()).update();
            } catch (RuntimeException e) {
                log.warn("Outbox message {} not published yet: {}", row.id(), SafeLog.describe(e));
                jdbc.sql("UPDATE outbox_events SET attempts = attempts + 1, last_error = :e WHERE id = :id")
                        .param("e", String.valueOf(e.getMessage())).param("id", row.id()).update();
            }
        }
    }
}
