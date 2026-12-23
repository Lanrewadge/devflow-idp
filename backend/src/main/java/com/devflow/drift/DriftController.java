package com.devflow.drift;

import com.devflow.identity.CurrentUser;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DriftController {

    private final DriftService drift;

    public DriftController(DriftService drift) {
        this.drift = drift;
    }

    @PostMapping("/api/v1/environments/{environmentId}/drift-checks")
    public ResponseEntity<DriftService.CheckAccepted> check(CurrentUser user, @PathVariable UUID environmentId,
                                                            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return respond(drift.requestCheck(user, environmentId, idempotencyKey), DriftService.CheckAccepted::workflowId);
    }

    @GetMapping("/api/v1/environments/{environmentId}/drift-checks")
    public List<DriftService.DriftCheck> history(CurrentUser user, @PathVariable UUID environmentId,
                                                 @RequestParam(defaultValue = "20") int limit) {
        return drift.history(user, environmentId, limit);
    }

    @PostMapping("/api/v1/environments/{environmentId}/reconcile")
    public ResponseEntity<DriftService.ReconcileAccepted> reconcile(CurrentUser user, @PathVariable UUID environmentId,
                                                                    @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return respond(drift.reconcile(user, environmentId, idempotencyKey), DriftService.ReconcileAccepted::workflowId);
    }

    private static <T> ResponseEntity<T> respond(DriftService.Result<T> result, Function<T, UUID> workflowId) {
        URI workflow = URI.create("/api/v1/workflows/" + workflowId.apply(result.accepted()));
        if (result.created()) {
            return ResponseEntity.accepted().location(workflow).body(result.accepted());
        }
        return ResponseEntity.ok().location(workflow).header("Idempotent-Replayed", "true").body(result.accepted());
    }
}
