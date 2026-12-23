-- Phase 4: Temporal workflows, drift checks and reconciles, Vault-issued database credentials

ALTER TABLE workflows DROP CONSTRAINT workflows_type_check;
ALTER TABLE workflows ADD CONSTRAINT workflows_type_check
    CHECK (type IN ('PROVISION_ENVIRONMENT', 'DEPLOY', 'DESTROY_ENVIRONMENT', 'DRIFT_CHECK', 'RECONCILE_ENVIRONMENT'));
-- Scheduled drift checks have no human requester; their idempotency key is unique on its own
ALTER TABLE workflows ALTER COLUMN requested_by DROP NOT NULL;
CREATE UNIQUE INDEX workflows_system_idempotency_uq ON workflows (idempotency_key) WHERE requested_by IS NULL;
-- The Temporal workflow that runs this row, e.g. provision-<id>
ALTER TABLE workflows ADD COLUMN engine_workflow_id TEXT UNIQUE;

ALTER TABLE environments DROP CONSTRAINT environments_status_check;
ALTER TABLE environments ADD CONSTRAINT environments_status_check
    CHECK (status IN ('REQUESTED', 'PROVISIONING', 'AWAITING_APPROVAL', 'READY', 'DRIFTED', 'FAILED', 'CANCELLED', 'DESTROYED'));

CREATE TABLE drift_checks (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    environment_id       UUID NOT NULL REFERENCES environments (id),
    workflow_id          UUID NOT NULL UNIQUE REFERENCES workflows (id),
    status               TEXT NOT NULL CHECK (status IN ('RUNNING', 'CLEAN', 'DRIFTED', 'FAILED')),
    terraform_findings   JSONB NOT NULL DEFAULT '[]'::jsonb,
    kubernetes_findings  JSONB NOT NULL DEFAULT '[]'::jsonb,
    error                TEXT,
    started_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at          TIMESTAMPTZ
);
-- One check at a time per environment, so two checks never read the same Terraform state together
CREATE UNIQUE INDEX drift_checks_one_running_per_environment ON drift_checks (environment_id) WHERE status = 'RUNNING';
CREATE INDEX drift_checks_environment_idx ON drift_checks (environment_id, started_at DESC);

ALTER TABLE outbox_events DROP CONSTRAINT outbox_events_queue_check;
ALTER TABLE outbox_events ADD CONSTRAINT outbox_events_queue_check
    CHECK (queue IN ('provisioning-jobs', 'deployment-jobs', 'workflow-starts'));

-- Jobs are now sent by Temporal activities: unsent job messages are superseded and active requests restart as workflows
UPDATE outbox_events SET published_at = now(), last_error = 'Superseded by Temporal (V4)'
WHERE published_at IS NULL AND queue <> 'workflow-starts';
INSERT INTO outbox_events (queue, group_id, payload)
SELECT 'workflow-starts', id::text, jsonb_build_object('workflowId', id)
FROM workflows WHERE status IN ('PENDING', 'RUNNING', 'AWAITING_APPROVAL');

-- Worker events are deduplicated by the Temporal workflow that receives them
DROP TABLE processed_events;

-- Vault-issued credentials are referenced by their path; the values only ever live in Vault and the workload's Secret
ALTER TABLE secrets_metadata DROP CONSTRAINT secrets_metadata_provider_check;
ALTER TABLE secrets_metadata ADD CONSTRAINT secrets_metadata_provider_check
    CHECK (provider IN ('AWS_SECRETS_MANAGER', 'AZURE_KEY_VAULT', 'VAULT'));
ALTER TABLE secrets_metadata ADD COLUMN lease_ttl_seconds INTEGER CHECK (lease_ttl_seconds > 0);
