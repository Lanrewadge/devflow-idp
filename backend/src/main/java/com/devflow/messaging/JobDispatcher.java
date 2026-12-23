package com.devflow.messaging;

import java.util.Map;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

/** Sends a job to a worker queue; the deduplication id makes a retried Temporal activity send the message once. */
@Component
public class JobDispatcher {

    private final SqsClient sqs;
    private final Queues queues;
    private final JsonMapper json;

    public JobDispatcher(SqsClient sqs, Queues queues, JsonMapper json) {
        this.sqs = sqs;
        this.queues = queues;
        this.json = json;
    }

    public void send(String queue, String groupId, String deduplicationId, Map<String, Object> body) {
        String url = queues.url(queue);
        sqs.sendMessage(r -> r.queueUrl(url).messageGroupId(groupId).messageDeduplicationId(deduplicationId)
                .messageBody(json.writeValueAsString(body)));
    }
}
