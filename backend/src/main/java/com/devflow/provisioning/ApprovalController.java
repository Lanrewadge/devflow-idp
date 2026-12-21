package com.devflow.provisioning;

import com.devflow.identity.CurrentUser;
import com.devflow.workflows.WorkflowService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ApprovalController {

    public record ReviewRequest(@NotNull ApprovalService.Decision decision, @NotBlank @Size(max = 500) String comment) {
    }

    private final ApprovalService approvals;
    private final WorkflowService workflows;

    public ApprovalController(ApprovalService approvals, WorkflowService workflows) {
        this.approvals = approvals;
        this.workflows = workflows;
    }

    @PostMapping("/api/v1/provisioning-jobs/{id}/review")
    public WorkflowService.Workflow review(CurrentUser user, @PathVariable UUID id, @Valid @RequestBody ReviewRequest request) {
        UUID workflowId = approvals.decide(user, id, request.decision(), request.comment().trim());
        return workflows.get(user, workflowId);
    }
}
