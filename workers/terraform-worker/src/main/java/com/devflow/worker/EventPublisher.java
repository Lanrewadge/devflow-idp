package com.devflow.worker;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

@Component
public class EventPublisher {

    private final SqsClient sqs;
    private final WorkerProperties props;
    private final JsonMapper json;
    private final Map<String, String> urls = new ConcurrentHashMap<>();

    public EventPublisher(SqsClient sqs, WorkerProperties props, JsonMapper json) {
        this.sqs = sqs;
        this.props = props;
        this.json = json;
    }

    // Grouped by job so the control plane sees each job's events in order
    public void publish(WorkerEvent event) {
        String url = urls.computeIfAbsent(props.eventsQueue(), name -> sqs.getQueueUrl(r -> r.queueName(name)).queueUrl());
        sqs.sendMessage(r -> r.queueUrl(url).messageGroupId(event.jobId()).messageDeduplicationId(event.eventId())
                .messageBody(json.writeValueAsString(event)));
    }
}
