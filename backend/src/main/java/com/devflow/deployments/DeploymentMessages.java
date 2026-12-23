package com.devflow.deployments;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Builds what a deployment worker receives, at send time, from the stored release, workload and environment outputs. */
@Component
public class DeploymentMessages {

    /** groupId is the environment, so releases and cluster drift checks of one environment never overlap. */
    public record Message(String groupId, Map<String, Object> body) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public DeploymentMessages(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Message forDeployment(UUID deploymentId) {
        return jdbc.sql("""
                        SELECT d.workflow_id, d.environment_id, d.image, d.strategy, t.slug AS team, p.name AS project, e.name AS environment,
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
                    m.put("kind", "DEPLOY");
                    m.put("messageId", messageId(deploymentId, "DEPLOY"));
                    m.put("deploymentId", deploymentId.toString());
                    m.put("workflowId", rs.getObject("workflow_id", UUID.class).toString());
                    m.put("team", team);
                    m.put("project", project);
                    m.put("environment", environment);
                    m.put("namespace", namespace(team, environment));
                    m.put("application", team + "-" + project + "-" + environment);
                    m.put("image", rs.getString("image"));
                    m.put("strategy", rs.getString("strategy"));
                    m.put("replicas", environment.equals("production") ? 3 : 2);
                    m.put("cpuMillicores", rs.getInt("cpu_millicores"));
                    m.put("memoryMib", rs.getInt("memory_mib"));
                    m.put("workloadVersion", rs.getInt("workload_version"));
                    m.put("workload", json.readValue(rs.getString("spec"), Map.class));
                    m.put("outputs", rs.getString("outputs") == null ? Map.of() : json.readValue(rs.getString("outputs"), Map.class));
                    return new Message(rs.getObject("environment_id", UUID.class).toString(), m);
                })
                .optional().orElseThrow(() -> new IllegalArgumentException("Unknown deployment " + deploymentId));
    }

    /** Empty when nothing was ever released to the environment, so there is no cluster state to compare. */
    public Optional<Message> forDriftCheck(UUID checkId) {
        return jdbc.sql("""
                        SELECT dc.workflow_id, e.id AS environment_id, t.slug AS team, p.name AS project, e.name AS environment,
                               d.id AS deployment_id, d.image
                        FROM drift_checks dc
                        JOIN environments e ON e.id = dc.environment_id
                        JOIN projects p ON p.id = e.project_id
                        JOIN teams t ON t.id = p.team_id
                        JOIN LATERAL (SELECT id, image FROM deployment_history
                                      WHERE environment_id = e.id AND status = 'SUCCEEDED'
                                      ORDER BY finished_at DESC LIMIT 1) d ON true
                        WHERE dc.id = :id
                        """)
                .param("id", checkId)
                .query((rs, n) -> {
                    String team = rs.getString("team");
                    String project = rs.getString("project");
                    String environment = rs.getString("environment");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("kind", "DRIFT_CHECK");
                    m.put("messageId", messageId(checkId, "DRIFT_CHECK"));
                    m.put("checkId", checkId.toString());
                    m.put("workflowId", rs.getObject("workflow_id", UUID.class).toString());
                    m.put("team", team);
                    m.put("project", project);
                    m.put("environment", environment);
                    m.put("namespace", namespace(team, environment));
                    m.put("application", team + "-" + project + "-" + environment);
                    m.put("expectedImage", rs.getString("image"));
                    m.put("expectedDeploymentId", rs.getObject("deployment_id", UUID.class).toString());
                    return new Message(rs.getObject("environment_id", UUID.class).toString(), m);
                })
                .optional();
    }

    // Team and environment share a namespace; project names are unique within a team
    static String namespace(String team, String environment) {
        return team + "-" + environment;
    }

    private static String messageId(UUID id, String kind) {
        return UUID.nameUUIDFromBytes((id + ":" + kind).getBytes(StandardCharsets.UTF_8)).toString();
    }
}
