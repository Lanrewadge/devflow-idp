package com.devflow.workloads;

import com.devflow.identity.CurrentUser;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WorkloadController {

    private final WorkloadService workloads;

    public WorkloadController(WorkloadService workloads) {
        this.workloads = workloads;
    }

    // The body is the score.yaml file itself: curl --data-binary @score.yaml -H 'Content-Type: application/yaml'
    @PutMapping(path = "/api/v1/projects/{projectId}/workload",
            consumes = {"application/yaml", "application/x-yaml", "text/yaml", "text/plain"})
    public ResponseEntity<WorkloadService.Workload> register(CurrentUser user, @PathVariable UUID projectId, @RequestBody String scoreYaml) {
        WorkloadService.Result result = workloads.register(user, projectId, scoreYaml);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.workload());
    }

    @GetMapping("/api/v1/projects/{projectId}/workload")
    public WorkloadService.Workload current(CurrentUser user, @PathVariable UUID projectId) {
        return workloads.current(user, projectId);
    }
}
