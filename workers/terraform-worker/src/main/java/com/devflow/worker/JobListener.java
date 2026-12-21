package com.devflow.worker;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import tools.jackson.databind.json.JsonMapper;

/** Pulls one job at a time; the message stays invisible while Terraform runs and is only deleted once the outcome is reported. */
@Component
@ConditionalOnProperty(name = "devflow.worker.listener-enabled", havingValue = "true", matchIfMissing = true)
public class JobListener implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(JobListener.class);
    private static final int VISIBILITY_SECONDS = 120;

    private final SqsClient sqs;
    private final JobProcessor processor;
    private final EventPublisher events;
    private final WorkerProperties props;
    private final JsonMapper json;
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    private volatile boolean running;
    private Thread thread;

    public JobListener(SqsClient sqs, JobProcessor processor, EventPublisher events, WorkerProperties props, JsonMapper json) {
        this.sqs = sqs;
        this.processor = processor;
        this.events = events;
        this.props = props;
        this.json = json;
    }

    @Override
    public void start() {
        running = true;
        thread = Thread.ofVirtual().name("terraform-job-listener").start(this::loop);
    }

    @Override
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
        heartbeats.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        while (running) {
            try {
                String url = sqs.getQueueUrl(r -> r.queueName(props.jobsQueue())).queueUrl();
                for (Message message : sqs.receiveMessage(r -> r.queueUrl(url).maxNumberOfMessages(1).waitTimeSeconds(10)
                        .visibilityTimeout(VISIBILITY_SECONDS).messageSystemAttributeNames(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT)).messages()) {
                    handle(url, message);
                }
            } catch (RuntimeException e) {
                if (running) {
                    log.warn("Polling jobs failed: {}", e.getMessage());
                    pause(Duration.ofSeconds(2));
                }
            }
        }
    }

    void handle(String url, Message message) {
        int attempt = Integer.parseInt(message.attributes().getOrDefault(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT, "1"));
        JobMessage job = json.readValue(message.body(), JobMessage.class);
        // Keeps the message hidden while a long apply runs, so no other worker picks it up
        ScheduledFuture<?> heartbeat = heartbeats.scheduleAtFixedRate(() -> sqs.changeMessageVisibility(r -> r.queueUrl(url)
                .receiptHandle(message.receiptHandle()).visibilityTimeout(VISIBILITY_SECONDS)), 60, 60, TimeUnit.SECONDS);
        try {
            log.info("Job {} {} for {} (attempt {})", job.jobId(), job.action(), job.workspace(), attempt);
            processor.process(job, attempt);
            sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()));
        } catch (RuntimeException e) {
            String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (attempt < props.maxAttempts()) {
                long backoff = props.retryBackoff().toSeconds() << (attempt - 1);
                log.warn("Job {} attempt {} failed, retrying in {}s: {}", job.jobId(), attempt, backoff, error);
                events.publish(WorkerEvent.of(job.jobId(), "ATTEMPT_FAILED", attempt).withError(error));
                sqs.changeMessageVisibility(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()).visibilityTimeout((int) Math.min(backoff, 43_200)));
            } else {
                log.error("Job {} failed after {} attempts: {}", job.jobId(), attempt, error);
                events.publish(WorkerEvent.of(job.jobId(), "FAILED", attempt).withError(error));
                sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()));
            }
        } finally {
            heartbeat.cancel(false);
        }
    }

    private void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
