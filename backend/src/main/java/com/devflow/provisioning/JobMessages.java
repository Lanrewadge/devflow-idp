package com.devflow.provisioning;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Builds what a Terraform worker receives, from the stored request, at send time. */
@Component
public class JobMessages {

    /** groupId keeps every job and drift check of one workspace in order, so they never touch its state together. */
    public record Message(String groupId, Map<String, Object> body) {
    }

    private static final String WORKSPACE = """
            SELECT ws.name AS workspace, ws.state_key, t.slug AS team, p.name AS project, e.name AS environment,
                   e.region, p.runtime, p.database_engine, e.cpu_millicores, e.memory_mib
            FROM terraform_workspaces ws
            JOIN environments e ON e.id = ws.environment_id
            JOIN projects p ON p.id = e.project_id
            JOIN teams t ON t.id = p.team_id
            """;

    private final JdbcClient jdbc;

    public JobMessages(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Message forJob(UUID jobId, String action) {
        return jdbc.sql(WORKSPACE.replace("SELECT ", "SELECT j.workflow_id, ") + " JOIN provisioning_jobs j ON j.workspace_id = ws.id WHERE j.id = :id")
                .param("id", jobId)
                .query((rs, n) -> message(rs, jobId, action, rs.getObject("workflow_id", UUID.class), "plans/" + jobId + ".tfplan"))
                .optional().orElseThrow(() -> new IllegalArgumentException("Unknown provisioning job " + jobId));
    }

    public Message forDriftCheck(UUID checkId) {
        return jdbc.sql(WORKSPACE.replace("SELECT ", "SELECT d.workflow_id, ") + " JOIN drift_checks d ON d.environment_id = e.id WHERE d.id = :id")
                .param("id", checkId)
                .query((rs, n) -> message(rs, checkId, "DRIFT_CHECK", rs.getObject("workflow_id", UUID.class), null))
                .optional().orElseThrow(() -> new IllegalArgumentException("Unknown drift check " + checkId));
    }

    private static Message message(ResultSet rs, UUID jobId, String action, UUID workflowId, String planKey) throws SQLException {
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
        m.put("messageId", UUID.nameUUIDFromBytes((jobId + ":" + action).getBytes(StandardCharsets.UTF_8)).toString());
        m.put("jobId", jobId.toString());
        m.put("workflowId", workflowId.toString());
        m.put("action", action);
        m.put("workspace", rs.getString("workspace"));
        m.put("stateKey", rs.getString("state_key"));
        m.put("planKey", planKey);
        m.put("variables", variables);
        return new Message(rs.getString("workspace"), m);
    }
}
