package com.devflow.deployer;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Reads an Argo Rollout and decides whether the release with the given image is waiting, progressing, healthy or degraded. */
public record RolloutStatus(State state, String message) {

    public enum State { WAITING, PROGRESSING, HEALTHY, DEGRADED }

    public static RolloutStatus of(Optional<Map<String, Object>> rollout, String image) {
        if (rollout.isEmpty()) {
            return new RolloutStatus(State.WAITING, "Waiting for Argo CD to create the Rollout");
        }
        Map<String, Object> r = rollout.get();
        Map<String, Object> spec = map(r.get("spec"));
        Map<String, Object> status = map(r.get("status"));
        List<?> containers = (List<?>) map(map(map(spec.get("template")).get("spec"))).getOrDefault("containers", List.of());
        Object specImage = containers.isEmpty() ? null : map(containers.getFirst()).get("image");
        if (!image.equals(specImage)) {
            return new RolloutStatus(State.WAITING, "Waiting for Argo CD to sync " + image + " (cluster has " + specImage + ")");
        }
        if (!Objects.equals(String.valueOf(map(r.get("metadata")).get("generation")), String.valueOf(status.get("observedGeneration")))) {
            return new RolloutStatus(State.PROGRESSING, "Waiting for the Rollout controller to observe the new spec");
        }
        String phase = String.valueOf(status.getOrDefault("phase", "Unknown"));
        String message = status.get("message") == null ? "" : String.valueOf(status.get("message"));
        if (Boolean.TRUE.equals(status.get("abort")) || phase.equals("Degraded")) {
            return new RolloutStatus(State.DEGRADED, message.isBlank() ? "Rollout " + phase.toLowerCase() : message);
        }
        if (phase.equals("Healthy") && status.get("stableRS") != null && status.get("stableRS").equals(status.get("currentPodHash"))) {
            return new RolloutStatus(State.HEALTHY, "Healthy: " + status.getOrDefault("availableReplicas", 0) + " replicas available");
        }
        String step = status.get("currentStepIndex") == null ? "" : " (step " + status.get("currentStepIndex") + ")";
        return new RolloutStatus(State.PROGRESSING, phase + step + (message.isBlank() ? "" : ": " + message));
    }

    /** After a revert: the Rollout runs the given image on its stable ReplicaSet again, whatever the leftover abort flag says. */
    public static boolean recovered(Optional<Map<String, Object>> rollout, String image) {
        if (rollout.isEmpty()) {
            return false;
        }
        Map<String, Object> r = rollout.get();
        Map<String, Object> status = map(r.get("status"));
        List<?> containers = (List<?>) map(map(map(map(r.get("spec")).get("template")).get("spec"))).getOrDefault("containers", List.of());
        boolean specMatches = !containers.isEmpty() && image.equals(map(containers.getFirst()).get("image"));
        boolean observed = Objects.equals(String.valueOf(map(r.get("metadata")).get("generation")), String.valueOf(status.get("observedGeneration")));
        boolean onStable = status.get("stableRS") != null && status.get("stableRS").equals(status.get("currentPodHash"));
        boolean available = status.get("availableReplicas") instanceof Number n && n.intValue() > 0;
        return specMatches && observed && onStable && available;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }
}
