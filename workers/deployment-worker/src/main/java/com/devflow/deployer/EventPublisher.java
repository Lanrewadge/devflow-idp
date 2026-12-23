package com.devflow.deployer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

@Component
public class EventPublisher {

    private final SqsClient sqs;
    private final DeployerProperties props;
    private final JsonMapper json;
    private final Map<String, String> urls = new ConcurrentHashMap<>();

    public EventPublisher(SqsClient sqs, DeployerProperties props, JsonMapper json) {
        this.sqs = sqs;
        this.props = props;
        this.json = json;
    }

    // Grouped by release or drift check so the control plane sees each one's events in order
    public void publish(DeploymentEvent event) {
        String url = urls.computeIfAbsent(props.eventsQueue(), name -> sqs.getQueueUrl(r -> r.queueName(name)).queueUrl());
        sqs.sendMessage(r -> r.queueUrl(url).messageGroupId(event.groupId()).messageDeduplicationId(event.eventId())
                .messageBody(json.writeValueAsString(event)));
    }
}
