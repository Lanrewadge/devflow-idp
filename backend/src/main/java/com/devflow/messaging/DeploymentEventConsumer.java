package com.devflow.messaging;

import com.devflow.deployments.DeploymentEvent;
import com.devflow.deployments.DeploymentStateMachine;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

/** Deployment worker events. */
@Component
@ConditionalOnProperty(name = "devflow.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class DeploymentEventConsumer extends EventConsumer {

    private final DeploymentStateMachine stateMachine;
    private final JsonMapper json;

    public DeploymentEventConsumer(SqsClient sqs, Queues queues, DeploymentStateMachine stateMachine, JsonMapper json) {
        super(sqs, queues, queues.deploymentEvents);
        this.stateMachine = stateMachine;
        this.json = json;
    }

    @Override
    protected void apply(String body) {
        stateMachine.handle(json.readValue(body, DeploymentEvent.class));
    }
}
