package com.devflow.deployer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.GetQueueUrlResponse;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import tools.jackson.databind.json.JsonMapper;

class EventPublisherTest {

    @SuppressWarnings("unchecked")
    static SendMessageRequest sent(DeploymentEvent event) {
        SqsClient sqs = mock(SqsClient.class);
        DeployerProperties props = mock(DeployerProperties.class);
        when(props.eventsQueue()).thenReturn("devflow-deployment-events.fifo");
        when(sqs.getQueueUrl(any(Consumer.class))).thenReturn(GetQueueUrlResponse.builder().queueUrl("http://sqs/events.fifo").build());
        new EventPublisher(sqs, props, JsonMapper.builder().build()).publish(event);
        ArgumentCaptor<Consumer<SendMessageRequest.Builder>> captor = ArgumentCaptor.forClass(Consumer.class);
        verify(sqs).sendMessage(captor.capture());
        SendMessageRequest.Builder builder = SendMessageRequest.builder();
        captor.getValue().accept(builder);
        return builder.build();
    }

    @Test
    void aDriftCheckResultIsGroupedByItsCheck() {
        SendMessageRequest request = sent(DeploymentEvent.forCheck("c-1", "DRIFT_CHECKED", 1));
        assertThat(request.messageGroupId()).isEqualTo("c-1");
        assertThat(request.messageDeduplicationId()).isNotBlank();
        assertThat(request.queueUrl()).isEqualTo("http://sqs/events.fifo");
    }

    @Test
    void aReleaseEventIsGroupedByItsDeployment() {
        SendMessageRequest request = sent(DeploymentEvent.of("d-1", "SUCCEEDED", 1, null));
        assertThat(request.messageGroupId()).isEqualTo("d-1");
    }
}
