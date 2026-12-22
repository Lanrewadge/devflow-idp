package com.devflow.deployments;

import com.devflow.identity.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DeploymentController {

    public record RequestDeployment(@NotBlank String image, String strategy) {
    }

    private final DeploymentService deployments;

    public DeploymentController(DeploymentService deployments) {
        this.deployments = deployments;
    }

    @PostMapping("/api/v1/environments/{environmentId}/deployments")
    public ResponseEntity<DeploymentService.Accepted> deploy(CurrentUser user, @PathVariable UUID environmentId,
                                                             @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                             @Valid @RequestBody RequestDeployment body) {
        DeploymentService.Result result = deployments.request(user, environmentId, idempotencyKey,
                new DeploymentService.DeployRequest(body.image(), body.strategy()));
        URI workflow = URI.create("/api/v1/workflows/" + result.accepted().workflowId());
        if (result.created()) {
            return ResponseEntity.accepted().location(workflow).body(result.accepted());
        }
        return ResponseEntity.ok().location(workflow).header("Idempotent-Replayed", "true").body(result.accepted());
    }

    @GetMapping("/api/v1/environments/{environmentId}/deployments")
    public List<DeploymentService.Deployment> history(CurrentUser user, @PathVariable UUID environmentId,
                                                      @RequestParam(defaultValue = "20") int limit) {
        return deployments.history(user, environmentId, limit);
    }
}
