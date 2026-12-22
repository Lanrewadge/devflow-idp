package com.devflow.messaging;

import com.devflow.provisioning.ProvisioningStateMachine;
import com.devflow.provisioning.WorkerEvent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

/** Terraform worker events. */
@Component
@ConditionalOnProperty(name = "devflow.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class WorkerEventConsumer extends EventConsumer {

    private final ProvisioningStateMachine stateMachine;
    private final JsonMapper json;

    public WorkerEventConsumer(SqsClient sqs, Queues queues, ProvisioningStateMachine stateMachine, JsonMapper json) {
        super(sqs, queues, queues.events);
        this.stateMachine = stateMachine;
        this.json = json;
    }

    @Override
    protected void apply(String body) {
        stateMachine.handle(json.readValue(body, WorkerEvent.class));
    }
}
