package com.devflow.messaging;

import com.devflow.provisioning.ProvisioningStateMachine;
import com.devflow.provisioning.WorkerEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import tools.jackson.databind.json.JsonMapper;

/** Long-polls worker events; a message is deleted only after its transaction commits, so failures are retried and end in the DLQ. */
@Component
@ConditionalOnProperty(name = "devflow.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class WorkerEventConsumer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkerEventConsumer.class);

    private final SqsClient sqs;
    private final Queues queues;
    private final ProvisioningStateMachine stateMachine;
    private final JsonMapper json;
    private volatile boolean running;
    private Thread thread;

    public WorkerEventConsumer(SqsClient sqs, Queues queues, ProvisioningStateMachine stateMachine, JsonMapper json) {
        this.sqs = sqs;
        this.queues = queues;
        this.stateMachine = stateMachine;
        this.json = json;
    }

    @Override
    public void start() {
        running = true;
        thread = Thread.ofVirtual().name("worker-event-consumer").start(this::loop);
    }

    @Override
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        while (running) {
            try {
                String url = queues.url(queues.events);
                for (Message message : sqs.receiveMessage(r -> r.queueUrl(url).maxNumberOfMessages(10).waitTimeSeconds(5)).messages()) {
                    try {
                        stateMachine.handle(json.readValue(message.body(), WorkerEvent.class));
                        sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()));
                    } catch (RuntimeException e) {
                        log.warn("Worker event {} not applied, it will be redelivered: {}", message.messageId(), e.getMessage());
                    }
                }
            } catch (RuntimeException e) {
                if (running) {
                    log.warn("Polling worker events failed: {}", e.getMessage());
                    sleepQuietly();
                }
            }
        }
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(2_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
