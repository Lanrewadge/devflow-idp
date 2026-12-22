package com.devflow.deployer;

import static org.assertj.core.api.Assertions.assertThat;

import com.devflow.deployer.RolloutStatus.State;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RolloutStatusTest {

    static Map<String, Object> rollout(String image, Map<String, Object> status) {
        Map<String, Object> s = new LinkedHashMap<>(status);
        s.putIfAbsent("observedGeneration", "4");
        return Map.of("metadata", Map.of("generation", 4),
                "spec", Map.of("template", Map.of("spec", Map.of("containers", List.of(Map.of("name", "app", "image", image))))),
                "status", s);
    }

    @Test
    void waitsUntilArgoCdHasSyncedTheNewImage() {
        assertThat(RolloutStatus.of(Optional.empty(), "app:v2").state()).isEqualTo(State.WAITING);
        assertThat(RolloutStatus.of(Optional.of(rollout("app:v1", Map.of("phase", "Healthy"))), "app:v2").state()).isEqualTo(State.WAITING);
        assertThat(RolloutStatus.of(Optional.of(rollout("app:v2", Map.of("phase", "Healthy", "observedGeneration", "3"))), "app:v2").state())
                .as("controller has not seen the new spec yet").isEqualTo(State.PROGRESSING);
    }

    @Test
    void healthyOnlyWhenTheNewReplicaSetIsStable() {
        RolloutStatus canary = RolloutStatus.of(Optional.of(rollout("app:v2", Map.of("phase", "Paused", "currentStepIndex", 1,
                "message", "CanaryPauseStep", "stableRS", "aaa", "currentPodHash", "bbb"))), "app:v2");
        assertThat(canary.state()).isEqualTo(State.PROGRESSING);
        assertThat(canary.message()).isEqualTo("Paused (step 1): CanaryPauseStep");
        assertThat(RolloutStatus.of(Optional.of(rollout("app:v2", Map.of("phase", "Healthy", "stableRS", "aaa", "currentPodHash", "bbb"))), "app:v2").state())
                .isEqualTo(State.PROGRESSING);
        assertThat(RolloutStatus.of(Optional.of(rollout("app:v2", Map.of("phase", "Healthy", "stableRS", "bbb", "currentPodHash", "bbb",
                "availableReplicas", 2))), "app:v2")).isEqualTo(new RolloutStatus(State.HEALTHY, "Healthy: 2 replicas available"));
    }

    @Test
    void anAbortedOrDegradedRolloutFailsTheRelease() {
        RolloutStatus aborted = RolloutStatus.of(Optional.of(rollout("app:v2", Map.of("phase", "Degraded", "abort", true,
                "message", "RolloutAborted: Rollout aborted update to revision 2: ProgressDeadlineExceeded"))), "app:v2");
        assertThat(aborted.state()).isEqualTo(State.DEGRADED);
        assertThat(aborted.message()).contains("ProgressDeadlineExceeded");
    }

    @Test
    void recoveryIgnoresTheLeftoverAbortFlag() {
        Map<String, Object> restored = rollout("app:v1", Map.of("phase", "Degraded", "abort", true, "stableRS", "aaa", "currentPodHash", "aaa",
                "availableReplicas", 2));
        assertThat(RolloutStatus.recovered(Optional.of(restored), "app:v1")).isTrue();
        assertThat(RolloutStatus.recovered(Optional.of(restored), "app:v2")).isFalse();
        assertThat(RolloutStatus.recovered(Optional.empty(), "app:v1")).isFalse();
    }
}
