package com.devflow;

import static com.devflow.DevflowApiIntegrationTest.as;
import static com.devflow.DevflowApiIntegrationTest.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.devflow.messaging.Queues;
import com.jayway.jsonpath.JsonPath;
import io.temporal.client.WorkflowClient;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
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
class DeploymentIntegrationTest {

    static final String SCORE = """
            apiVersion: score.dev/v1b1
            metadata:
              name: payment-service
            containers:
              main:
                image: .
                variables:
                  PUBLIC_HOSTNAME: ${resources.dns.host}
                  APP_NAME: ${metadata.name}
                resources:
                  requests: {cpu: 50m, memory: 32Mi}
                  limits: {cpu: 250m, memory: 64Mi}
                readinessProbe:
                  httpGet: {path: /healthz, port: 8080}
            service:
              ports:
                web: {port: 80, targetPort: 8080}
            resources:
              dns:
                type: dns
            """;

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

    @Autowired
    WorkflowClient temporal;

    record Project(String team, String id) {
    }

    String send(JwtRequestPostProcessor user, MockHttpServletRequestBuilder request, MediaType type, String body, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request.with(user).contentType(type).content(body)).andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(expectedStatus);
        return result.getResponse().getContentAsString();
    }

    String send(JwtRequestPostProcessor user, MockHttpServletRequestBuilder request, String body, int expectedStatus) throws Exception {
        return send(user, request, MediaType.APPLICATION_JSON, body, expectedStatus);
    }

    String score(JwtRequestPostProcessor user, String projectId, String yaml, int expectedStatus) throws Exception {
        return send(user, put("/api/v1/projects/" + projectId + "/workload"), MediaType.parseMediaType("application/yaml"), yaml, expectedStatus);
    }

    String deploy(JwtRequestPostProcessor user, String environmentId, String key, String image, String strategy, int expectedStatus) throws Exception {
        return send(user, post("/api/v1/environments/" + environmentId + "/deployments").header("Idempotency-Key", key),
                "{\"image\":\"" + image + "\",\"strategy\":\"" + strategy + "\"}", expectedStatus);
    }

    Project project() throws Exception {
        String team = unique("team");
        send(as("alice"), post("/api/v1/teams"), "{\"slug\":\"" + team + "\",\"name\":\"Payments\"}", 201);
        String id = JsonPath.read(send(as("alice"), post("/api/v1/teams/" + team + "/projects"),
                "{\"name\":\"payment-service\",\"runtime\":\"spring-boot\",\"database\":\"postgresql\"}", 201), "$.id");
        return new Project(team, id);
    }

    String environment(Project project, String name) throws Exception {
        String accepted = send(as("alice"), post("/api/v1/projects/" + project.id() + "/environments").header("Idempotency-Key", UUID.randomUUID().toString()),
                "{\"environment\":\"" + name + "\",\"cloud\":\"aws\",\"region\":\"eu-west-2\",\"resources\":{\"cpu\":\"1\",\"memory\":\"2Gi\"}}", 202);
        return JsonPath.read(accepted, "$.environmentId");
    }

    /** Drives the Terraform job through PLANNED and APPLIED, as a Terraform worker would. */
    String readyEnvironment(Project project, String name) throws Exception {
        String environmentId = environment(project, name);
        String jobId = jdbc.sql("SELECT j.id::text FROM provisioning_jobs j JOIN workflows w ON w.id = j.workflow_id WHERE w.environment_id = CAST(:e AS uuid)")
                .param("e", environmentId).query(String.class).single();
        // Events only reach a started workflow; earlier ones would wait for SQS redelivery
        await(() -> jdbc.sql("SELECT engine_workflow_id IS NOT NULL FROM workflows WHERE environment_id = CAST(:e AS uuid)")
                .param("e", environmentId).query(Boolean.class).single());
        terraformEvent(jobId, "PLANNED", Map.of("planSummary", "2 to add, 0 to change, 0 to destroy"));
        await(() -> "APPLYING".equals(jdbc.sql("SELECT status FROM provisioning_jobs WHERE id = CAST(:j AS uuid)").param("j", jobId).query(String.class).single()));
        terraformEvent(jobId, "APPLIED", Map.of("resources", List.of(), "outputs",
                Map.of("hostname", "payment-service-" + name + "." + project.team() + ".devflow.internal")));
        await(() -> "READY".equals(JsonPath.read(get(as("alice"), "/api/v1/environments/" + environmentId), "$.status")));
        return environmentId;
    }

    void terraformEvent(String jobId, String type, Map<String, Object> extra) {
        Map<String, Object> event = new LinkedHashMap<>(extra);
        event.put("eventId", UUID.randomUUID().toString());
        event.put("jobId", jobId);
        event.put("type", type);
        event.put("attempt", 1);
        sqs.sendMessage(r -> r.queueUrl(queues.url(queues.events)).messageGroupId(jobId)
                .messageDeduplicationId(UUID.randomUUID().toString()).messageBody(json.writeValueAsString(event)));
    }

    void deploymentEvent(String deploymentId, String eventId, String type, Map<String, Object> extra) {
        Map<String, Object> event = new LinkedHashMap<>(extra);
        event.put("eventId", eventId);
        event.put("deploymentId", deploymentId);
        event.put("type", type);
        event.putIfAbsent("attempt", 1);
        sqs.sendMessage(r -> r.queueUrl(queues.url(queues.deploymentEvents)).messageGroupId(deploymentId)
                .messageDeduplicationId(UUID.randomUUID().toString()).messageBody(json.writeValueAsString(event)));
    }

    void deploymentEvent(String deploymentId, String type, Map<String, Object> extra) {
        deploymentEvent(deploymentId, UUID.randomUUID().toString(), type, extra);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> awaitDeploymentMessage(String deploymentId) {
        String url = queues.url(queues.deploymentJobs);
        Instant deadline = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(deadline)) {
            for (Message m : sqs.receiveMessage(r -> r.queueUrl(url).maxNumberOfMessages(10).waitTimeSeconds(1)).messages()) {
                sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(m.receiptHandle()));
                Map<String, Object> body = json.readValue(m.body(), Map.class);
                if (deploymentId.equals(body.get("deploymentId"))) {
                    return body;
                }
            }
        }
        throw new AssertionError("No message for deployment " + deploymentId);
    }

    String get(JwtRequestPostProcessor user, String path) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).with(user)).andReturn().getResponse().getContentAsString();
    }

    String awaitWorkflow(String workflowId, String expectedStatus) throws Exception {
        String[] body = {""};
        await(() -> {
            body[0] = get(as("alice"), "/api/v1/workflows/" + workflowId);
            return expectedStatus.equals(JsonPath.read(body[0], "$.status"));
        });
        return body[0];
    }

    interface Check {
        boolean done() throws Exception;
    }

    static void await(Check check) throws Exception {
        Instant deadline = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(deadline)) {
            if (check.done()) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Condition not met within 20s");
    }

    @Test
    void scoreFilesAreValidatedAndVersioned() throws Exception {
        Project p = project();
        String invalid = score(as("alice"), p.id(), """
                apiVersion: score.dev/v1a1
                metadata: {name: other-service}
                containers:
                  main:
                    image: nginx:1.29
                    files: [{target: /etc/app.conf}]
                    variables: {DB: "${resources.db.host}"}
                """, 422);
        assertThat(JsonPath.<List<String>>read(invalid, "$.errors")).anyMatch(e -> e.startsWith("apiVersion"))
                .anyMatch(e -> e.startsWith("metadata.name")).anyMatch(e -> e.contains("files is not supported"))
                .anyMatch(e -> e.contains("image must be \".\"")).anyMatch(e -> e.contains("${resources.db.host}"))
                .anyMatch(e -> e.startsWith("service.ports"));
        score(as("alice"), p.id(), "just: [unclosed", 422);

        String v1 = score(as("alice"), p.id(), SCORE, 201);
        assertThat((Integer) JsonPath.read(v1, "$.version")).isEqualTo(1);
        assertThat((Integer) JsonPath.read(v1, "$.spec.limits.cpuMillicores")).isEqualTo(250);
        assertThat((String) JsonPath.read(v1, "$.spec.readinessProbe.path")).isEqualTo("/healthz");
        assertThat((Integer) JsonPath.read(score(as("alice"), p.id(), SCORE, 200), "$.version")).as("same file, same version").isEqualTo(1);
        assertThat((Integer) JsonPath.read(score(as("alice"), p.id(), SCORE.replace("/healthz", "/ready"), 201), "$.version")).isEqualTo(2);
        assertThat((Integer) JsonPath.read(get(as("alice"), "/api/v1/projects/" + p.id() + "/workload"), "$.version")).isEqualTo(2);
        assertThat(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/projects/" + p.id() + "/workload")
                .with(as("mallory"))).andReturn().getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void deploymentsNeedAPinnedImageAReadyEnvironmentAndAWorkload() throws Exception {
        Project p = project();
        String pending = environment(p, "development");
        deploy(as("alice"), pending, UUID.randomUUID().toString(), "registry.example.com/payments/payment-service:latest", "ROLLING", 422);
        deploy(as("alice"), pending, UUID.randomUUID().toString(), "payment-service", "ROLLING", 422);
        deploy(as("alice"), pending, UUID.randomUUID().toString(), "payment-service:1.0.0", "RECREATE", 422);
        assertThat(deploy(as("alice"), pending, UUID.randomUUID().toString(), "payment-service:1.0.0", "ROLLING", 409)).contains("REQUESTED");

        String staging = readyEnvironment(p, "staging");
        assertThat(deploy(as("alice"), staging, UUID.randomUUID().toString(), "payment-service:1.0.0", "ROLLING", 409)).contains("score.yaml");
        score(as("alice"), p.id(), SCORE.replace("limits: {cpu: 250m, memory: 64Mi}", "limits: {cpu: 2, memory: 64Mi}"), 201);
        assertThat(deploy(as("alice"), staging, UUID.randomUUID().toString(), "payment-service:1.0.0", "ROLLING", 422)).contains("exceed");
        assertThat(deploy(as("mallory"), staging, UUID.randomUUID().toString(), "payment-service:1.0.0", "ROLLING", 404)).doesNotContain("payment");
    }

    @Test
    @SuppressWarnings("unchecked")
    void aCanaryReleaseSucceedsAndRepeatedEventsChangeNothing() throws Exception {
        Project p = project();
        String staging = readyEnvironment(p, "staging");
        score(as("alice"), p.id(), SCORE, 201);
        String key = UUID.randomUUID().toString();
        String accepted = deploy(as("alice"), staging, key, "localhost:5001/payment-service:v1", "canary", 202);
        String workflowId = JsonPath.read(accepted, "$.workflowId");
        String deploymentId = JsonPath.read(accepted, "$.deploymentId");
        assertThat((String) JsonPath.read(accepted, "$.strategy")).isEqualTo("CANARY");
        assertThat((String) JsonPath.read(deploy(as("alice"), staging, key, "localhost:5001/payment-service:v1", "canary", 200), "$.workflowId"))
                .as("a retry replays").isEqualTo(workflowId);
        assertThat(deploy(as("alice"), staging, UUID.randomUUID().toString(), "localhost:5001/payment-service:v2", "ROLLING", 409)).contains("in progress");

        Map<String, Object> message = awaitDeploymentMessage(deploymentId);
        assertThat(message).containsEntry("namespace", p.team() + "-staging").containsEntry("image", "localhost:5001/payment-service:v1")
                .containsEntry("strategy", "CANARY").containsEntry("replicas", 2).containsEntry("cpuMillicores", 1000);
        assertThat((Map<String, Object>) message.get("workload")).containsEntry("name", "payment-service");
        assertThat((Map<String, Object>) message.get("outputs")).containsEntry("hostname", "payment-service-staging." + p.team() + ".devflow.internal");

        deploymentEvent(deploymentId, "STARTED", Map.of("message", "Rendering Helm values"));
        awaitWorkflow(workflowId, "RUNNING");
        String committed = UUID.randomUUID().toString();
        deploymentEvent(deploymentId, committed, "COMMITTED", Map.of("gitCommit", "abc1234", "message", "Committed abc1234"));
        deploymentEvent(deploymentId, committed, "COMMITTED", Map.of("gitCommit", "abc1234", "message", "Committed abc1234"));
        deploymentEvent(deploymentId, "SUCCEEDED", Map.of("gitCommit", "abc1234", "message", "Healthy on localhost:5001/payment-service:v1"));
        String done = awaitWorkflow(workflowId, "SUCCEEDED");
        assertThat((String) JsonPath.read(done, "$.type")).isEqualTo("DEPLOY");
        assertThat((String) JsonPath.read(done, "$.deployment.gitCommit")).isEqualTo("abc1234");
        assertThat((String) JsonPath.read(done, "$.deployment.status")).isEqualTo("SUCCEEDED");

        deploymentEvent(deploymentId, "FAILED", Map.of("error", "late event"));
        Thread.sleep(1_500);
        assertThat((String) JsonPath.read(get(as("alice"), "/api/v1/workflows/" + workflowId), "$.status")).as("terminal stays terminal").isEqualTo("SUCCEEDED");
        assertThat((String) JsonPath.read(get(as("alice"), "/api/v1/environments/" + staging), "$.deployedImage")).isEqualTo("localhost:5001/payment-service:v1");
        assertThat(temporal.newUntypedWorkflowStub("deploy-" + workflowId, Optional.empty(), Optional.empty()).query("eventsReceived", Integer.class))
                .as("the duplicate COMMITTED was dropped").isEqualTo(3);
    }

    @Test
    void aFailedReleaseIsRolledBackAndTheEnvironmentKeepsTheLastGoodImage() throws Exception {
        Project p = project();
        String staging = readyEnvironment(p, "staging");
        score(as("alice"), p.id(), SCORE, 201);
        String first = deploy(as("alice"), staging, UUID.randomUUID().toString(), "localhost:5001/payment-service:v1", "ROLLING", 202);
        awaitDeploymentMessage(JsonPath.read(first, "$.deploymentId"));
        deploymentEvent(JsonPath.read(first, "$.deploymentId"), "SUCCEEDED", Map.of("gitCommit", "aaa1111"));
        awaitWorkflow(JsonPath.read(first, "$.workflowId"), "SUCCEEDED");

        String second = deploy(as("alice"), staging, UUID.randomUUID().toString(), "localhost:5001/payment-service:v2", "BLUE_GREEN", 202);
        String deploymentId = JsonPath.read(second, "$.deploymentId");
        awaitDeploymentMessage(deploymentId);
        deploymentEvent(deploymentId, "COMMITTED", Map.of("gitCommit", "bbb2222"));
        deploymentEvent(deploymentId, "ATTEMPT_FAILED", Map.of("attempt", 1, "error", "git push timed out"));
        deploymentEvent(deploymentId, "ROLLED_BACK", Map.of("attempt", 2, "error", "Readiness probe failed: preview pods never became ready",
                "revertCommit", "ccc3333", "message", "Restored localhost:5001/payment-service:v1"));
        String failed = awaitWorkflow(JsonPath.read(second, "$.workflowId"), "FAILED");
        assertThat((String) JsonPath.read(failed, "$.lastError")).startsWith("Rolled back: Readiness probe failed");
        assertThat((String) JsonPath.read(failed, "$.deployment.revertCommit")).isEqualTo("ccc3333");

        String history = get(as("alice"), "/api/v1/environments/" + staging + "/deployments");
        assertThat(JsonPath.<List<String>>read(history, "$[*].status")).containsExactly("ROLLED_BACK", "SUCCEEDED");
        assertThat((String) JsonPath.read(get(as("alice"), "/api/v1/environments/" + staging), "$.deployedImage")).isEqualTo("localhost:5001/payment-service:v1");
        assertThat(get(as("alice"), "/api/v1/teams/" + p.team() + "/audit-logs")).contains("DEPLOYMENT_ROLLED_BACK", "DEPLOYMENT_SUCCEEDED");
        deploy(as("alice"), staging, UUID.randomUUID().toString(), "localhost:5001/payment-service:v3", "ROLLING", 202);
    }

    @Test
    void productionDeploymentsNeedAMaintainer() throws Exception {
        Project p = project();
        String production = environment(p, "production");
        jdbc.sql("UPDATE environments SET status = 'READY' WHERE id = CAST(:e AS uuid)").param("e", production).update();
        score(as("alice"), p.id(), SCORE, 201);
        get(as("dave"), "/api/v1/me");
        send(as("alice"), put("/api/v1/teams/" + p.team() + "/members/dave@example.com"), "{\"role\":\"DEVELOPER\"}", 200);
        deploy(as("dave"), production, UUID.randomUUID().toString(), "localhost:5001/payment-service:v1", "CANARY", 403);
        deploy(as("alice"), production, UUID.randomUUID().toString(), "localhost:5001/payment-service:v1", "CANARY", 202);
    }
}
