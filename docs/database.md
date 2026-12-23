# DevFlow database schema

PostgreSQL 17, managed only by Flyway migrations in `backend/src/main/resources/db/migration`.

```mermaid
erDiagram
  users ||--o{ team_members : "belongs to"
  teams ||--o{ team_members : has
  teams ||--o{ projects : owns
  projects ||--o{ environments : has
  environments ||--|| terraform_workspaces : "state in"
  teams ||--o{ workflows : runs
  projects ||--o{ workflows : for
  environments ||--o{ workflows : targets
  workflows ||--o| provisioning_jobs : drives
  terraform_workspaces ||--o{ provisioning_jobs : "changed by"
  environments ||--o{ infrastructure_resources : contains
  environments ||--o{ deployment_history : "deployed to"
  environments ||--o{ secrets_metadata : "references"
  teams ||--o{ audit_logs : records
  teams ||--o{ cost_records : "billed to"
  projects ||--o{ workloads : "Score versions"
  workloads ||--o{ deployment_history : "deployed as"
  environments ||--o{ drift_checks : "checked by"
  workflows ||--o| drift_checks : runs
  users ||--o{ provisioning_jobs : reviews
```

| Table | Purpose | Key constraints |
|---|---|---|
| `users` | Platform users, created on first sign-in from the OIDC token | `subject` unique, email unique (case-insensitive) |
| `teams` | Engineering teams with a project quota | slug format, quota 1-1000 |
| `team_members` | Membership and role (`OWNER`, `MAINTAINER`, `DEVELOPER`, `VIEWER`) | primary key (team, user) |
| `projects` | Registered services | unique name per team, allowed runtimes and databases |
| `environments` | development, staging or production per project | unique per project, CPU and memory limits, `DRIFTED` status (V4) |
| `terraform_workspaces` | One workspace and state key per environment, plus its execution lock | unique name and state key, lock fields set together |
| `workflows` | Long-running operations; each runs as a Temporal workflow named in `engine_workflow_id` (V4). Types: provision, deploy, destroy, drift check, reconcile | unique (requested_by, idempotency_key); scheduled checks have no requester and a unique key of their own |
| `provisioning_jobs` | Terraform jobs, their stored plan, outputs and review decision | **at most one active job per workspace** (partial unique index) |
| `infrastructure_resources` | Resources Terraform created, for drift detection | unique Terraform address per workspace |
| `deployment_history` | Deployments, failures and rollbacks, with the Git commit and any revert commit (V3) | strategy and status enums, **at most one active deployment per environment** (partial unique index) |
| `workloads` | Versioned `score.yaml` per project: the source and the validated spec as JSONB (V3) | unique (project, version), source up to 64 KiB |
| `secrets_metadata` | References to secrets in AWS Secrets Manager, Azure Key Vault or Vault, with the lease TTL of Vault-issued database users (V4) | **no secret values stored** |
| `audit_logs` | Immutable history of every change | **append-only trigger** |
| `cost_records` | Cost per team, project, environment and resource | non-negative amounts, valid periods |
| `outbox_events` | Workflow starts waiting to be handed to Temporal, written in the same transaction as the request (`workflow-starts` since V4; SQS jobs before) | partial index on unpublished rows |
| `drift_checks` | Each drift check: Terraform and Kubernetes findings as JSONB, status `RUNNING`, `CLEAN`, `DRIFTED` or `FAILED` (V4) | **at most one running check per environment** (partial unique index) |

## Migrations

| Version | What it adds |
|---|---|
| `V1__platform_schema.sql` | The 13 Phase 1 tables, the audit trigger and the one-active-job index |
| `V2__provisioning_engine.sql` | `outbox_events`, `processed_events`, plan, output and review columns on `provisioning_jobs`, and the `CANCELLED` environment status |
| `V3__gitops_deployments.sql` | `workloads`, commit, revert, message and attempt columns on `deployment_history`, the one-active-deployment index, the `deployment-jobs` outbox queue, and deployment events in `processed_events` |
| `V4__temporal_drift_vault.sql` | `drift_checks`, `engine_workflow_id`, the `DRIFT_CHECK` and `RECONCILE_ENVIRONMENT` workflows with optional requester, the `DRIFTED` status, the `workflow-starts` outbox queue (unsent SQS jobs superseded, active workflows restarted on Temporal), the `VAULT` secrets provider with lease TTL, and drops `processed_events` because Temporal now deduplicates events |
