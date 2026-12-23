package com.devflow;

import static com.devflow.DevflowApiIntegrationTest.as;
import static com.devflow.DevflowApiIntegrationTest.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.devflow.messaging.Queues;
import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class DriftIntegrationTest {

    static final String SG = "module.environment.aws_security_group.app";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    SqsClient sqs;

    @Autowired
    Queues queues;

    @Autowired
    JsonMapper json;

    record Env(String team, String projectId, String id) {
    }

    String send(JwtRequestPostProcessor user, MockHttpServletRequestBuilder request, MediaType type, String body, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request.with(user).contentType(type).content(body)).andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(expectedStatus);
        return result.getResponse().getContentAsString();
    }

    String send(JwtRequestPostProcessor user, MockHttpServletRequestBuilder request, String body, int expectedStatus) throws Exception {
        return send(user, request, MediaType.APPLICATION_JSON, body, expectedStatus);
    }

    String read(String path) throws Exception {
        return mvc.perform(get(path).with(as("alice"))).andReturn().getResponse().getContentAsString();
    }

    String key() {
        return UUID.randomUUID().toString();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> awaitMessage(String queue, Predicate<Map<String, Object>> wanted) {
        String url = queues.url(queue);
        Instant deadline = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(deadline)) {
            for (Message m : sqs.receiveMessage(r -> r.queueUrl(url).maxNumberOfMessages(10).waitTimeSeconds(1)).messages()) {
                sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(m.receiptHandle()));
                Map<String, Object> body = json.readValue(m.body(), Map.class);
                if (wanted.test(body)) {
                    return body;
                }
            }
        }
        throw new AssertionError("No matching message on " + queue);
    }

    Map<String, Object> awaitJob(String jobId, String action) {
        return awaitMessage(queues.jobs, b -> jobId.equals(b.get("jobId")) && action.equals(b.get("action")));
    }

    void terraformEvent(String jobId, String type, Map<String, Object> extra) {
        Map<String, Object> event = new LinkedHashMap<>(extra);
        event.put("eventId", key());
        event.put("jobId", jobId);
        event.put("type", type);
        event.put("attempt", 1);
        sqs.sendMessage(r -> r.queueUrl(queues.url(queues.events)).messageGroupId(jobId)
                .messageDeduplicationId(key()).messageBody(json.writeValueAsString(event)));
    }

    void deploymentEvent(Map<String, Object> event) {
        Map<String, Object> body = new LinkedHashMap<>(event);
        body.put("eventId", key());
        body.putIfAbsent("attempt", 1);
        sqs.sendMessage(r -> r.queueUrl(queues.url(queues.deploymentEvents)).messageGroupId(key())
                .messageDeduplicationId(key()).messageBody(json.writeValueAsString(body)));
    }

    String awaitWorkflow(String workflowId, String status) throws Exception {
        Instant deadline = Instant.now().plusSeconds(20);
        String body = "";
        while (Instant.now().isBefore(deadline)) {
            body = read("/api/v1/workflows/" + workflowId);
            if (status.equals(JsonPath.read(body, "$.status"))) {
                return body;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Workflow never reached " + status + ": " + body);
    }

    /** A READY staging environment with v1 released, driven through the same events the workers send. */
    Env releasedStaging() throws Exception {
        String team = unique("team");
        send(as("alice"), post("/api/v1/teams"), "{\"slug\":\"" + team + "\",\"name\":\"Payments\"}", 201);
        String projectId = JsonPath.read(send(as("alice"), post("/api/v1/teams/" + team + "/projects"),
                "{\"name\":\"payment-service\",\"runtime\":\"spring-boot\",\"database\":\"postgresql\"}", 201), "$.id");
        String accepted = send(as("alice"), post("/api/v1/projects/" + projectId + "/environments").header("Idempotency-Key", key()),
                "{\"environment\":\"staging\",\"cloud\":\"aws\",\"region\":\"eu-west-2\",\"resources\":{\"cpu\":\"1\",\"memory\":\"2Gi\"}}", 202);
        String jobId = JsonPath.read(accepted, "$.provisioningJobId");
        awaitJob(jobId, "PLAN");
        terraformEvent(jobId, "PLANNED", Map.of("planSummary", "2 to add"));
        awaitJob(jobId, "APPLY");
        terraformEvent(jobId, "APPLIED", Map.of("resources", List.of(Map.of("address", SG, "type", "aws_security_group", "providerId", "sg-1")),
                "outputs", Map.of("hostname", "payment-service-staging." + team + ".devflow.internal")));
        awaitWorkflow(JsonPath.read(accepted, "$.workflowId"), "SUCCEEDED");
        String environmentId = JsonPath.read(accepted, "$.environmentId");

        send(as("alice"), put("/api/v1/projects/" + projectId + "/workload"), MediaType.parseMediaType("application/yaml"), DeploymentIntegrationTest.SCORE, 201);
        String release = send(as("alice"), post("/api/v1/environments/" + environmentId + "/deployments").header("Idempotency-Key", key()),
                "{\"image\":\"localhost:5001/payment-service:v1\",\"strategy\":\"ROLLING\"}", 202);
        String deploymentId = JsonPath.read(release, "$.deploymentId");
        awaitMessage(queues.deploymentJobs, b -> deploymentId.equals(b.get("deploymentId")));
        deploymentEvent(Map.of("deploymentId", deploymentId, "type", "SUCCEEDED", "gitCommit", "aaa1111"));
        awaitWorkflow(JsonPath.read(release, "$.workflowId"), "SUCCEEDED");
        return new Env(team, projectId, environmentId);
    }

    @Test
    void driftFreezesDeploysUntilAReviewedReconcileRestoresTheDeclaredState() throws Exception {
        Env env = releasedStaging();
        String checks = "/api/v1/environments/" + env.id() + "/drift-checks";
        send(as("mallory"), post(checks).header("Idempotency-Key", key()), "", 404);
        String key = key();
        String accepted = send(as("alice"), post(checks).header("Idempotency-Key", key), "", 202);
        String workflowId = JsonPath.read(accepted, "$.workflowId");
        String checkId = JsonPath.read(accepted, "$.driftCheckId");
        assertThat((String) JsonPath.read(send(as("alice"), post(checks).header("Idempotency-Key", key), "", 200), "$.workflowId")).isEqualTo(workflowId);
        assertThat(send(as("alice"), post(checks).header("Idempotency-Key", key()), "", 409)).contains("DRIFT_CHECK workflow is still running");
        assertThat(send(as("alice"), post("/api/v1/environments/" + env.id() + "/deployments").header("Idempotency-Key", key()),
                "{\"image\":\"localhost:5001/payment-service:v2\"}", 409)).contains("checked for drift");

        Map<String, Object> terraform = awaitJob(checkId, "DRIFT_CHECK");
        assertThat(terraform.get("workspace")).isEqualTo(env.team() + "-payment-service-staging");
        Map<String, Object> cluster = awaitMessage(queues.deploymentJobs, b -> checkId.equals(b.get("checkId")));
        assertThat(cluster).containsEntry("kind", "DRIFT_CHECK").containsEntry("expectedImage", "localhost:5001/payment-service:v1")
                .containsEntry("namespace", env.team() + "-staging");

        terraformEvent(checkId, "DRIFT_CHECKED", Map.of("drift", List.of(Map.of("address", SG, "type", "aws_security_group",
                "changedAttributes", List.of("tags")))));
        deploymentEvent(Map.of("checkId", checkId, "type", "DRIFT_CHECKED", "drift", List.of(Map.of("kind", "Rollout", "field", "image",
                "expected", "localhost:5001/payment-service:v1", "actual", "localhost:5001/payment-service:v9"))));
        String done = awaitWorkflow(workflowId, "SUCCEEDED");
        assertThat((String) JsonPath.read(done, "$.driftCheck.status")).isEqualTo("DRIFTED");
        assertThat((String) JsonPath.read(done, "$.engineWorkflowId")).isEqualTo("drift-" + workflowId);

        String environment = read("/api/v1/environments/" + env.id());
        assertThat((String) JsonPath.read(environment, "$.status")).isEqualTo("DRIFTED");
        assertThat((Integer) JsonPath.read(environment, "$.latestDriftCheck.terraformFindings")).isEqualTo(1);
        assertThat(JsonPath.<List<String>>read(environment, "$.resources[?(@.address == '" + SG + "')].status")).containsExactly("DRIFTED");
        assertThat(JsonPath.<List<String>>read(read(checks), "$[*].status")).containsExactly("DRIFTED");
        assertThat(send(as("alice"), post("/api/v1/environments/" + env.id() + "/deployments").header("Idempotency-Key", key()),
                "{\"image\":\"localhost:5001/payment-service:v2\"}", 409)).contains("DRIFTED");
        assertThat(read("/api/v1/teams/" + env.team() + "/audit-logs")).contains("DRIFT_DETECTED");

        mvc.perform(get("/api/v1/me").with(as("bob")));
        send(as("alice"), put("/api/v1/teams/" + env.team() + "/members/bob@example.com"), "{\"role\":\"MAINTAINER\"}", 200);
        String reconcilePath = "/api/v1/environments/" + env.id() + "/reconcile";
        String reconcile = send(as("alice"), post(reconcilePath).header("Idempotency-Key", key()), "", 202);
        String reconcileId = JsonPath.read(reconcile, "$.workflowId");
        String jobId = JsonPath.read(reconcile, "$.provisioningJobId");
        assertThat(send(as("alice"), post(reconcilePath).header("Idempotency-Key", key()), "", 409)).contains("still running");

        awaitJob(jobId, "PLAN");
        terraformEvent(jobId, "PLANNED", Map.of("planSummary", "0 to add, 1 to change, 0 to destroy"));
        awaitWorkflow(reconcileId, "AWAITING_APPROVAL");
        String review = "{\"decision\":\"APPROVE\",\"comment\":\"Remove the hand-made tag\"}";
        send(as("alice"), post("/api/v1/provisioning-jobs/" + jobId + "/review"), review, 403);
        send(as("bob"), post("/api/v1/provisioning-jobs/" + jobId + "/review"), review, 200);
        awaitJob(jobId, "APPLY");
        terraformEvent(jobId, "APPLIED", Map.of("resources", List.of(Map.of("address", SG, "type", "aws_security_group", "providerId", "sg-1")),
                "outputs", Map.of("hostname", "payment-service-staging." + env.team() + ".devflow.internal")));

        Map<String, Object> restore = awaitMessage(queues.deploymentJobs, b -> "DEPLOY".equals(b.get("kind")) && reconcileId.equals(b.get("workflowId")));
        assertThat(restore).containsEntry("image", "localhost:5001/payment-service:v1");
        deploymentEvent(Map.of("deploymentId", restore.get("deploymentId"), "type", "SUCCEEDED", "gitCommit", "ddd4444"));
        String reconciled = awaitWorkflow(reconcileId, "SUCCEEDED");
        assertThat((String) JsonPath.read(reconciled, "$.type")).isEqualTo("RECONCILE_ENVIRONMENT");
        assertThat((String) JsonPath.read(reconciled, "$.provisioningJob.review.approvedBy")).isEqualTo("bob@example.com");

        environment = read("/api/v1/environments/" + env.id());
        assertThat((String) JsonPath.read(environment, "$.status")).isEqualTo("READY");
        assertThat(JsonPath.<List<String>>read(environment, "$.resources[*].status")).containsOnly("ACTIVE");
        assertThat(read("/api/v1/teams/" + env.team() + "/audit-logs")).contains("ENVIRONMENT_RECONCILED", "DRIFT_RELEASE_RESTORING");
        assertThat(send(as("alice"), post(reconcilePath).header("Idempotency-Key", key()), "", 409)).contains("only a DRIFTED environment");
    }

    @Test
    void aFailedCheckLeavesTheEnvironmentAlone() throws Exception {
        Env env = releasedStaging();
        String accepted = send(as("alice"), post("/api/v1/environments/" + env.id() + "/drift-checks").header("Idempotency-Key", key()), "", 202);
        String checkId = JsonPath.read(accepted, "$.driftCheckId");
        awaitJob(checkId, "DRIFT_CHECK");
        terraformEvent(checkId, "FAILED", Map.of("error", "Error acquiring the state lock"));
        deploymentEvent(Map.of("checkId", checkId, "type", "DRIFT_CHECKED", "drift", List.of()));
        String failed = awaitWorkflow(JsonPath.read(accepted, "$.workflowId"), "FAILED");
        assertThat((String) JsonPath.read(failed, "$.driftCheck.error")).contains("state lock");
        assertThat((String) JsonPath.read(read("/api/v1/environments/" + env.id()), "$.status")).isEqualTo("READY");
        send(as("alice"), post("/api/v1/environments/" + env.id() + "/reconcile").header("Idempotency-Key", key()), "", 409);
    }
}
