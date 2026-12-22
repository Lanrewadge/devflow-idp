package com.devflow.deployments;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Builds the message a deployment worker receives, at publish time, from the stored release, workload and environment outputs. */
@Component
public class DeploymentMessages {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public DeploymentMessages(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> build(UUID messageId, Map<String, Object> payload) {
        UUID deploymentId = UUID.fromString(String.valueOf(payload.get("deploymentId")));
        return jdbc.sql("""
                        SELECT d.workflow_id, d.image, d.strategy, t.slug AS team, p.name AS project, e.name AS environment,
                               e.cpu_millicores, e.memory_mib, wl.version AS workload_version, wl.spec::text AS spec,
                               (SELECT j.outputs::text FROM provisioning_jobs j JOIN workflows w ON w.id = j.workflow_id
                                WHERE w.environment_id = e.id AND j.status = 'SUCCEEDED' ORDER BY j.updated_at DESC LIMIT 1) AS outputs
                        FROM deployment_history d
                        JOIN environments e ON e.id = d.environment_id
                        JOIN projects p ON p.id = e.project_id
                        JOIN teams t ON t.id = p.team_id
                        JOIN workloads wl ON wl.id = d.workload_id
                        WHERE d.id = :id
                        """)
                .param("id", deploymentId)
                .query((rs, n) -> {
                    String team = rs.getString("team");
                    String project = rs.getString("project");
                    String environment = rs.getString("environment");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("messageId", messageId.toString());
                    m.put("deploymentId", deploymentId.toString());
                    m.put("workflowId", rs.getObject("workflow_id", UUID.class).toString());
                    m.put("team", team);
                    m.put("project", project);
                    m.put("environment", environment);
                    // Team and environment share a namespace; project names are unique within a team
                    m.put("namespace", team + "-" + environment);
                    m.put("application", team + "-" + project + "-" + environment);
                    m.put("image", rs.getString("image"));
                    m.put("strategy", rs.getString("strategy"));
                    m.put("replicas", environment.equals("production") ? 3 : 2);
                    m.put("cpuMillicores", rs.getInt("cpu_millicores"));
                    m.put("memoryMib", rs.getInt("memory_mib"));
                    m.put("workloadVersion", rs.getInt("workload_version"));
                    m.put("workload", json.readValue(rs.getString("spec"), Map.class));
                    m.put("outputs", rs.getString("outputs") == null ? Map.of() : json.readValue(rs.getString("outputs"), Map.class));
                    return m;
                })
                .single();
    }
}
