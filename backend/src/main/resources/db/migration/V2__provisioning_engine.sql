-- Phase 2: transactional outbox to SQS, deduplicated worker events, stored plans and approval decisions

CREATE TABLE outbox_events (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    queue         TEXT NOT NULL CHECK (queue IN ('provisioning-jobs')),
    group_id      TEXT NOT NULL,
    payload       JSONB NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at  TIMESTAMPTZ,
    attempts      INTEGER NOT NULL DEFAULT 0,
    last_error    TEXT
);
CREATE INDEX outbox_events_unpublished_idx ON outbox_events (created_at) WHERE published_at IS NULL;

-- Worker events are delivered at least once; a seen event id is ignored
CREATE TABLE processed_events (
    event_id     UUID PRIMARY KEY,
    job_id       UUID NOT NULL REFERENCES provisioning_jobs (id),
    type         TEXT NOT NULL,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

ALTER TABLE provisioning_jobs
    ADD COLUMN plan_location     TEXT,
    ADD COLUMN plan_changes      JSONB,
    ADD COLUMN outputs           JSONB,
    ADD COLUMN reviewed_by       UUID REFERENCES users (id),
    ADD COLUMN reviewed_at       TIMESTAMPTZ,
    ADD COLUMN review_comment    TEXT;

ALTER TABLE environments DROP CONSTRAINT environments_status_check;
ALTER TABLE environments ADD CONSTRAINT environments_status_check
    CHECK (status IN ('REQUESTED', 'PROVISIONING', 'AWAITING_APPROVAL', 'READY', 'FAILED', 'CANCELLED', 'DESTROYED'));

-- Every request queued before this migration gets its PLAN message
INSERT INTO outbox_events (queue, group_id, payload)
SELECT 'provisioning-jobs', ws.name, jsonb_build_object('jobId', j.id, 'action', 'PLAN')
FROM provisioning_jobs j JOIN terraform_workspaces ws ON ws.id = j.workspace_id
WHERE j.status = 'QUEUED';
