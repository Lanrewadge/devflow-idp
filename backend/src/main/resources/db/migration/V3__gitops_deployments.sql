-- Phase 3: Score workloads, GitOps deployments and deduplicated deployment events

CREATE TABLE workloads (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id  UUID NOT NULL REFERENCES projects (id),
    version     INTEGER NOT NULL CHECK (version > 0),
    spec        JSONB NOT NULL,
    source      TEXT NOT NULL CHECK (length(source) <= 65536),
    created_by  UUID NOT NULL REFERENCES users (id),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (project_id, version)
);

ALTER TABLE deployment_history
    ADD COLUMN workload_id    UUID REFERENCES workloads (id),
    ADD COLUMN git_commit     TEXT,
    ADD COLUMN revert_commit  TEXT,
    ADD COLUMN message        TEXT,
    ADD COLUMN attempts       INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    ADD COLUMN updated_at     TIMESTAMPTZ NOT NULL DEFAULT now();

-- One release at a time per environment, enforced by the database
CREATE UNIQUE INDEX deployment_history_one_active_per_environment
    ON deployment_history (environment_id) WHERE status IN ('PENDING', 'IN_PROGRESS');

ALTER TABLE outbox_events DROP CONSTRAINT outbox_events_queue_check;
ALTER TABLE outbox_events ADD CONSTRAINT outbox_events_queue_check
    CHECK (queue IN ('provisioning-jobs', 'deployment-jobs'));

ALTER TABLE processed_events ALTER COLUMN job_id DROP NOT NULL;
ALTER TABLE processed_events ADD COLUMN deployment_id UUID REFERENCES deployment_history (id);
ALTER TABLE processed_events ADD CONSTRAINT processed_events_one_target CHECK (num_nonnulls(job_id, deployment_id) = 1);
