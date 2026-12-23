package com.devflow.messaging;

import com.devflow.orchestration.WorkflowSignals;
import com.devflow.provisioning.WorkerEvent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

/** Terraform worker events, signalled to the workflow that waits for them. */
@Component
@ConditionalOnProperty(name = "devflow.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class WorkerEventConsumer extends EventConsumer {

    private final WorkflowSignals signals;
    private final JsonMapper json;

    public WorkerEventConsumer(SqsClient sqs, Queues queues, WorkflowSignals signals, JsonMapper json) {
        super(sqs, queues, queues.events);
        this.signals = signals;
        this.json = json;
    }

    @Override
    protected void apply(String body) {
        signals.workerEvent(json.readValue(body, WorkerEvent.class));
    }
}
