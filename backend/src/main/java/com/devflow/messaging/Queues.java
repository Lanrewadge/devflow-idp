package com.devflow.messaging;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.CreateQueueRequest;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

/** Resolves queue URLs by name; queues are created by Terraform, or here when create-queues is on (tests only). */
@Component
public class Queues {

    private final SqsClient sqs;
    private final boolean createQueues;
    private final Map<String, String> urls = new ConcurrentHashMap<>();
    public final String jobs;
    public final String events;
    public final String deploymentJobs;
    public final String deploymentEvents;

    public Queues(SqsClient sqs,
                  @Value("${devflow.messaging.jobs-queue}") String jobs,
                  @Value("${devflow.messaging.events-queue}") String events,
                  @Value("${devflow.messaging.deployment-jobs-queue}") String deploymentJobs,
                  @Value("${devflow.messaging.deployment-events-queue}") String deploymentEvents,
                  @Value("${devflow.messaging.create-queues:false}") boolean createQueues) {
        this.sqs = sqs;
        this.jobs = jobs;
        this.events = events;
        this.deploymentJobs = deploymentJobs;
        this.deploymentEvents = deploymentEvents;
        this.createQueues = createQueues;
    }

    public String url(String name) {
        return urls.computeIfAbsent(name, this::resolve);
    }

    private String resolve(String name) {
        if (createQueues) {
            return sqs.createQueue(CreateQueueRequest.builder().queueName(name)
                    .attributes(Map.of(QueueAttributeName.FIFO_QUEUE, "true", QueueAttributeName.VISIBILITY_TIMEOUT, "30"))
                    .build()).queueUrl();
        }
        return sqs.getQueueUrl(r -> r.queueName(name)).queueUrl();
    }
}
