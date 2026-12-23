package com.devflow.environments;

import com.devflow.common.ApiException;
import com.devflow.identity.CurrentUser;
import com.devflow.projects.ProjectService;
import com.devflow.teams.TeamRole;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class EnvironmentService {

    public record Workspace(String name, String stateBackend, String stateKey, boolean locked) {
    }

    public record Resource(String address, String type, String providerId, String status) {
    }

    public record DriftSummary(UUID id, String status, int terraformFindings, int kubernetesFindings, OffsetDateTime finishedAt) {
    }

    /** Where the workload's database credentials are issued; the values themselves stay in Vault and the workload's Secret. */
    public record DatabaseCredentials(String provider, String path, Integer leaseTtlSeconds) {
    }

    public record Environment(UUID id, UUID projectId, String name, String status, String cloud, String region,
                              int cpuMillicores, int memoryMib, Workspace workspace, UUID latestWorkflowId,
                              List<Resource> resources, String deployedImage, DriftSummary latestDriftCheck,
                              DatabaseCredentials databaseCredentials, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    private final JdbcClient jdbc;
    private final ProjectService projects;

    public EnvironmentService(JdbcClient jdbc, ProjectService projects) {
        this.jdbc = jdbc;
        this.projects = projects;
    }

    public Environment get(CurrentUser user, UUID id) {
        UUID projectId = jdbc.sql("SELECT project_id FROM environments WHERE id = :id").param("id", id)
                .query(UUID.class).optional().orElseThrow(() -> ApiException.notFound("Environment"));
        try {
            projects.requireAccess(user, projectId, TeamRole.VIEWER);
        } catch (ApiException e) {
            throw e.status().value() == 404 ? ApiException.notFound("Environment") : e;
        }
        List<Resource> resources = jdbc.sql("""
                        SELECT terraform_address, resource_type, provider_id, status FROM infrastructure_resources
                        WHERE environment_id = :id ORDER BY terraform_address
                        """)
                .param("id", id)
                .query((rs, n) -> new Resource(rs.getString("terraform_address"), rs.getString("resource_type"),
                        rs.getString("provider_id"), rs.getString("status")))
                .list();
        DriftSummary drift = jdbc.sql("""
                        SELECT id, status, jsonb_array_length(terraform_findings) AS tf, jsonb_array_length(kubernetes_findings) AS k8s, finished_at
                        FROM drift_checks WHERE environment_id = :id ORDER BY started_at DESC LIMIT 1
                        """)
                .param("id", id)
                .query((rs, n) -> new DriftSummary(rs.getObject("id", UUID.class), rs.getString("status"), rs.getInt("tf"), rs.getInt("k8s"),
                        rs.getObject("finished_at", OffsetDateTime.class)))
                .optional().orElse(null);
        DatabaseCredentials credentials = jdbc.sql("""
                        SELECT provider, external_ref, lease_ttl_seconds FROM secrets_metadata
                        WHERE environment_id = :id AND name = 'DATABASE_CREDENTIALS'
                        """)
                .param("id", id)
                .query((rs, n) -> new DatabaseCredentials(rs.getString("provider"), rs.getString("external_ref"), (Integer) rs.getObject("lease_ttl_seconds")))
                .optional().orElse(null);
        return jdbc.sql("""
                        SELECT e.*, ws.name AS ws_name, ws.state_backend, ws.state_key, ws.lock_owner IS NOT NULL AS ws_locked,
                               (SELECT w.id FROM workflows w WHERE w.environment_id = e.id ORDER BY w.created_at DESC LIMIT 1) AS latest_workflow,
                               (SELECT d.image FROM deployment_history d WHERE d.environment_id = e.id AND d.status = 'SUCCEEDED'
                                ORDER BY d.finished_at DESC LIMIT 1) AS deployed_image
                        FROM environments e JOIN terraform_workspaces ws ON ws.environment_id = e.id
                        WHERE e.id = :id
                        """)
                .param("id", id)
                .query((rs, n) -> new Environment(rs.getObject("id", UUID.class), rs.getObject("project_id", UUID.class),
                        rs.getString("name"), rs.getString("status"), rs.getString("cloud"), rs.getString("region"),
                        rs.getInt("cpu_millicores"), rs.getInt("memory_mib"),
                        new Workspace(rs.getString("ws_name"), rs.getString("state_backend"), rs.getString("state_key"), rs.getBoolean("ws_locked")),
                        rs.getObject("latest_workflow", UUID.class), resources, rs.getString("deployed_image"), drift, credentials,
                        rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class)))
                .single();
    }
}
