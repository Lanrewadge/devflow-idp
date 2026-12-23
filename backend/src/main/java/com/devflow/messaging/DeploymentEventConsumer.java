package com.devflow.messaging;

import com.devflow.deployments.DeploymentEvent;
import com.devflow.orchestration.WorkflowSignals;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

/** Deployment worker events, signalled to the workflow that waits for them. */
@Component
@ConditionalOnProperty(name = "devflow.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class DeploymentEventConsumer extends EventConsumer {

    private final WorkflowSignals signals;
    private final JsonMapper json;

    public DeploymentEventConsumer(SqsClient sqs, Queues queues, WorkflowSignals signals, JsonMapper json) {
        super(sqs, queues, queues.deploymentEvents);
        this.signals = signals;
        this.json = json;
    }

    @Override
    protected void apply(String body) {
        signals.deploymentEvent(json.readValue(body, DeploymentEvent.class));
    }
}
