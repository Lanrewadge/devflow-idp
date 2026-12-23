package com.devflow.deployer;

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

/** Pulls one release or drift check at a time; the message stays invisible while the Rollout is watched and is deleted once the outcome is reported. */
@Component
@ConditionalOnProperty(name = "devflow.deployer.listener-enabled", havingValue = "true", matchIfMissing = true)
public class JobListener implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(JobListener.class);
    private static final int VISIBILITY_SECONDS = 120;

    private final SqsClient sqs;
    private final DeploymentProcessor processor;
    private final DriftInspector drift;
    private final EventPublisher events;
    private final DeployerProperties props;
    private final JsonMapper json;
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    private volatile boolean running;
    private Thread thread;

    public JobListener(SqsClient sqs, DeploymentProcessor processor, DriftInspector drift, EventPublisher events, DeployerProperties props,
                       JsonMapper json) {
        this.sqs = sqs;
        this.processor = processor;
        this.drift = drift;
        this.events = events;
        this.props = props;
        this.json = json;
    }

    @Override
    public void start() {
        running = true;
        thread = Thread.ofVirtual().name("deployment-job-listener").start(this::loop);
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
                    log.warn("Polling deployments failed: {}", e.getMessage());
                    pause(Duration.ofSeconds(2));
                }
            }
        }
    }

    void handle(String url, Message message) {
        int attempt = Integer.parseInt(message.attributes().getOrDefault(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT, "1"));
        DeploymentJob job = json.readValue(message.body(), DeploymentJob.class);
        if (job.driftCheck()) {
            checkDrift(url, message, job, attempt);
            return;
        }
        // Keeps the message hidden while a slow canary runs, so no other worker picks it up
        ScheduledFuture<?> heartbeat = heartbeats.scheduleAtFixedRate(() -> sqs.changeMessageVisibility(r -> r.queueUrl(url)
                .receiptHandle(message.receiptHandle()).visibilityTimeout(VISIBILITY_SECONDS)), 60, 60, TimeUnit.SECONDS);
        try {
            log.info("Deployment {} of {} to {} (attempt {})", job.deploymentId(), job.image(), job.application(), attempt);
            processor.process(job, attempt);
            sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()));
        } catch (DeploymentFailedException e) {
            log.error("Deployment {} failed: {}", job.deploymentId(), e.getMessage());
            events.publish(DeploymentEvent.of(job.deploymentId(), "FAILED", attempt, null).withError(e.getMessage()));
            sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()));
        } catch (RuntimeException e) {
            String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (attempt < props.maxAttempts()) {
                long backoff = props.retryBackoff().toSeconds() << (attempt - 1);
                log.warn("Deployment {} attempt {} failed, retrying in {}s: {}", job.deploymentId(), attempt, backoff, error);
                events.publish(DeploymentEvent.of(job.deploymentId(), "ATTEMPT_FAILED", attempt, null).withError(error));
                sqs.changeMessageVisibility(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()).visibilityTimeout((int) Math.min(backoff, 43_200)));
            } else {
                log.error("Deployment {} failed after {} attempts: {}", job.deploymentId(), attempt, error);
                events.publish(DeploymentEvent.of(job.deploymentId(), "FAILED", attempt, null).withError(error));
                sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()));
            }
        } finally {
            heartbeat.cancel(false);
        }
    }

    private void checkDrift(String url, Message message, DeploymentJob job, int attempt) {
        try {
            var found = drift.inspect(job);
            log.info("Drift check {} of {}: {} findings", job.checkId(), job.application(), found.size());
            events.publish(DeploymentEvent.forCheck(job.checkId(), "DRIFT_CHECKED", attempt).withDrift(found));
            sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()));
        } catch (RuntimeException e) {
            String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (attempt < props.maxAttempts()) {
                log.warn("Drift check {} attempt {} failed, retrying: {}", job.checkId(), attempt, error);
                sqs.changeMessageVisibility(r -> r.queueUrl(url).receiptHandle(message.receiptHandle())
                        .visibilityTimeout((int) props.retryBackoff().toSeconds()));
            } else {
                log.error("Drift check {} failed after {} attempts: {}", job.checkId(), attempt, error);
                events.publish(DeploymentEvent.forCheck(job.checkId(), "FAILED", attempt).withError(error));
                sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(message.receiptHandle()));
            }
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
