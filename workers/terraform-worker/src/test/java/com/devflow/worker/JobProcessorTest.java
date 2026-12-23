package com.devflow.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import tools.jackson.databind.json.JsonMapper;

class JobProcessorTest {

    @TempDir
    Path dir;

    @Test
    @SuppressWarnings("unchecked")
    void anApplyRecordsTheReadBackStateAsTheDriftBaseline() {
        byte[] plan = "reviewed plan".getBytes(StandardCharsets.UTF_8);
        byte[] summary = ("{\"sha256\":\"" + JobProcessor.sha256(plan) + "\"}").getBytes(StandardCharsets.UTF_8);
        S3Client s3 = mock(S3Client.class);
        when(s3.getObjectAsBytes(any(Consumer.class))).thenAnswer(inv -> {
            GetObjectRequest.Builder request = GetObjectRequest.builder();
            ((Consumer<GetObjectRequest.Builder>) inv.getArgument(0)).accept(request);
            String key = request.build().key();
            if (key.startsWith("results/")) {
                throw NoSuchKeyException.builder().message("none").build();
            }
            return ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), key.startsWith("plans/") ? summary : plan);
        });
        TerraformRunner terraform = mock(TerraformRunner.class, inv -> inv.getMethod().getReturnType() == String.class ? "{}"
                : inv.getMethod().getReturnType() == Path.class ? dir : null);
        WorkerProperties props = new WorkerProperties("eu-west-1", "", "jobs", "events", "state", dir, dir, "terraform", 3,
                Duration.ofSeconds(1), Duration.ofMinutes(1), Duration.ofMinutes(2), List.of(), null, null);
        JobMessage job = new JobMessage("m-1", "j-1", "w-1", "APPLY", "payments-staging", "envs/payments-staging.tfstate",
                "tfplans/j-1", Map.of());

        new JobProcessor(terraform, mock(EventPublisher.class), s3, props, JsonMapper.builder().build()).apply(job, 1);

        List<String> commands = mockingDetails(terraform).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("run"))
                .map(i -> String.join(" ", Arrays.stream(i.getArguments()).skip(3).map(String::valueOf).toList()))
                .toList();
        assertThat(commands).containsSubsequence(
                "apply -no-color -input=false -lock-timeout=60s tfplan",
                "apply -refresh-only -auto-approve -no-color -input=false -lock-timeout=60s",
                "show -no-color -json");
    }
}
