package com.devflow.deployer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Turns a normalised Score workload plus the environment's Terraform outputs into values for the workload Helm chart. */
public final class HelmValues {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$?\\$\\{([^}]*)}");
    private static final Map<String, String> STRATEGIES = Map.of("ROLLING", "rolling", "CANARY", "canary", "BLUE_GREEN", "blueGreen");

    private HelmValues() {
    }

    public static Map<String, Object> render(DeploymentJob job) {
        Map<String, Object> workload = job.workload();
        Map<String, String> resources = stringMap(workload.get("resources"));
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("app", job.project());
        values.put("team", job.team());
        values.put("environment", job.environment());
        values.put("deploymentId", job.deploymentId());
        values.put("workloadVersion", job.workloadVersion());
        values.put("image", job.image());
        String strategy = STRATEGIES.get(job.strategy());
        if (strategy == null) {
            throw new DeploymentFailedException("Unknown strategy " + job.strategy());
        }
        values.put("strategy", strategy);
        values.put("replicas", job.replicas());

        List<Map<String, Object>> ports = new ArrayList<>();
        Set<Object> containerPorts = new LinkedHashSet<>();
        for (Object item : (List<?>) workload.get("ports")) {
            Map<String, Object> port = map(item);
            ports.add(Map.of("name", port.get("name"), "port", port.get("port"), "targetPort", port.get("targetPort")));
            containerPorts.add(port.get("targetPort"));
        }
        values.put("ports", ports);
        values.put("containerPorts", List.copyOf(containerPorts));

        List<Map<String, String>> env = new ArrayList<>();
        stringMap(workload.get("variables")).forEach((name, value) -> env.add(Map.of("name", name, "value", resolve(value, job, resources))));
        values.put("env", env);

        Map<String, Object> limits = workload.get("limits") instanceof Map<?, ?> l ? map(l)
                : Map.of("cpuMillicores", job.cpuMillicores(), "memoryMib", job.memoryMib());
        Map<String, Object> requests = workload.get("requests") instanceof Map<?, ?> r ? map(r) : limits;
        values.put("resources", Map.of("requests", quantity(requests), "limits", quantity(limits)));
        values.put("readinessProbe", workload.get("readinessProbe"));
        values.put("livenessProbe", workload.get("livenessProbe"));
        return values;
    }

    // ${resources.<name>.<output>} comes from Terraform outputs; $${...} is Score's escape for a literal ${...}
    static String resolve(String value, DeploymentJob job, Map<String, String> resources) {
        Matcher m = PLACEHOLDER.matcher(value);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String replacement = m.group().startsWith("$$") ? m.group().substring(1) : lookup(m.group(1), job, resources);
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String lookup(String reference, DeploymentJob job, Map<String, String> resources) {
        if (reference.equals("metadata.name")) {
            return job.project();
        }
        String[] parts = reference.split("\\.");
        String type = parts.length == 3 && parts[0].equals("resources") ? resources.get(parts[1]) : null;
        if (type == null) {
            throw new DeploymentFailedException("score.yaml references ${" + reference + "}, which no declared resource provides");
        }
        Map<String, Object> outputs = job.outputs() == null ? Map.of() : job.outputs();
        if (type.equals("dns") && parts[2].equals("host")) {
            return required(outputs, "hostname", reference);
        }
        if (type.equals("postgres")) {
            String endpoint = required(outputs, "database_endpoint", reference);
            int colon = endpoint.lastIndexOf(':');
            return switch (parts[2]) {
                case "host" -> colon > 0 ? endpoint.substring(0, colon) : endpoint;
                case "port" -> colon > 0 ? endpoint.substring(colon + 1) : "5432";
                case "name" -> job.project().replace('-', '_');
                default -> throw new DeploymentFailedException("postgres resources have no output " + parts[2]);
            };
        }
        throw new DeploymentFailedException(type + " resources have no output " + parts[2]);
    }

    private static String required(Map<String, Object> outputs, String key, String reference) {
        Object value = outputs.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new DeploymentFailedException("${" + reference + "} needs the environment output " + key
                    + ", which this environment does not have (was the resource skipped on this target?)");
        }
        return String.valueOf(value);
    }

    private static Map<String, String> quantity(Map<String, Object> q) {
        return Map.of("cpu", q.get("cpuMillicores") + "m", "memory", q.get("memoryMib") + "Mi");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static Map<String, String> stringMap(Object value) {
        Map<String, String> result = new LinkedHashMap<>();
        map(value).forEach((k, v) -> result.put(k, String.valueOf(v)));
        return result;
    }
}
