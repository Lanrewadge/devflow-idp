package com.devflow.deployer;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.eclipse.jgit.revwalk.RevCommit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;

/** One release: commit Helm values, watch the Rollout, commit the previous values back on failure; commit trailers make reruns safe. */
@Component
public class DeploymentProcessor {

    static final String DEPLOY_TRAILER = "Deploy-Id: ";
    static final String ROLLBACK_TRAILER = "Rollback-Of: ";
    static final String REASON_TRAILER = "Reason: ";
    private static final Logger log = LoggerFactory.getLogger(DeploymentProcessor.class);
    private static final YAMLMapper YAML = YAMLMapper.builder().disable(YAMLWriteFeature.WRITE_DOC_START_MARKER).build();

    private final GitOpsRepository git;
    private final KubernetesApi kubernetes;
    private final EventPublisher events;
    private final DeployerProperties props;
    private final JsonMapper json;

    public DeploymentProcessor(GitOpsRepository git, KubernetesApi kubernetes, EventPublisher events, DeployerProperties props, JsonMapper json) {
        this.git = git;
        this.kubernetes = kubernetes;
        this.events = events;
        this.props = props;
        this.json = json;
    }

    public void process(DeploymentJob job, int attempt) {
        events.publish(DeploymentEvent.of(job.deploymentId(), "STARTED", attempt,
                "Rendering Helm values from score.yaml version " + job.workloadVersion()));
        String values = job.directory() + "/values.yaml";

        Optional<RevCommit> earlierRollback = git.find(ROLLBACK_TRAILER + job.deploymentId());
        if (earlierRollback.isPresent()) {
            RevCommit revert = earlierRollback.get();
            String reason = trailer(revert, REASON_TRAILER).orElse("Rolled back");
            Optional<String> restored = git.find(DEPLOY_TRAILER + job.deploymentId())
                    .flatMap(c -> git.beforeCommit(c.getName(), values)).map(DeploymentProcessor::imageOf);
            finishRollback(job, attempt, trailer(revert, "Reverts: ").orElse(null), revert.getName(), reason, restored);
            return;
        }

        Map<String, Object> helmValues = HelmValues.render(job);
        String commit = git.find(DEPLOY_TRAILER + job.deploymentId()).map(RevCommit::getName)
                .orElseGet(() -> git.commit(deployMessage(job), root -> GitOpsRepository.write(root, Map.of(
                        values, YAML.writeValueAsString(helmValues),
                        job.directory() + "/config.json", json.writerWithDefaultPrettyPrinter().writeValueAsString(config(job))))));
        events.publish(DeploymentEvent.of(job.deploymentId(), "COMMITTED", attempt, "Committed " + shortId(commit) + " to the GitOps repository")
                .withCommits(commit, null));

        RolloutStatus outcome = await(job, attempt);
        if (outcome.state() == RolloutStatus.State.HEALTHY) {
            events.publish(DeploymentEvent.of(job.deploymentId(), "SUCCEEDED", attempt, outcome.message() + " on " + job.image())
                    .withCommits(commit, null));
            return;
        }
        String reason = outcome.message().replaceAll("\\s+", " ").trim();
        log.warn("Deployment {} of {} failed, rolling back: {}", job.deploymentId(), job.image(), reason);
        Optional<String> previous = git.beforeCommit(commit, values);
        String revert = git.commit(rollbackMessage(job, commit, reason), root -> previous.ifPresentOrElse(
                content -> GitOpsRepository.write(root, Map.of(values, content)),
                () -> GitOpsRepository.delete(root, job.directory())));
        events.publish(DeploymentEvent.of(job.deploymentId(), "PROGRESS", attempt, "Rolling back with " + shortId(revert) + ": " + reason));
        finishRollback(job, attempt, commit, revert, reason, previous.map(DeploymentProcessor::imageOf));
    }

    private RolloutStatus await(DeploymentJob job, int attempt) {
        Instant deadline = Instant.now().plus(props.rolloutTimeout());
        String reported = "";
        RolloutStatus status = new RolloutStatus(RolloutStatus.State.WAITING, "Waiting for Argo CD");
        while (Instant.now().isBefore(deadline)) {
            status = RolloutStatus.of(kubernetes.rollout(job.namespace(), job.project()), job.image());
            if (status.state() == RolloutStatus.State.HEALTHY || status.state() == RolloutStatus.State.DEGRADED) {
                return status;
            }
            if (!status.message().equals(reported)) {
                events.publish(DeploymentEvent.of(job.deploymentId(), "PROGRESS", attempt, status.message()));
                reported = status.message();
            }
            pause();
        }
        return new RolloutStatus(RolloutStatus.State.DEGRADED, "Not healthy within " + props.rolloutTimeout().toSeconds() + "s: " + status.message());
    }

    private void finishRollback(DeploymentJob job, int attempt, String commit, String revert, String reason, Optional<String> restoredImage) {
        Instant deadline = Instant.now().plus(props.recoveryTimeout());
        while (Instant.now().isBefore(deadline)) {
            Optional<Map<String, Object>> rollout = kubernetes.rollout(job.namespace(), job.project());
            boolean recovered = restoredImage.map(image -> RolloutStatus.recovered(rollout, image)).orElse(rollout.isEmpty());
            if (recovered) {
                String restored = restoredImage.map(i -> "Restored " + i).orElse("Removed the release: nothing was running before it");
                events.publish(DeploymentEvent.of(job.deploymentId(), "ROLLED_BACK", attempt, restored).withError(reason).withCommits(commit, revert));
                return;
            }
            pause();
        }
        throw new DeploymentFailedException("Rolled back in Git (" + shortId(revert) + ") but the cluster did not recover within "
                + props.recoveryTimeout().toSeconds() + "s; original failure: " + reason);
    }

    private static Map<String, Object> config(DeploymentJob job) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("team", job.team());
        config.put("project", job.project());
        config.put("environment", job.environment());
        config.put("namespace", job.namespace());
        config.put("application", job.application());
        return config;
    }

    private static String deployMessage(DeploymentJob job) {
        return "Deploy " + job.project() + " " + job.image().substring(job.image().lastIndexOf('/') + 1) + " to " + job.environment() + "\n\n"
                + "Image: " + job.image() + "\n"
                + "Strategy: " + job.strategy() + "\n"
                + "Workload-Version: " + job.workloadVersion() + "\n"
                + DEPLOY_TRAILER + job.deploymentId() + "\n";
    }

    private static String rollbackMessage(DeploymentJob job, String commit, String reason) {
        return "Roll back " + job.project() + " in " + job.environment() + "\n\n"
                + "Reverts: " + commit + "\n"
                + REASON_TRAILER + reason + "\n"
                + ROLLBACK_TRAILER + job.deploymentId() + "\n";
    }

    static Optional<String> trailer(RevCommit commit, String prefix) {
        return commit.getFullMessage().lines().filter(l -> l.startsWith(prefix)).map(l -> l.substring(prefix.length())).findFirst();
    }

    @SuppressWarnings("unchecked")
    static String imageOf(String valuesYaml) {
        return String.valueOf(YAML.readValue(valuesYaml, Map.class).get("image"));
    }

    private static String shortId(String commit) {
        return commit == null ? "" : commit.substring(0, Math.min(7, commit.length()));
    }

    private void pause() {
        try {
            Thread.sleep(props.pollInterval());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while watching the Rollout", e);
        }
    }
}
