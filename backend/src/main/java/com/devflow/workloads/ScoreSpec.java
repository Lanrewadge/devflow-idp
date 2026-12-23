package com.devflow.workloads;

import com.devflow.common.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** The subset of Score (score.dev/v1b1) DevFlow can deploy, parsed into a normalised spec the deployment worker turns into Helm values. */
public final class ScoreSpec {

    public static final String API_VERSION = "score.dev/v1b1";
    private static final YAMLMapper YAML = YAMLMapper.builder().build();
    private static final Pattern CPU = Pattern.compile("^(\\d{1,5})m$|^(\\d{1,2}(?:\\.\\d{1,3})?)$");
    private static final Pattern MEMORY = Pattern.compile("^(\\d{1,6})(Mi|Gi)$");
    private static final Pattern PLACEHOLDER = Pattern.compile("(?<!\\$)\\$\\{([^}]*)}");
    private static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9-]{0,62}$");
    private static final Pattern VARIABLE = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,127}$");
    private static final Map<String, Set<String>> RESOURCE_OUTPUTS = Map.of(
            "dns", Set.of("host"),
            "postgres", Set.of("host", "port", "name", "username", "password"));
    private static final Set<String> TOP_LEVEL = Set.of("apiVersion", "metadata", "containers", "service", "resources");
    private static final Set<String> CONTAINER = Set.of("image", "variables", "resources", "readinessProbe", "livenessProbe");

    private ScoreSpec() {
    }

    /** Returns the normalised spec, or throws 422 with every problem found. */
    public static Map<String, Object> parse(String source, String projectName, String databaseEngine) {
        Map<String, Object> score = readYaml(source);
        List<String> errors = new ArrayList<>();
        unknownKeys(score, TOP_LEVEL, "", errors);
        if (!API_VERSION.equals(score.get("apiVersion"))) {
            errors.add("apiVersion must be " + API_VERSION);
        }
        Object name = map(score.get("metadata")).get("name");
        if (!projectName.equals(name)) {
            errors.add("metadata.name must be the project name (" + projectName + ")");
        }

        Map<String, Object> declared = map(score.get("resources"));
        Map<String, String> resources = new LinkedHashMap<>();
        declared.forEach((key, value) -> {
            String type = String.valueOf(map(value).get("type"));
            if (!NAME.matcher(key).matches()) {
                errors.add("resources." + key + ": names must be lowercase letters, digits and dashes");
            } else if (!RESOURCE_OUTPUTS.containsKey(type)) {
                errors.add("resources." + key + ".type " + type + " is not supported (supported: dns, postgres)");
            } else if (type.equals("postgres") && !"postgresql".equals(databaseEngine)) {
                errors.add("resources." + key + ": a postgres resource needs a project registered with database postgresql");
            } else {
                resources.put(key, type);
            }
        });

        List<Map<String, Object>> ports = new ArrayList<>();
        map(map(score.get("service")).get("ports")).forEach((key, value) -> {
            Map<String, Object> port = map(value);
            Integer number = port(port.get("port"));
            Integer target = port.containsKey("targetPort") ? port(port.get("targetPort")) : number;
            if (!NAME.matcher(key).matches() || key.length() > 15) {
                errors.add("service.ports." + key + ": names must be lowercase, at most 15 characters");
            } else if (number == null || target == null) {
                errors.add("service.ports." + key + ": port and targetPort must be between 1 and 65535");
            } else {
                ports.add(Map.of("name", key, "port", number, "targetPort", target));
            }
        });
        if (ports.isEmpty()) {
            errors.add("service.ports must declare at least one port");
        }

        Map<String, Object> containers = map(score.get("containers"));
        Map<String, Object> spec = new LinkedHashMap<>();
        if (containers.size() != 1) {
            errors.add("containers must have exactly one container (sidecars are not supported yet)");
        } else {
            String containerName = containers.keySet().iterator().next();
            Map<String, Object> container = map(containers.get(containerName));
            unknownKeys(container, CONTAINER, "containers." + containerName + ".", errors);
            if (!".".equals(container.get("image"))) {
                errors.add("containers." + containerName + ".image must be \".\": the image comes from each deployment request");
            }
            Map<String, String> variables = new LinkedHashMap<>();
            map(container.get("variables")).forEach((key, value) -> {
                String text = value == null ? "" : String.valueOf(value);
                if (!VARIABLE.matcher(key).matches()) {
                    errors.add("variables." + key + " is not a valid environment variable name");
                }
                Matcher m = PLACEHOLDER.matcher(text);
                while (m.find()) {
                    String reference = m.group(1);
                    if (!reference.equals("metadata.name") && !knownOutput(reference, resources)) {
                        errors.add("variables." + key + " references ${" + reference + "}, which no declared resource provides");
                    }
                }
                variables.put(key, text);
            });
            Map<String, Object> limits = quantities(map(map(container.get("resources")).get("limits")), "limits", errors);
            Map<String, Object> requests = quantities(map(map(container.get("resources")).get("requests")), "requests", errors);
            if (limits != null && requests != null && (exceeds(requests, limits, "cpuMillicores") || exceeds(requests, limits, "memoryMib"))) {
                errors.add("resources.requests must not be larger than resources.limits");
            }
            Set<Integer> targets = new HashSet<>();
            ports.forEach(p -> targets.add((Integer) p.get("targetPort")));
            spec.put("name", projectName);
            spec.put("containerName", containerName);
            spec.put("variables", variables);
            spec.put("requests", requests);
            spec.put("limits", limits);
            spec.put("readinessProbe", probe(container.get("readinessProbe"), "readinessProbe", targets, errors));
            spec.put("livenessProbe", probe(container.get("livenessProbe"), "livenessProbe", targets, errors));
        }
        if (!errors.isEmpty()) {
            throw ApiException.rejected("Invalid score.yaml", String.join("; ", errors), Map.of("errors", errors));
        }
        spec.put("ports", ports);
        spec.put("resources", resources);
        return spec;
    }

    private static Map<String, Object> readYaml(String source) {
        if (source == null || source.isBlank()) {
            throw ApiException.rejected("Invalid score.yaml", "The request body must be a score.yaml document", Map.of());
        }
        if (source.length() > 65_536) {
            throw ApiException.rejected("Invalid score.yaml", "score.yaml must be at most 64 KiB", Map.of());
        }
        try {
            Object parsed = YAML.readValue(source, Object.class);
            if (parsed instanceof Map<?, ?>) {
                return map(parsed);
            }
        } catch (JacksonException e) {
            throw ApiException.rejected("Invalid score.yaml", "Not valid YAML: " + e.getOriginalMessage(), Map.of());
        }
        throw ApiException.rejected("Invalid score.yaml", "score.yaml must be a YAML mapping", Map.of());
    }

    private static boolean knownOutput(String reference, Map<String, String> resources) {
        String[] parts = reference.split("\\.");
        return parts.length == 3 && parts[0].equals("resources") && resources.containsKey(parts[1])
                && RESOURCE_OUTPUTS.get(resources.get(parts[1])).contains(parts[2]);
    }

    private static Map<String, Object> quantities(Map<String, Object> values, String field, List<String> errors) {
        if (values.isEmpty()) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        Matcher c = CPU.matcher(String.valueOf(values.get("cpu")));
        if (c.matches()) {
            int millicores = c.group(1) != null ? Integer.parseInt(c.group(1)) : new BigDecimal(c.group(2)).movePointRight(3).intValueExact();
            result.put("cpuMillicores", millicores);
        } else {
            errors.add("resources." + field + ".cpu must look like 250m, 1 or 1.5");
        }
        Matcher m = MEMORY.matcher(String.valueOf(values.get("memory")));
        if (m.matches()) {
            result.put("memoryMib", Integer.parseInt(m.group(1)) * (m.group(2).equals("Gi") ? 1024 : 1));
        } else {
            errors.add("resources." + field + ".memory must look like 256Mi or 1Gi");
        }
        return result.size() == 2 ? result : null;
    }

    private static boolean exceeds(Map<String, Object> requests, Map<String, Object> limits, String key) {
        return (Integer) requests.get(key) > (Integer) limits.get(key);
    }

    private static Map<String, Object> probe(Object value, String field, Set<Integer> ports, List<String> errors) {
        if (value == null) {
            return null;
        }
        Map<String, Object> httpGet = map(map(value).get("httpGet"));
        Object path = httpGet.get("path");
        Integer port = port(httpGet.get("port"));
        if (!(path instanceof String p) || !p.startsWith("/")) {
            errors.add(field + ".httpGet.path must start with /");
            return null;
        }
        if (port == null || !ports.contains(port)) {
            errors.add(field + ".httpGet.port must be one of the service targetPorts " + ports);
            return null;
        }
        return Map.of("path", path, "port", port);
    }

    private static Integer port(Object value) {
        if (value instanceof Integer i && i >= 1 && i <= 65_535) {
            return i;
        }
        return null;
    }

    private static void unknownKeys(Map<String, Object> values, Set<String> allowed, String prefix, List<String> errors) {
        values.keySet().stream().filter(k -> !allowed.contains(k)).sorted()
                .forEach(k -> errors.add(prefix + k + " is not supported yet"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }
}
