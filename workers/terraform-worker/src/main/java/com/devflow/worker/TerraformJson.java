package com.devflow.worker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads Terraform's machine-readable output: `terraform show -json` for plans and state, `terraform output -json`. */
public final class TerraformJson {

    public record PlanSummary(int add, int change, int destroy, List<Map<String, Object>> changes) {
        public String text() {
            return add + " to add, " + change + " to change, " + destroy + " to destroy";
        }
    }

    private TerraformJson() {
    }

    public static PlanSummary plan(JsonMapper json, String planJson) {
        int add = 0;
        int change = 0;
        int destroy = 0;
        List<Map<String, Object>> changes = new ArrayList<>();
        for (JsonNode rc : json.readTree(planJson).path("resource_changes")) {
            List<String> actions = new ArrayList<>();
            rc.path("change").path("actions").forEach(a -> actions.add(a.asString()));
            if (actions.equals(List.of("no-op")) || actions.equals(List.of("read"))) {
                continue;
            }
            if (actions.contains("create")) {
                add++;
            }
            if (actions.contains("update")) {
                change++;
            }
            if (actions.contains("delete")) {
                destroy++;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("address", rc.path("address").asString());
            entry.put("type", rc.path("type").asString());
            entry.put("actions", actions);
            changes.add(entry);
        }
        return new PlanSummary(add, change, destroy, changes);
    }

    /** resource_drift of a refresh-only plan; only attribute names are reported, never values, which may be secret. */
    public static List<Map<String, Object>> drift(JsonMapper json, String planJson) {
        List<Map<String, Object>> drifted = new ArrayList<>();
        for (JsonNode rc : json.readTree(planJson).path("resource_drift")) {
            List<String> actions = new ArrayList<>();
            rc.path("change").path("actions").forEach(a -> actions.add(a.asString()));
            if (actions.isEmpty() || actions.equals(List.of("no-op"))) {
                continue;
            }
            JsonNode before = rc.path("change").path("before");
            JsonNode after = rc.path("change").path("after");
            TreeSet<String> changed = new TreeSet<>();
            if (before.isObject() && after.isObject()) {
                before.propertyNames().forEach(k -> {
                    if (!before.get(k).equals(after.get(k))) {
                        changed.add(k);
                    }
                });
                after.propertyNames().forEach(k -> {
                    if (!before.has(k)) {
                        changed.add(k);
                    }
                });
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("address", rc.path("address").asString());
            entry.put("type", rc.path("type").asString());
            entry.put("actions", actions);
            entry.put("changedAttributes", List.copyOf(changed));
            drifted.add(entry);
        }
        return drifted;
    }

    public static List<WorkerEvent.Resource> stateResources(JsonMapper json, String stateJson) {
        List<WorkerEvent.Resource> resources = new ArrayList<>();
        collect(json.readTree(stateJson).path("values").path("root_module"), resources);
        return resources;
    }

    private static void collect(JsonNode module, List<WorkerEvent.Resource> into) {
        for (JsonNode r : module.path("resources")) {
            if ("managed".equals(r.path("mode").asString())) {
                JsonNode id = r.path("values").path("id");
                into.add(new WorkerEvent.Resource(r.path("address").asString(), r.path("type").asString(), id.isMissingNode() || id.isNull() ? null : id.asString()));
            }
        }
        for (JsonNode child : module.path("child_modules")) {
            collect(child, into);
        }
    }

    public static Map<String, Object> outputs(JsonMapper json, String outputJson) {
        Map<String, Object> values = new LinkedHashMap<>();
        json.readTree(outputJson).properties().forEach(e -> {
            if (!e.getValue().path("sensitive").asBoolean(false)) {
                JsonNode value = e.getValue().path("value");
                values.put(e.getKey(), value.isNull() ? null : json.treeToValue(value, Object.class));
            }
        });
        return values;
    }
}
