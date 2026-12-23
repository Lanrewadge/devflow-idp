package com.devflow;

import static com.devflow.DevflowApiIntegrationTest.as;
import static com.devflow.DevflowApiIntegrationTest.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.devflow.messaging.Queues;
import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ProvisioningEngineIntegrationTest {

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

    record Requested(String projectId, String workflowId, String jobId, String team) {
    }

    String send(JwtRequestPostProcessor user, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, String body,
                int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request.with(user).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(expectedStatus);
        return result.getResponse().getContentAsString();
    }

    Requested request(String environment) throws Exception {
        String team = unique("team");
        send(as("alice"), post("/api/v1/teams"), "{\"slug\":\"" + team + "\",\"name\":\"Payments\"}", 201);
        String project = JsonPath.read(send(as("alice"), post("/api/v1/teams/" + team + "/projects"),
                "{\"name\":\"payment-service\",\"runtime\":\"spring-boot\",\"database\":\"postgresql\"}", 201), "$.id");
        String accepted = send(as("alice"), post("/api/v1/projects/" + project + "/environments").header("Idempotency-Key", UUID.randomUUID().toString()),
                "{\"environment\":\"" + environment + "\",\"cloud\":\"aws\",\"region\":\"eu-west-2\",\"resources\":{\"cpu\":\"1\",\"memory\":\"2Gi\"}}", 202);
        return new Requested(project, JsonPath.read(accepted, "$.workflowId"), JsonPath.read(accepted, "$.provisioningJobId"), team);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> awaitJobMessage(String jobId, String action) {
        String url = queues.url(queues.jobs);
        Instant deadline = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(deadline)) {
            for (Message m : sqs.receiveMessage(r -> r.queueUrl(url).maxNumberOfMessages(10).waitTimeSeconds(1)).messages()) {
                sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(m.receiptHandle()));
                Map<String, Object> body = json.readValue(m.body(), Map.class);
                if (jobId.equals(body.get("jobId")) && action.equals(body.get("action"))) {
                    return body;
                }
            }
        }
        throw new AssertionError("No " + action + " message for job " + jobId);
    }

    void workerSends(String jobId, String type, Map<String, Object> extra) {
        workerSends(jobId, type, UUID.randomUUID().toString(), extra);
    }

    void workerSends(String jobId, String type, String eventId, Map<String, Object> extra) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventId", eventId);
        event.put("jobId", jobId);
        event.put("type", type);
        event.put("attempt", extra.getOrDefault("attempt", 1));
        event.put("error", extra.get("error"));
        event.put("planSummary", extra.get("planSummary"));
        event.put("planChanges", extra.get("planChanges"));
        event.put("resources", extra.get("resources"));
        event.put("outputs", extra.get("outputs"));
        sqs.sendMessage(r -> r.queueUrl(queues.url(queues.events)).messageGroupId(jobId)
                .messageDeduplicationId(UUID.randomUUID().toString()).messageBody(json.writeValueAsString(event)));
    }

    String awaitWorkflow(String workflowId, String expectedStatus) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        String body = "";
        while (Instant.now().isBefore(deadline)) {
            body = mvc.perform(get("/api/v1/workflows/" + workflowId).with(as("alice"))).andReturn().getResponse().getContentAsString();
            if (expectedStatus.equals(JsonPath.read(body, "$.status"))) {
                return body;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Workflow never reached " + expectedStatus + ": " + body);
    }

    static Map<String, Object> planned() {
        return Map.of("planSummary", "3 to add, 0 to change, 0 to destroy",
                "planChanges", List.of(Map.of("address", "module.environment.aws_security_group.app", "type", "aws_security_group", "actions", List.of("create"))));
    }

    static Map<String, Object> applied() {
        List<Map<String, Object>> resources = new ArrayList<>();
        resources.add(Map.of("address", "module.environment.aws_security_group.app", "type", "aws_security_group", "providerId", "sg-123"));
        resources.add(Map.of("address", "module.environment.aws_route53_record.app", "type", "aws_route53_record", "providerId", "Z1_payment"));
        return Map.of("resources", resources, "outputs", Map.of("hostname", "payment-service-staging.payments.devflow.internal"));
    }

    @Test
    void stagingRunsPlanThenApplyWithoutApproval() throws Exception {
        Requested r = request("staging");
        Map<String, Object> plan = awaitJobMessage(r.jobId(), "PLAN");
        assertThat(plan.get("workspace")).isEqualTo(r.team() + "-payment-service-staging");
        assertThat((Map<String, Object>) plan.get("variables")).containsEntry("cpu_millicores", 1000).containsEntry("database", "postgresql");

        workerSends(r.jobId(), "PLAN_STARTED", Map.of());
        workerSends(r.jobId(), "PLANNED", planned());
        awaitJobMessage(r.jobId(), "APPLY");
        String running = awaitWorkflow(r.workflowId(), "RUNNING");
        assertThat((String) JsonPath.read(running, "$.provisioningJob.status")).isEqualTo("APPLYING");
        assertThat((String) JsonPath.read(running, "$.provisioningJob.planSummary")).startsWith("3 to add");

        String eventId = UUID.randomUUID().toString();
        workerSends(r.jobId(), "APPLIED", eventId, applied());
        workerSends(r.jobId(), "APPLIED", eventId, applied());
        String done = awaitWorkflow(r.workflowId(), "SUCCEEDED");
        assertThat((String) JsonPath.read(done, "$.provisioningJob.outputs.hostname")).endsWith("devflow.internal");
        assertThat(jdbc.sql("SELECT count(*) FROM infrastructure_resources r JOIN environments e ON e.id = r.environment_id WHERE e.project_id = CAST(:p AS uuid) AND r.status = 'ACTIVE'")
                .param("p", r.projectId()).query(Integer.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_logs a JOIN environments e ON a.target_id = e.id::text WHERE e.project_id = CAST(:p AS uuid) AND a.action = 'ENVIRONMENT_READY'")
                .param("p", r.projectId()).query(Integer.class).single()).as("the repeated APPLIED was dropped").isEqualTo(1);
        assertThat(jdbc.sql("SELECT lock_owner FROM terraform_workspaces ws JOIN environments e ON e.id = ws.environment_id WHERE e.project_id = CAST(:p AS uuid)")
                .param("p", r.projectId()).query(String.class).optional()).isEmpty();
        String env = mvc.perform(get("/api/v1/projects/" + r.projectId()).with(as("alice"))).andReturn().getResponse().getContentAsString();
        assertThat((String) JsonPath.read(env, "$.environments[0].status")).isEqualTo("READY");
    }

    @Test
    void productionWaitsForASecondPersonToApprove() throws Exception {
        Requested r = request("production");
        awaitJobMessage(r.jobId(), "PLAN");
        workerSends(r.jobId(), "PLAN_STARTED", Map.of());
        workerSends(r.jobId(), "PLANNED", planned());
        String waiting = awaitWorkflow(r.workflowId(), "AWAITING_APPROVAL");
        assertThat((String) JsonPath.read(waiting, "$.provisioningJob.planChanges[0].address")).contains("aws_security_group");

        mvc.perform(get("/api/v1/me").with(as("bob")));
        mvc.perform(get("/api/v1/me").with(as("dave")));
        send(as("alice"), put("/api/v1/teams/" + r.team() + "/members/bob@example.com"), "{\"role\":\"MAINTAINER\"}", 200);
        send(as("alice"), put("/api/v1/teams/" + r.team() + "/members/dave@example.com"), "{\"role\":\"DEVELOPER\"}", 200);
        String review = "{\"decision\":\"APPROVE\",\"comment\":\"Plan looks right\"}";
        String path = "/api/v1/provisioning-jobs/" + r.jobId() + "/review";

        send(as("alice"), post(path), review, 403);
        send(as("dave"), post(path), review, 403);
        send(as("mallory"), post(path), review, 404);
        String approved = send(as("bob"), post(path), review, 200);
        assertThat((String) JsonPath.read(approved, "$.provisioningJob.status")).isEqualTo("APPLYING");
        assertThat((String) JsonPath.read(approved, "$.provisioningJob.review.approvedBy")).isEqualTo("bob@example.com");
        send(as("bob"), post(path), review, 409);

        awaitJobMessage(r.jobId(), "APPLY");
        workerSends(r.jobId(), "APPLIED", applied());
        awaitWorkflow(r.workflowId(), "SUCCEEDED");
    }

    @Test
    void rejectedPlansAreCancelledAndFreeTheWorkspace() throws Exception {
        Requested r = request("production");
        awaitJobMessage(r.jobId(), "PLAN");
        workerSends(r.jobId(), "PLANNED", planned());
        awaitWorkflow(r.workflowId(), "AWAITING_APPROVAL");

        String cancelled = send(as("root", true), post("/api/v1/provisioning-jobs/" + r.jobId() + "/review"),
                "{\"decision\":\"REJECT\",\"comment\":\"Too large for production\"}", 200);
        assertThat((String) JsonPath.read(cancelled, "$.status")).isEqualTo("CANCELLED");
        assertThat((String) JsonPath.read(cancelled, "$.provisioningJob.error")).contains("Too large");
        assertThat(jdbc.sql("SELECT count(*) FROM terraform_workspaces ws JOIN environments e ON e.id = ws.environment_id WHERE e.project_id = CAST(:p AS uuid) AND ws.lock_owner IS NOT NULL")
                .param("p", r.projectId()).query(Integer.class).single()).isZero();
    }

    @Test
    void retriesAreRecordedAndAFinalFailureFailsTheWorkflow() throws Exception {
        Requested r = request("development");
        awaitJobMessage(r.jobId(), "PLAN");
        workerSends(r.jobId(), "PLAN_STARTED", Map.of());
        workerSends(r.jobId(), "ATTEMPT_FAILED", Map.of("attempt", 1, "error", "Error acquiring the state lock"));
        workerSends(r.jobId(), "ATTEMPT_FAILED", Map.of("attempt", 2, "error", "Error acquiring the state lock"));
        workerSends(r.jobId(), "FAILED", Map.of("attempt", 3, "error", "Error acquiring the state lock"));

        String failed = awaitWorkflow(r.workflowId(), "FAILED");
        assertThat((Integer) JsonPath.read(failed, "$.attempts")).isEqualTo(2);
        assertThat((String) JsonPath.read(failed, "$.lastError")).contains("state lock");
        assertThat((String) JsonPath.read(failed, "$.provisioningJob.status")).isEqualTo("FAILED");

        workerSends(r.jobId(), "APPLIED", applied());
        Thread.sleep(1_500);
        assertThat((String) JsonPath.read(mvc.perform(get("/api/v1/workflows/" + r.workflowId()).with(as("alice")))
                .andReturn().getResponse().getContentAsString(), "$.status")).isEqualTo("FAILED");
    }
}
