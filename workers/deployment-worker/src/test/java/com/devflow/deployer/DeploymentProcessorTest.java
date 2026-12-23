package com.devflow.deployer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** Runs releases against a real Git repository; the fake cluster runs whatever image the checked-out values.yaml names, as Argo CD would. */
class DeploymentProcessorTest {

    @TempDir
    Path temp;

    DeployerProperties props;
    GitOpsRepository git;
    List<DeploymentEvent> published = new ArrayList<>();
    Set<String> brokenImages = ConcurrentHashMap.newKeySet();
    DeploymentProcessor processor;

    @BeforeEach
    void setUp() throws Exception {
        Path remote = temp.resolve("gitops.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(remote.toFile()).call().close();
        try (Git seed = Git.cloneRepository().setURI(remote.toUri().toString()).setDirectory(temp.resolve("seed").toFile()).call()) {
            Files.writeString(temp.resolve("seed/README.md"), "GitOps\n");
            seed.add().addFilepattern(".").call();
            seed.commit().setMessage("Seed").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
            seed.push().setRefSpecs(new RefSpec("HEAD:refs/heads/main")).call();
        }
        props = new DeployerProperties("eu-west-2", "", "jobs", "events", remote.toUri().toString(), "main", "devflow", "",
                temp.resolve("work"), "https://unused", temp, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofMillis(10), 3,
                Duration.ofSeconds(1));
        git = new GitOpsRepository(props);
        JsonMapper json = JsonMapper.builder().build();
        EventPublisher events = new EventPublisher(null, props, json) {
            @Override
            public void publish(DeploymentEvent event) {
                published.add(event);
            }
        };
        KubernetesApi cluster = new KubernetesApi(props, json) {
            @Override
            public Optional<Map<String, Object>> rollout(String namespace, String name) {
                Path values = props.workDir().resolve("apps/payments/payment-service/staging/values.yaml");
                if (!Files.exists(values)) {
                    return Optional.empty();
                }
                try {
                    String image = DeploymentProcessor.imageOf(Files.readString(values));
                    boolean broken = brokenImages.contains(image);
                    return Optional.of(RolloutStatusTest.rollout(image, broken
                            ? Map.of("phase", "Degraded", "abort", true, "message", "RolloutAborted: ProgressDeadlineExceeded", "stableRS", "old", "currentPodHash", "new")
                            : Map.of("phase", "Healthy", "stableRS", "s-" + image, "currentPodHash", "s-" + image, "availableReplicas", 2)));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
        processor = new DeploymentProcessor(git, cluster, events, props, json);
    }

    DeploymentJob job(String id, String image) {
        DeploymentJob base = HelmValuesTest.job("CANARY", HelmValuesTest.workload(), Map.of("hostname", "h.devflow.internal", "database_endpoint", "db:5432"));
        return new DeploymentJob(base.messageId(), id, base.workflowId(), base.team(), base.project(), base.environment(), base.namespace(),
                base.application(), image, base.strategy(), base.replicas(), base.cpuMillicores(), base.memoryMib(), base.workloadVersion(),
                base.workload(), base.outputs(), "DEPLOY", null, null, null);
    }

    List<String> types() {
        return published.stream().map(DeploymentEvent::type).toList();
    }

    String deployedImage() throws Exception {
        return DeploymentProcessor.imageOf(Files.readString(props.workDir().resolve("apps/payments/payment-service/staging/values.yaml")));
    }

    int commits() throws Exception {
        try (Git g = Git.open(props.workDir().toFile())) {
            int n = 0;
            for (RevCommit ignored : g.log().call()) {
                n++;
            }
            return n;
        }
    }

    @Test
    void aHealthyReleaseIsCommittedOnceAndSucceeds() throws Exception {
        processor.process(job("d-1", "registry/app:v1"), 1);
        assertThat(types()).containsSubsequence("STARTED", "COMMITTED", "SUCCEEDED");
        assertThat(deployedImage()).isEqualTo("registry/app:v1");
        assertThat(Files.readString(props.workDir().resolve("apps/payments/payment-service/staging/config.json"))).contains("\"namespace\" : \"payments-staging\"");
        int after = commits();

        processor.process(job("d-1", "registry/app:v1"), 2);
        assertThat(commits()).as("a redelivered message reuses the commit").isEqualTo(after);
        assertThat(published.getLast().type()).isEqualTo("SUCCEEDED");
    }

    @Test
    void aFailedReleaseIsRevertedToThePreviousValues() throws Exception {
        processor.process(job("d-1", "registry/app:v1"), 1);
        brokenImages.add("registry/app:v2");
        published.clear();

        processor.process(job("d-2", "registry/app:v2"), 1);
        DeploymentEvent rolledBack = published.getLast();
        assertThat(rolledBack.type()).isEqualTo("ROLLED_BACK");
        assertThat(rolledBack.error()).contains("ProgressDeadlineExceeded");
        assertThat(rolledBack.message()).isEqualTo("Restored registry/app:v1");
        assertThat(rolledBack.revertCommit()).isNotBlank().isNotEqualTo(rolledBack.gitCommit());
        assertThat(deployedImage()).isEqualTo("registry/app:v1");
        int after = commits();

        published.clear();
        processor.process(job("d-2", "registry/app:v2"), 2);
        assertThat(commits()).as("a rerun after the revert does not deploy the bad image again").isEqualTo(after);
        assertThat(published.getLast().type()).isEqualTo("ROLLED_BACK");
        assertThat(published.getLast().revertCommit()).isEqualTo(rolledBack.revertCommit());
    }

    @Test
    void aFailedFirstReleaseIsRemoved() throws Exception {
        brokenImages.add("registry/app:v1");
        processor.process(job("d-1", "registry/app:v1"), 1);
        assertThat(published.getLast().type()).isEqualTo("ROLLED_BACK");
        assertThat(published.getLast().message()).startsWith("Removed the release");
        assertThat(props.workDir().resolve("apps/payments/payment-service/staging")).doesNotExist();
    }

    @Test
    void aWorkloadThatNeedsAMissingOutputFailsBeforeAnyCommit() throws Exception {
        DeploymentJob base = job("d-1", "registry/app:v1");
        DeploymentJob noDatabase = new DeploymentJob(base.messageId(), base.deploymentId(), base.workflowId(), base.team(), base.project(),
                base.environment(), base.namespace(), base.application(), base.image(), base.strategy(), base.replicas(), base.cpuMillicores(),
                base.memoryMib(), base.workloadVersion(), Map.of("ports", List.of(), "resources", Map.of("db", "postgres"),
                "variables", Map.of("DB", "${resources.db.host}")), Map.of(), "DEPLOY", null, null, null);
        assertThatThrownBy(() -> processor.process(noDatabase, 1)).isInstanceOf(DeploymentFailedException.class);
        assertThat(commits()).as("only the seed commit").isEqualTo(1);
    }
}
