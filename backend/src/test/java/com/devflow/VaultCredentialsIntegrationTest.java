package com.devflow;

import static com.devflow.DevflowApiIntegrationTest.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import org.testcontainers.vault.VaultContainer;

/** The control plane on Vault-issued Postgres users, configured by the same script docker compose runs. */
@SpringBootTest(properties = {"devflow.messaging.enabled=false", "devflow.temporal.worker-enabled=false",
        "devflow.temporal.drift.schedule-enabled=false", "devflow.vault.revoke-grace=PT1S"})
@AutoConfigureMockMvc
class VaultCredentialsIntegrationTest {

    static final Network NETWORK = Network.newNetwork();
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
            .withNetwork(NETWORK).withNetworkAliases("db").withDatabaseName("devflow")
            .withCopyFileToContainer(MountableFile.forHostPath("../docker/postgres/control-plane-roles.sql"), "/docker-entrypoint-initdb.d/10-roles.sql")
            .withCommand("postgres", "-c", "fsync=off", "-c", "createrole_self_grant=set,inherit");
    static final VaultContainer<?> VAULT = new VaultContainer<>(DockerImageName.parse("hashicorp/vault:2.2.3"))
            .withVaultToken("root-local-only").withNetwork(NETWORK)
            .withCopyFileToContainer(MountableFile.forHostPath("../infrastructure/vault"), "/scripts");
    static final Path APPROLE;

    static {
        POSTGRES.start();
        VAULT.start();
        try {
            Container.ExecResult configured = VAULT.execInContainer("sh", "-c", "VAULT_ADDR=http://127.0.0.1:8200 VAULT_TOKEN=root-local-only "
                    + "CONTROL_PLANE_DB=db:5432/devflow BOOTSTRAP_PASSWORD=vault-bootstrap-local-only APPROLE_DIR=/tmp/approle "
                    + "sh /scripts/configure-control-plane.sh");
            assertThat(configured.getExitCode()).as(configured.getStderr()).isZero();
            APPROLE = Files.createTempDirectory("devflow-approle");
            VAULT.copyFileFromContainer("/tmp/approle/devflow-api/role-id", APPROLE.resolve("role-id").toString());
            VAULT.copyFileFromContainer("/tmp/approle/devflow-api/secret-id", APPROLE.resolve("secret-id").toString());
        } catch (Exception e) {
            throw new IllegalStateException("Vault setup failed", e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("devflow.vault.enabled", () -> "true");
        registry.add("devflow.vault.address", VAULT::getHttpHostAddress);
        registry.add("devflow.vault.role-id-file", () -> APPROLE.resolve("role-id").toString());
        registry.add("devflow.vault.secret-id-file", () -> APPROLE.resolve("secret-id").toString());
    }

    @Autowired
    MockMvc mvc;

    static boolean roleExists(String name) throws Exception {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             ResultSet rs = c.createStatement().executeQuery("SELECT count(*) FROM pg_roles WHERE rolname = '" + name.replace("'", "''") + "'")) {
            rs.next();
            return rs.getInt(1) == 1;
        }
    }

    static String owner(String table) throws Exception {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             ResultSet rs = c.createStatement().executeQuery("SELECT tableowner FROM pg_tables WHERE tablename = '" + table + "'")) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    void theApiRunsOnShortLivedUsersAndRotatesWithoutDowntime() throws Exception {
        mvc.perform(get("/api/v1/admin/database-credentials").with(as("alice"))).andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(403));
        String before = mvc.perform(get("/api/v1/admin/database-credentials").with(as("root", true))).andReturn().getResponse().getContentAsString();
        String first = JsonPath.read(before, "$.username");
        assertThat(first).startsWith("v-approle-devflow-");
        assertThat(before).doesNotContain("password");
        assertThat(owner("workflows")).as("migrations ran as the owner role, not the short-lived user").isEqualTo("devflow_owner");
        assertThat(mvc.perform(get("/api/v1/me").with(as("alice"))).andReturn().getResponse().getStatus()).isEqualTo(200);

        String rotated = mvc.perform(post("/api/v1/admin/database-credentials/rotate").with(as("root", true))).andReturn().getResponse().getContentAsString();
        String second = JsonPath.read(rotated, "$.username");
        assertThat(second).isNotEqualTo(first).startsWith("v-approle-devflow-");
        assertThat((Integer) JsonPath.read(rotated, "$.rotations")).isEqualTo(1);
        for (int i = 0; i < 20; i++) {
            assertThat(mvc.perform(get("/api/v1/me").with(as("alice"))).andReturn().getResponse().getStatus()).as("no request fails during rotation").isEqualTo(200);
        }

        Instant deadline = Instant.now().plusSeconds(15);
        while (roleExists(first) && Instant.now().isBefore(deadline)) {
            Thread.sleep(250);
        }
        assertThat(roleExists(first)).as("Vault dropped the old user after the grace period").isFalse();
        assertThat(roleExists(second)).isTrue();
        assertThat(mvc.perform(get("/api/v1/me").with(as("bob"))).andReturn().getResponse().getStatus()).isEqualTo(200);
    }
}
