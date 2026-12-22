package com.devflow.workloads;

import com.devflow.audit.AuditLog;
import com.devflow.common.ApiException;
import com.devflow.identity.CurrentUser;
import com.devflow.projects.ProjectService;
import com.devflow.projects.ProjectService.ProjectRef;
import com.devflow.teams.TeamRole;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class WorkloadService {

    public record Workload(UUID id, UUID projectId, int version, Map<String, Object> spec, String source, String createdBy,
                           OffsetDateTime createdAt) {
    }

    public record Result(Workload workload, boolean created) {
    }

    private final JdbcClient jdbc;
    private final ProjectService projects;
    private final AuditLog audit;
    private final JsonMapper json;

    public WorkloadService(JdbcClient jdbc, ProjectService projects, AuditLog audit, JsonMapper json) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.audit = audit;
        this.json = json;
    }

    /** Stores a new version only when the normalised spec changed, so re-sending the same score.yaml is a no-op. */
    @Transactional
    public Result register(CurrentUser user, UUID projectId, String source) {
        ProjectRef project = projects.requireAccess(user, projectId, TeamRole.DEVELOPER);
        String database = jdbc.sql("SELECT database_engine FROM projects WHERE id = :id FOR UPDATE")
                .param("id", projectId).query(String.class).single();
        Map<String, Object> spec = ScoreSpec.parse(source, project.name(), database);
        Optional<Workload> current = latest(projectId);
        if (current.isPresent() && current.get().spec().equals(json.readValue(json.writeValueAsString(spec), Map.class))) {
            return new Result(current.get(), false);
        }
        int version = current.map(w -> w.version() + 1).orElse(1);
        UUID id = jdbc.sql("""
                        INSERT INTO workloads (project_id, version, spec, source, created_by)
                        VALUES (:p, :v, CAST(:spec AS jsonb), :source, :by) RETURNING id
                        """)
                .param("p", projectId).param("v", version).param("spec", json.writeValueAsString(spec))
                .param("source", source).param("by", user.id())
                .query(UUID.class).single();
        audit.record(user.id(), project.teamId(), "WORKLOAD_REGISTERED", "workload", id,
                Map.of("project", project.name(), "version", version));
        return new Result(latest(projectId).orElseThrow(), true);
    }

    public Workload current(CurrentUser user, UUID projectId) {
        projects.requireAccess(user, projectId, TeamRole.VIEWER);
        return latest(projectId).orElseThrow(() -> ApiException.notFound("Workload"));
    }

    @SuppressWarnings("unchecked")
    public Optional<Workload> latest(UUID projectId) {
        return jdbc.sql("""
                        SELECT w.id, w.project_id, w.version, w.spec::text AS spec, w.source, u.email, w.created_at
                        FROM workloads w JOIN users u ON u.id = w.created_by
                        WHERE w.project_id = :p ORDER BY w.version DESC LIMIT 1
                        """)
                .param("p", projectId)
                .query((rs, n) -> new Workload(rs.getObject("id", UUID.class), rs.getObject("project_id", UUID.class),
                        rs.getInt("version"), json.readValue(rs.getString("spec"), Map.class), rs.getString("source"),
                        rs.getString("email"), rs.getObject("created_at", OffsetDateTime.class)))
                .optional();
    }
}
