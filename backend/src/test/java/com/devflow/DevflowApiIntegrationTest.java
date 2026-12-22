package com.devflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {"devflow.workflows.stream-timeout=PT2S", "devflow.workflows.stream-poll-interval=PT0.2S"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class DevflowApiIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    static JwtRequestPostProcessor as(String name) {
        return as(name, false);
    }

    static JwtRequestPostProcessor as(String name, boolean admin) {
        return jwt().jwt(j -> j.subject("sub-" + name).claim("email", name + "@example.com").claim("name", name)
                .claim("realm_access", Map.of("roles", admin ? List.of("devflow-admin") : List.of())));
    }

    static String unique(String prefix) {
        return prefix + "-" + Integer.toString(ThreadLocalRandom.current().nextInt(1 << 20, Integer.MAX_VALUE), 36);
    }

    MvcResult call(MockHttpServletRequestBuilder request, JwtRequestPostProcessor user, String body) throws Exception {
        request.with(user);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(request).andReturn();
    }

    String signIn(String name) throws Exception {
        mvc.perform(get("/api/v1/me").with(as(name))).andExpect(status().isOk());
        return name + "@example.com";
    }

    String createTeam(String owner) throws Exception {
        String slug = unique("team");
        mvc.perform(post("/api/v1/teams").with(as(owner)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"" + slug + "\",\"name\":\"Payments\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.myRole").value("OWNER"));
        return slug;
    }

    String registerProject(String user, String team, String name) throws Exception {
        MvcResult result = call(post("/api/v1/teams/" + team + "/projects"), as(user),
                "{\"name\":\"" + name + "\",\"runtime\":\"spring-boot\",\"database\":\"postgresql\"}");
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static String envBody(String environment, String region, String cpu) {
        return "{\"environment\":\"" + environment + "\",\"cloud\":\"aws\",\"region\":\"" + region
                + "\",\"resources\":{\"cpu\":\"" + cpu + "\",\"memory\":\"2Gi\"}}";
    }

    MvcResult requestEnv(String user, String projectId, String key, String body) throws Exception {
        MockHttpServletRequestBuilder request = post("/api/v1/projects/" + projectId + "/environments");
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return call(request, as(user), body);
    }

    @Test
    void teamOwnersManageMembersAndTheLastOwnerIsProtected() throws Exception {
        String slug = createTeam("alice");
        String bob = signIn("bob");

        mvc.perform(put("/api/v1/teams/" + slug + "/members/" + bob).with(as("alice"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"DEVELOPER\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("DEVELOPER"));
        mvc.perform(get("/api/v1/me").with(as("bob")))
                .andExpect(jsonPath("$.teams[?(@.slug == '" + slug + "')].myRole").value("DEVELOPER"));

        // Unknown user, developer escalating privileges, and removing the last owner are all refused
        mvc.perform(put("/api/v1/teams/" + slug + "/members/nobody@example.com").with(as("alice"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"VIEWER\"}")).andExpect(status().is(422));
        mvc.perform(put("/api/v1/teams/" + slug + "/members/" + bob).with(as("bob"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"OWNER\"}")).andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/teams/" + slug + "/members/alice@example.com").with(as("alice")))
                .andExpect(status().isConflict());

        mvc.perform(delete("/api/v1/teams/" + slug + "/members/" + bob).with(as("alice"))).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/teams/" + slug).with(as("bob"))).andExpect(status().isNotFound());
    }

    @Test
    void projectRegistrationRespectsQuotaAndUniqueNames() throws Exception {
        String slug = createTeam("alice");
        mvc.perform(patch("/api/v1/teams/" + slug).with(as("alice")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"projectQuota\":2}")).andExpect(status().isForbidden());
        mvc.perform(patch("/api/v1/teams/" + slug).with(as("root", true)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"projectQuota\":2}")).andExpect(status().isOk()).andExpect(jsonPath("$.projectQuota").value(2));

        registerProject("alice", slug, "payment-service");
        assertThat(call(post("/api/v1/teams/" + slug + "/projects"), as("alice"),
                "{\"name\":\"payment-service\",\"runtime\":\"go\"}").getResponse().getStatus()).isEqualTo(409);
        registerProject("alice", slug, "ledger-service");
        MvcResult overQuota = call(post("/api/v1/teams/" + slug + "/projects"), as("alice"),
                "{\"name\":\"third-service\",\"runtime\":\"go\"}");
        assertThat(overQuota.getResponse().getStatus()).isEqualTo(422);
        assertThat(overQuota.getResponse().getContentAsString()).contains("Project quota reached");
    }

    @Test
    void environmentRequestReturnsWorkflowAndIsIdempotent() throws Exception {
        String slug = createTeam("alice");
        String projectId = registerProject("alice", slug, "payment-service");
        String key = UUID.randomUUID().toString();

        MvcResult accepted = requestEnv("alice", projectId, key, envBody("staging", "eu-west-2", "1000m"));
        assertThat(accepted.getResponse().getStatus()).isEqualTo(202);
        String workflowId = JsonPath.read(accepted.getResponse().getContentAsString(), "$.workflowId");
        assertThat(accepted.getResponse().getHeader("Location")).isEqualTo("/api/v1/workflows/" + workflowId);
        assertThat(accepted.getResponse().getContentAsString()).contains("\"workspace\":\"" + slug + "-payment-service-staging\"");

        mvc.perform(get("/api/v1/workflows/" + workflowId).with(as("alice")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.provisioningJob.status").value("QUEUED"))
                .andExpect(jsonPath("$.provisioningJob.requiresApproval").value(false));

        MvcResult replay = requestEnv("alice", projectId, key, envBody("staging", "eu-west-2", "1"));
        assertThat(replay.getResponse().getStatus()).isEqualTo(200);
        assertThat(replay.getResponse().getHeader("Idempotent-Replayed")).isEqualTo("true");
        assertThat((String) JsonPath.read(replay.getResponse().getContentAsString(), "$.workflowId")).isEqualTo(workflowId);

        assertThat(requestEnv("alice", projectId, key, envBody("staging", "eu-west-1", "1000m")).getResponse().getStatus()).isEqualTo(409);
        assertThat(requestEnv("alice", projectId, UUID.randomUUID().toString(), envBody("staging", "eu-west-2", "1000m"))
                .getResponse().getStatus()).isEqualTo(409);

        assertThat(jdbc.sql("SELECT count(*) FROM workflows WHERE project_id = CAST(:p AS uuid)").param("p", projectId)
                .query(Integer.class).single()).isEqualTo(1);
        mvc.perform(get("/api/v1/projects/" + projectId).with(as("alice")))
                .andExpect(jsonPath("$.environments[0].name").value("staging"))
                .andExpect(jsonPath("$.environments[0].status").value("REQUESTED"));
    }

    @Test
    void parallelDuplicateRequestsCreateExactlyOneWorkflow() throws Exception {
        String slug = createTeam("alice");
        String projectId = registerProject("alice", slug, "payment-service");
        String key = UUID.randomUUID().toString();

        List<Callable<MvcResult>> sameKey = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            sameKey.add(() -> requestEnv("alice", projectId, key, envBody("development", "eu-west-2", "500m")));
        }
        List<Callable<MvcResult>> differentKeys = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            differentKeys.add(() -> requestEnv("alice", projectId, UUID.randomUUID().toString(), envBody("staging", "eu-west-2", "500m")));
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
            List<Integer> same = statuses(pool.invokeAll(sameKey));
            List<Integer> different = statuses(pool.invokeAll(differentKeys));
            assertThat(same).filteredOn(s -> s == 202).hasSize(1);
            assertThat(same).filteredOn(s -> s == 200).hasSize(19);
            assertThat(different).filteredOn(s -> s == 202).hasSize(1);
            assertThat(different).filteredOn(s -> s == 409).hasSize(9);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM provisioning_jobs j JOIN workflows w ON w.id = j.workflow_id WHERE w.project_id = CAST(:p AS uuid)")
                .param("p", projectId).query(Integer.class).single()).isEqualTo(2);
    }

    static List<Integer> statuses(List<Future<MvcResult>> futures) throws Exception {
        List<Integer> result = new ArrayList<>();
        for (Future<MvcResult> f : futures) {
            result.add(f.get().getResponse().getStatus());
        }
        return result;
    }

    @Test
    void productionNeedsMaintainerAndApproval() throws Exception {
        String slug = createTeam("alice");
        String projectId = registerProject("alice", slug, "payment-service");
        String dev = signIn("dave");
        call(put("/api/v1/teams/" + slug + "/members/" + dev), as("alice"), "{\"role\":\"DEVELOPER\"}");

        assertThat(requestEnv("dave", projectId, key(), envBody("production", "eu-west-2", "2")).getResponse().getStatus()).isEqualTo(403);
        assertThat(requestEnv("dave", projectId, key(), envBody("development", "eu-west-2", "250m")).getResponse().getStatus()).isEqualTo(202);

        MvcResult prod = requestEnv("alice", projectId, key(), envBody("production", "eu-west-2", "2"));
        assertThat(prod.getResponse().getStatus()).isEqualTo(202);
        assertThat((Boolean) JsonPath.read(prod.getResponse().getContentAsString(), "$.requiresApproval")).isTrue();
    }

    @Test
    void outsidersCannotSeeOrTouchAnotherTeam() throws Exception {
        String slug = createTeam("alice");
        String projectId = registerProject("alice", slug, "payment-service");
        String workflowId = JsonPath.read(requestEnv("alice", projectId, key(), envBody("staging", "eu-west-2", "1"))
                .getResponse().getContentAsString(), "$.workflowId");
        String environmentId = JsonPath.read(mvc.perform(get("/api/v1/projects/" + projectId).with(as("alice")))
                .andReturn().getResponse().getContentAsString(), "$.environments[0].id");

        mvc.perform(get("/api/v1/teams/" + slug).with(as("mallory"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/projects/" + projectId).with(as("mallory"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/environments/" + environmentId).with(as("mallory"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/workflows/" + workflowId).with(as("mallory"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/teams/" + slug + "/audit-logs").with(as("mallory"))).andExpect(status().isNotFound());
        assertThat(requestEnv("mallory", projectId, key(), envBody("development", "eu-west-2", "1")).getResponse().getStatus()).isEqualTo(404);
        assertThat(call(post("/api/v1/teams/" + slug + "/projects"), as("mallory"), "{\"name\":\"evil-service\",\"runtime\":\"go\"}")
                .getResponse().getStatus()).isEqualTo(404);
        mvc.perform(get("/api/v1/projects").with(as("mallory")))
                .andExpect(jsonPath("$[?(@.team == '" + slug + "')]").isEmpty());

        mvc.perform(get("/api/v1/projects/" + projectId).with(as("root", true))).andExpect(status().isOk());
    }

    @Test
    void invalidRequestsAreRejectedBeforeAnyWorkIsQueued() throws Exception {
        String slug = createTeam("alice");
        String projectId = registerProject("alice", slug, "payment-service");

        mvc.perform(get("/api/v1/me")).andExpect(status().isUnauthorized());
        assertThat(requestEnv("alice", projectId, null, envBody("staging", "eu-west-2", "1")).getResponse().getStatus()).isEqualTo(400);
        assertThat(requestEnv("alice", projectId, key(), envBody("staging", "eu-west-2", "lots")).getResponse().getStatus()).isEqualTo(400);
        assertThat(requestEnv("alice", projectId, key(), envBody("staging", "eu-west-2", "20")).getResponse().getStatus()).isEqualTo(400);
        assertThat(requestEnv("alice", projectId, key(), envBody("staging", "mars-north-1", "1")).getResponse().getStatus()).isEqualTo(400);
        assertThat(requestEnv("alice", projectId, key(), envBody("qa", "eu-west-2", "1")).getResponse().getStatus()).isEqualTo(400);
        assertThat(requestEnv("alice", projectId, key(), envBody("staging", "eu-west-2", "1").replace("\"aws\"", "\"azure\""))
                .getResponse().getStatus()).isEqualTo(422);
        assertThat(requestEnv("alice", projectId, key(), envBody("staging", "eu-west-2", "1").replace("{\"environment\"", "{\"debug\":true,\"environment\""))
                .getResponse().getStatus()).isEqualTo(400);
        assertThat(call(post("/api/v1/teams/" + slug + "/projects"), as("alice"), "{\"name\":\"legacy\",\"runtime\":\"cobol\"}")
                .getResponse().getStatus()).isEqualTo(400);
        assertThat(call(post("/api/v1/teams/" + slug + "/projects"), as("alice"), "{\"name\":\"Bad_Name\",\"runtime\":\"go\"}")
                .getResponse().getStatus()).isEqualTo(400);

        assertThat(jdbc.sql("SELECT count(*) FROM workflows WHERE project_id = CAST(:p AS uuid)").param("p", projectId)
                .query(Integer.class).single()).isZero();
    }

    @Test
    void workflowStatusStreamsOverServerSentEvents() throws Exception {
        String slug = createTeam("alice");
        String projectId = registerProject("alice", slug, "payment-service");
        String workflowId = JsonPath.read(requestEnv("alice", projectId, key(), envBody("staging", "eu-west-2", "1"))
                .getResponse().getContentAsString(), "$.workflowId");
        jdbc.sql("UPDATE workflows SET status = 'SUCCEEDED', updated_at = now() WHERE id = CAST(:id AS uuid)").param("id", workflowId).update();

        MvcResult started = mvc.perform(get("/api/v1/workflows/" + workflowId + "/events").with(as("alice")))
                .andExpect(request().asyncStarted()).andReturn();
        String body = mvc.perform(asyncDispatch(started)).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("event:status").contains("\"status\":\"SUCCEEDED\"");

        mvc.perform(get("/api/v1/workflows/" + workflowId + "/events").with(as("mallory"))).andExpect(status().isNotFound());
    }

    @Test
    void auditTrailIsPaginatedAndAppendOnly() throws Exception {
        String slug = createTeam("alice");
        registerProject("alice", slug, "service-one");
        registerProject("alice", slug, "service-two");

        MvcResult first = mvc.perform(get("/api/v1/teams/" + slug + "/audit-logs?limit=2").with(as("alice")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].action").value("PROJECT_REGISTERED"))
                .andExpect(jsonPath("$.items.length()").value(2)).andReturn();
        Number cursor = JsonPath.read(first.getResponse().getContentAsString(), "$.nextCursor");
        mvc.perform(get("/api/v1/teams/" + slug + "/audit-logs?limit=2&before=" + cursor).with(as("alice")))
                .andExpect(jsonPath("$.items[0].action").value("TEAM_CREATED"))
                .andExpect(jsonPath("$.nextCursor").value(nullValue()));

        assertThatThrownBy(() -> jdbc.sql("UPDATE audit_logs SET action = 'TAMPERED'").update()).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM audit_logs").update()).hasMessageContaining("append-only");
    }

    @Test
    void aWorkspaceCanNeverHaveTwoActiveJobs() throws Exception {
        String slug = createTeam("alice");
        String projectId = registerProject("alice", slug, "payment-service");
        String workflowId = JsonPath.read(requestEnv("alice", projectId, key(), envBody("staging", "eu-west-2", "1"))
                .getResponse().getContentAsString(), "$.workflowId");
        jdbc.sql("""
                        INSERT INTO workflows (type, status, team_id, project_id, environment_id, requested_by, idempotency_key, request_hash)
                        SELECT 'PROVISION_ENVIRONMENT', 'PENDING', team_id, project_id, environment_id, requested_by, 'second', 'x'
                        FROM workflows WHERE id = CAST(:w AS uuid)
                        """).param("w", workflowId).update();
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO provisioning_jobs (workflow_id, workspace_id, status, requires_approval)
                        SELECT (SELECT id FROM workflows WHERE idempotency_key = 'second' AND project_id = CAST(:p AS uuid)), workspace_id, 'QUEUED', false
                        FROM provisioning_jobs WHERE workflow_id = CAST(:w AS uuid)
                        """).param("w", workflowId).param("p", projectId).update())
                .hasMessageContaining("provisioning_jobs_one_active_per_workspace");
    }

    @Test
    void catalogIsCacheableAndHealthIsPublic() throws Exception {
        mvc.perform(get("/api/v1/catalog").with(as("alice")))
                .andExpect(status().isOk()).andExpect(header().string("ETag", "\"catalog-v1\""))
                .andExpect(jsonPath("$.clouds[?(@.id == 'aws')].available").value(true));
        mvc.perform(get("/api/v1/catalog").with(as("alice")).header("If-None-Match", "\"catalog-v1\""))
                .andExpect(status().isNotModified());
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void apiLogsNeverContainUserDetails(CapturedOutput output) throws Exception {
        String owner = unique("logowner");
        String member = unique("logmember");
        String outsider = unique("logoutsider");
        signIn(owner);
        String memberEmail = signIn(member);
        String team = createTeam(owner);
        call(put("/api/v1/teams/" + team + "/members/" + memberEmail), as(owner), "{\"role\":\"DEVELOPER\"}");
        call(put("/api/v1/teams/" + team + "/members/missing-" + memberEmail), as(owner), "{\"role\":\"DEVELOPER\"}");
        call(post("/api/v1/teams"), as(owner), "{\"slug\":\"" + team + "\",\"name\":\"Payments\"}");
        call(get("/api/v1/teams/" + team), as(outsider), null);
        String project = registerProject(owner, team, unique("svc"));
        requestEnv(owner, project, key(), envBody("staging", "eu-west-2", "1"));
        call(post("/api/v1/teams/" + team + "/projects"), as(member), "{\"unknown\":true}");
        call(get("/api/v1/teams/" + team + "/audit-logs"), as(owner), null);
        assertThat(output.getAll()).doesNotContain(owner, member, outsider, memberEmail);
    }
}
