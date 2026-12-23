package com.devflow.deployer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class DriftInspectorTest {

    static final String V1 = "localhost:5001/payment-service:v1";

    static DeploymentJob check() {
        return new DeploymentJob("m1", null, "w-1", "payments", "payment-service", "staging", "payments-staging",
                "payments-payment-service-staging", null, null, 0, 0, 0, 0, null, null, "DRIFT_CHECK", "c-1", V1, "d-1");
    }

    static Map<String, Object> rollout(String image) {
        return Map.of("spec", Map.of("template", Map.of("spec", Map.of("containers", List.of(Map.of("name", "payment-service", "image", image))))));
    }

    static Map<String, Object> application(String sync) {
        return Map.of("status", Map.of("sync", Map.of("status", sync)));
    }

    @Test
    void aClusterThatMatchesTheLastReleaseHasNoFindings() {
        assertThat(DriftInspector.findings(check(), Optional.of(V1), Optional.of(rollout(V1)), Optional.of(application("Synced")))).isEmpty();
    }

    @Test
    void anOutOfBandCommitShowsInGitAndInTheRollout() {
        String other = "localhost:5001/payment-service:v9";
        List<Map<String, Object>> found = DriftInspector.findings(check(), Optional.of(other), Optional.of(rollout(other)),
                Optional.of(application("Synced")));
        assertThat(found).extracting(f -> f.get("kind")).containsExactly("GitOps", "Rollout");
        assertThat(found.get(1)).containsEntry("field", "image").containsEntry("expected", V1).containsEntry("actual", other);
    }

    @Test
    void aMissingRolloutAndAnOutOfSyncApplicationAreReported() {
        List<Map<String, Object>> found = DriftInspector.findings(check(), Optional.of(V1), Optional.empty(), Optional.of(application("OutOfSync")));
        assertThat(found).extracting(f -> f.get("kind") + "/" + f.get("field")).containsExactly("Rollout/exists", "Application/sync");
    }

    @Test
    void aDriftCheckMessageWithoutSizingFieldsIsRead() {
        String message = """
                {"messageId":"c-1:DRIFT_CHECK","kind":"DRIFT_CHECK","checkId":"c-1","workflowId":"w-1","team":"payments",
                 "project":"payment-service","environment":"staging","namespace":"payments-staging",
                 "application":"payments-payment-service-staging","expectedImage":"localhost:5001/payment-service:v1","expectedDeploymentId":"d-1"}
                """;
        DeploymentJob job = JsonMapper.builder().build().readValue(message, DeploymentJob.class);
        assertThat(job.driftCheck()).isTrue();
        assertThat(job.replicas()).isNull();
    }
}
