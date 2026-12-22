package com.devflow.messaging;

import com.devflow.common.SafeLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

/** Long-polls one events queue; a message is deleted only after its transaction commits, so failures are retried and end in the DLQ. */
public abstract class EventConsumer implements SmartLifecycle {

    private final Logger log = LoggerFactory.getLogger(getClass());
    private final SqsClient sqs;
    private final Queues queues;
    private final String queue;
    private volatile boolean running;
    private volatile Thread thread;

    protected EventConsumer(SqsClient sqs, Queues queues, String queue) {
        this.sqs = sqs;
        this.queues = queues;
        this.queue = queue;
    }

    protected abstract void apply(String body);

    @Override
    public void start() {
        Thread poller = Thread.ofVirtual().name(getClass().getSimpleName()).unstarted(this::loop);
        thread = poller;
        running = true;
        poller.start();
    }

    @Override
    public void stop() {
        // No interrupt: an aborted receive can strand delivered messages until the visibility timeout ends
        running = false;
        thread = null;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        while (current()) {
            try {
                String url = queues.url(queue);
                for (Message message : sqs.receiveMessage(r -> r.queueUrl(url).maxNumberOfMessages(10).waitTimeSeconds(5)).messages()) {
                    try {
                        apply(message.body());
                        sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()));
                    } catch (RuntimeException e) {
                        log.warn("Event {} from {} not applied, it will be redelivered: {}", message.messageId(), queue, SafeLog.describe(e));
                    }
                }
            } catch (RuntimeException e) {
                if (current()) {
                    log.warn("Polling {} failed: {}", queue, SafeLog.describe(e));
                    sleepQuietly();
                }
            }
        }
    }

    private boolean current() {
        return running && thread == Thread.currentThread();
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(2_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
