package com.devflow.provisioning;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Builds the message a Terraform worker receives; built at publish time so it always reflects the stored request. */
@Component
public class JobMessages {

    private final JdbcClient jdbc;

    public JobMessages(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> build(UUID messageId, Map<String, Object> payload) {
        UUID jobId = UUID.fromString(String.valueOf(payload.get("jobId")));
        String action = String.valueOf(payload.get("action"));
        Map<String, Object> message = jdbc.sql("""
                        SELECT j.workflow_id, ws.name AS workspace, ws.state_key, t.slug AS team, p.name AS project, e.name AS environment,
                               e.region, p.runtime, p.database_engine, e.cpu_millicores, e.memory_mib
                        FROM provisioning_jobs j
                        JOIN terraform_workspaces ws ON ws.id = j.workspace_id
                        JOIN environments e ON e.id = ws.environment_id
                        JOIN projects p ON p.id = e.project_id
                        JOIN teams t ON t.id = p.team_id
                        WHERE j.id = :id
                        """)
                .param("id", jobId)
                .query((rs, n) -> {
                    Map<String, Object> variables = new LinkedHashMap<>();
                    variables.put("team", rs.getString("team"));
                    variables.put("project", rs.getString("project"));
                    variables.put("environment", rs.getString("environment"));
                    variables.put("region", rs.getString("region"));
                    variables.put("runtime", rs.getString("runtime"));
                    variables.put("database", rs.getString("database_engine"));
                    variables.put("cpu_millicores", rs.getInt("cpu_millicores"));
                    variables.put("memory_mib", rs.getInt("memory_mib"));
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("messageId", messageId.toString());
                    m.put("jobId", jobId.toString());
                    m.put("workflowId", rs.getObject("workflow_id", UUID.class).toString());
                    m.put("action", action);
                    m.put("workspace", rs.getString("workspace"));
                    m.put("stateKey", rs.getString("state_key"));
                    m.put("planKey", "plans/" + jobId + ".tfplan");
                    m.put("variables", variables);
                    return m;
                })
                .single();
        return message;
    }
}
