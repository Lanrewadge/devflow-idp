# DevFlow: a self-service Internal Developer Platform

![CI](https://github.com/Lanrewadge/devflow-idp/actions/workflows/ci.yml/badge.svg)
![Java](https://img.shields.io/badge/Java%2025-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot%204-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL%2017-4169E1?logo=postgresql&logoColor=white)
![Keycloak](https://img.shields.io/badge/OIDC-Keycloak-4D4D4D?logo=keycloak&logoColor=white)
![Docker](https://img.shields.io/badge/Docker-2496ED?logo=docker&logoColor=white)
![Terraform](https://img.shields.io/badge/Terraform%201.17-7B42BC?logo=terraform&logoColor=white)
![Amazon SQS](https://img.shields.io/badge/Amazon%20SQS-FF4F8B?logo=amazonsqs&logoColor=white)
![LocalStack](https://img.shields.io/badge/LocalStack%204.12-2D2D86)
![Kubernetes](https://img.shields.io/badge/Kubernetes%201.34-326CE5?logo=kubernetes&logoColor=white)
![Argo CD](https://img.shields.io/badge/Argo%20CD%20%2B%20Rollouts-EF7B4D?logo=argo&logoColor=white)
![Temporal](https://img.shields.io/badge/Temporal-000000?logo=temporal&logoColor=white)
![Vault](https://img.shields.io/badge/HashiCorp%20Vault-FFEC6E?logo=vault&logoColor=black)

DevFlow lets developers request infrastructure themselves instead of raising tickets with a DevOps team. A developer registers a service, asks for a `staging` environment on AWS, and gets back a workflow ID to follow. The platform then provisions the environment with Terraform and deploys the service to Kubernetes.

The control plane is a **modular monolith** written in **Java 25 and Spring Boot 4**. The slow, risky work (Terraform runs and deployments) runs in separate worker services that talk to it through Amazon SQS. This repository contains **Phase 1, the platform foundation**, **Phase 2, the provisioning engine**, **Phase 3, GitOps deployments**, and **Phase 4, durable workflows, Vault credentials and drift detection**.

## Architecture

DevFlow follows the five-plane layout of an Internal Developer Platform on AWS. DevFlow itself is the **platform orchestrator** in the middle, and it's built here from scratch rather than bought. Solid boxes are built and tested. Dashed boxes are planned for later phases.

The resource plane runs on **LocalStack 4.12** for now, so the whole loop works without an AWS account. EKS and RDS are written in Terraform and checked with `terraform plan`, but LocalStack's free edition can't run them, so they stay dashed. ECR is written and plan-checked the same way.

Workloads run on a local **kind** cluster (Kubernetes 1.34, the same minor version as the EKS module) with **Argo CD**, **Argo Rollouts** and the **Vault Secrets Operator**. A **Gitea** server in Docker Compose holds the GitOps repository, and a local registry stands in for ECR.

Provisioning, releases, drift checks and reconciles run as **Temporal** workflows. **Vault** issues every database user: the control plane's own, the Terraform worker's, and one per workload environment. Both run in Docker Compose. HCP Vault, the production target, is written in Terraform and checked offline with `terraform test` and mocked providers, because planning it for real needs an HCP account.

```mermaid
flowchart TB
  subgraph DCP[Developer control plane]
    direction LR
    DEV[Developer / CLI]
    UI[DevFlow dashboard: Next.js]
    subgraph GIT[GitHub]
      direction LR
      APP[App source + score.yaml]
      PLAT[Platform source: Terraform modules]
    end
  end

  subgraph IDP[Integration and delivery plane]
    direction LR
    CI[GitHub Actions]
    ECR[Amazon ECR]
    ORC{"DevFlow orchestrator<br/>API, RBAC, workflows, audit"}
    PG[(PostgreSQL 17)]
    Q[Amazon SQS FIFO: jobs + events, DLQs]
    TW[Terraform worker]
    DW[Deployment worker]
    TP[Temporal: workflows, timers, drift schedule]
    ARGO[Argo CD + Argo Rollouts]
    GO[GitOps repo: Gitea locally]
  end

  subgraph RP[Resource plane]
    direction LR
    KIND[kind cluster: Kubernetes 1.34]
    EKS[Amazon EKS]
    RDS[(Amazon RDS PostgreSQL)]
    WDB[(Workload PostgreSQL: one database per environment)]
    R53[Route 53]
    S3[(S3 Terraform state)]
  end

  subgraph MON[Monitoring and logging plane]
    direction LR
    OBS[Prometheus, Grafana, OpenTelemetry, Loki]
  end

  subgraph SEC[Security plane]
    direction LR
    KC[Keycloak OIDC]
    VAULT[Vault: HCP Vault in production]
    VSO[Vault Secrets Operator]
  end

  DEV -- OIDC token --> ORC
  UI -.-> ORC
  APP -.-> CI
  APP -- PUT score.yaml --> ORC
  CI -. push image .-> ECR
  ECR -.-> ORC
  ORC --- PG
  ORC -- validates JWT --> KC
  ORC -- starts via outbox --> TP
  TP -- activities send jobs --> Q
  Q --> TW
  TW -- status events --> Q
  Q -- deployment jobs --> DW
  DW -- deployment and drift events --> Q
  Q -- events, signalled into their workflow --> ORC
  PLAT --> TW
  TW -. terraform apply .-> EKS
  TW -.-> RDS
  TW -- terraform apply --> R53
  TW -- state, lock, plans --> S3
  DW -- Score to Helm values, git commit --> GO
  GO --> ARGO
  ARGO -- sync --> KIND
  DW -- watch Rollout health --> KIND
  ARGO -.-> EKS
  ORC -- own DB user, rotated --> VAULT
  TW -- short-lived DB user per job --> VAULT
  TW -- Vault roles and databases --> WDB
  VSO -- Kubernetes auth --> VAULT
  VSO -- Secret per environment --> KIND
  KIND --> WDB
  VAULT -.-> RDS
  EKS -. metrics, traces, logs .-> OBS

  classDef user fill:#455A64,stroke:#263238,color:#fff
  classDef app fill:#00C853,stroke:#00843a,color:#fff
  classDef data fill:#FF9800,stroke:#b36b00,color:#fff
  classDef sec fill:#E53935,stroke:#8e1c1a,color:#fff
  classDef ci fill:#2088FF,stroke:#0b4fa8,color:#fff
  classDef iac fill:#7B42BC,stroke:#4b2475,color:#fff
  classDef cloud fill:#FFD600,stroke:#a68b00,color:#3d3300
  classDef appPlanned fill:#c8f5d9,stroke:#00843a,stroke-dasharray:5 5,color:#0b3d20
  classDef iacPlanned fill:#e2d3f4,stroke:#7B42BC,stroke-dasharray:5 5,color:#2d1050
  classDef dataPlanned fill:#ffe0b2,stroke:#b36b00,stroke-dasharray:5 5,color:#4a2c00
  classDef secPlanned fill:#ffcdd2,stroke:#8e1c1a,stroke-dasharray:5 5,color:#4a0e0d
  classDef cloudPlanned fill:#fff59d,stroke:#a68b00,stroke-dasharray:5 5,color:#3d3300
  classDef ciPlanned fill:#cfe4ff,stroke:#0b4fa8,stroke-dasharray:5 5,color:#08306b
  class DEV user
  class ORC app
  class PG,S3,WDB data
  class KC,VAULT,VSO sec
  class Q,APP,GO,TP ci
  class PLAT,TW iac
  class R53,KIND cloud
  class DW,ARGO app
  class UI,OBS appPlanned
  class CI,ECR ciPlanned
  class EKS cloudPlanned
  class RDS dataPlanned
  style DCP fill:#eceff1,stroke:#90a4ae
  style IDP fill:#e3f2fd,stroke:#64b5f6
  style RP fill:#fffde7,stroke:#fdd835
  style MON fill:#e8f5e9,stroke:#81c784
  style SEC fill:#ffebee,stroke:#e57373
  style GIT fill:#ffffff,stroke:#90a4ae
```

### Technology choices

| Area | Choice | Why |
|---|---|---|
| Orchestrator | Built in-house (Java 25, Spring Boot 4) | This is the product. Bought tools sit around it, not in place of it |
| Workload spec | **Score** (`score.yaml`) | An open CNCF standard, so developers describe workloads without learning Helm or Terraform |
| Platform state | **PostgreSQL** | Advisory locks, partial unique indexes and JSONB keep provisioning safe under concurrency |
| Job queue | **Amazon SQS FIFO** with dead-letter queues | Managed, cheap, retries and DLQ built in, ordered per workspace. Kafka only if event streaming is needed later |
| Terraform worker | **Java 25, Spring Boot 4**, Terraform 1.17 | Same language as the control plane, so one toolchain and one test setup |
| Local cloud | **LocalStack 4.12** (free edition) | Real Terraform and AWS APIs in CI with no AWS account or bill |
| Long-running workflows | **Temporal** | Durable retries, timeouts, cancellation and crash recovery |
| Registry and CD | **Amazon ECR**, **Argo CD**, **Argo Rollouts** | GitOps deployments to EKS, with rolling, blue-green and canary releases that abort on failed health checks |
| Deployment worker | **Java 25, Spring Boot 4**, **JGit** | Commits Helm values to the GitOps repo without shelling out to `git`, and watches the Rollout through the Kubernetes API |
| Local Kubernetes | **kind** with a local registry | The same Kubernetes minor version as EKS, in CI, with no cloud account |
| GitOps repo | **Gitea** (local) | A real Git server Argo CD can poll, in the same Compose stack. Any Git host works in production |
| Resources | **EKS**, **RDS PostgreSQL**, **Route 53**, S3 state | Compute, data, DNS and Terraform remote state |
| Identity | **Keycloak** (OIDC) | Standard tokens. Any OIDC provider works |
| Secrets | **HCP Vault** (Vault in Compose locally), **Vault Secrets Operator** | Short-lived dynamic database credentials, rotation and audited access, on any cloud. The operator hands workloads their credentials as a Kubernetes Secret, so apps need no Vault client |
| Observability | **Prometheus, Grafana, OpenTelemetry, Loki** | Works the same on AWS and Azure, and is the standard for Kubernetes |

### Requesting an environment

The API never holds an HTTP request open while Terraform runs. It records the request and returns `202 Accepted` straight away with a workflow ID to poll or stream. A Temporal workflow then drives every step, so a restart of the API or a worker never loses its place.

```mermaid
sequenceDiagram
  autonumber
  participant D as Developer
  participant A as DevFlow API
  participant P as PostgreSQL
  participant T as Temporal
  participant Q as SQS FIFO queues
  participant W as Terraform worker
  participant V as Vault
  participant R as Reviewer
  D->>A: POST /projects/{id}/environments + Idempotency-Key
  A->>A: Validate against the catalog, check role (production needs MAINTAINER)
  A->>P: Advisory lock on (user, key), replay if the key was seen
  A->>P: One transaction: environment, workspace, workflow, QUEUED job, audit log, outbox row
  A-->>D: 202 Accepted, Location: /workflows/{id}
  A->>T: Outbox relay starts provision-{id} (a duplicate start is rejected)
  T-)Q: Activity sends PLAN (message group = workspace, dedup id = job:PLAN)
  Q-)W: Deliver the job, DLQ after 5 receives
  W->>V: AppRole login, short-lived Postgres user for the run
  W->>W: terraform plan, store the plan and its SHA-256 in S3
  W-)Q: PLANNED event with the change summary
  Q-)A: Event consumer signals the workflow
  T->>P: Activity records the plan
  alt production
    A-->>D: status AWAITING_APPROVAL
    R->>A: POST /provisioning-jobs/{id}/review
    A->>T: Temporal update "review": four-eyes check, then recorded (times out after 72h)
  end
  T-)Q: Activity sends APPLY
  Q-)W: Deliver the job
  W->>W: Check the SHA-256, apply the stored plan under the S3 state lock
  W->>V: Revoke the run's token and Postgres user
  W-)Q: SUCCEEDED event with outputs and resources
  Q-)A: Signal the workflow
  T->>P: Environment READY, resources and Vault path recorded, workspace unlocked, audit log
  A-->>D: event: status SUCCEEDED (Server-Sent Events)
```

### Releasing a workload

A deployment is a Git commit. The worker never runs `kubectl apply`: Argo CD syncs the commit and Argo Rollouts runs the release. If the Rollout fails its health checks, the worker commits the previous values back.

```mermaid
sequenceDiagram
  autonumber
  participant D as Developer
  participant A as DevFlow API
  participant Q as SQS FIFO queues
  participant W as Deployment worker
  participant G as GitOps repo (Gitea)
  participant C as Argo CD
  participant K as Argo Rollouts on Kubernetes
  D->>A: PUT /projects/{id}/workload (score.yaml)
  A->>A: Validate Score, store a new version only if it changed
  D->>A: POST /environments/{id}/deployments {image, strategy} + Idempotency-Key
  A->>A: Environment READY, image pinned, limits fit the environment, one active release
  A-->>D: 202 Accepted, Location: /workflows/{id}
  A-)Q: Workflow deploy-{id} sends the job (message group = environment)
  Q-)W: Deliver the job
  W->>W: Render Score + environment outputs into Helm values
  W->>G: Commit values.yaml with a Deploy-Id trailer (skipped if already there)
  W-)Q: COMMITTED event with the commit SHA
  C->>G: Poll and sync the Application
  C->>K: Apply the Rollout and Services
  loop every few seconds
    W->>K: Read Rollout status (read-only token)
  end
  alt Healthy
    W-)Q: SUCCEEDED
    Q-)A: Signal the workflow: deployment SUCCEEDED, environment shows the new image
  else Degraded, aborted or timed out
    W->>G: Commit the previous values.yaml back (Rollback-Of trailer)
    C->>K: Sync the old version
    W->>K: Wait for the Rollout to recover
    W-)Q: ROLLED_BACK with the revert commit
    Q-)A: Deployment ROLLED_BACK, workflow FAILED, last good image kept
  end
```

### Detecting and reconciling drift

A Temporal schedule checks every READY or DRIFTED environment every 6 hours, and anyone on the team can ask for a check. A check only reports. Putting things back needs an explicit reconcile and four-eyes approval, even outside production, because it overwrites whatever someone changed by hand.

```mermaid
sequenceDiagram
  autonumber
  participant S as Temporal schedule
  participant T as drift-{id} workflow
  participant W as Terraform worker
  participant DW as Deployment worker
  participant A as DevFlow API
  participant R as Reviewer
  S->>A: Sweep: one drift check per READY or DRIFTED environment
  T-)W: DRIFT_CHECK: terraform plan -refresh-only
  T-)DW: DRIFT_CHECK: GitOps values, Rollout image, Argo CD sync status
  W-)T: Changed resources and attribute names (never values)
  DW-)T: Findings
  T->>A: CLEAN keeps READY, otherwise environment DRIFTED and DRIFT_DETECTED audited
  Note over A: Releases get 409 while DRIFTED
  A->>A: POST /environments/{id}/reconcile (production needs MAINTAINER)
  A->>T: reconcile-{id}: plan, wait for review, apply
  R->>T: Four-eyes approval through the same review update
  T->>DW: Re-release the last good image if Kubernetes drifted
  T->>A: Environment READY, ENVIRONMENT_RECONCILED audited
```

## API, one style per service

Each module exposes the API style that fits what it does:

| Service | Endpoints | Style |
|---|---|---|
| 🪪 Identity | `GET /api/v1/me` | Users are created on first sign-in from the OIDC token (no passwords stored in DevFlow) |
| 👥 Teams | `POST /teams`, `GET /teams`, `GET /teams/{slug}`, `PATCH /teams/{slug}` | Resource CRUD. Quotas can only be changed by platform admins |
| 👥 Members | `PUT /teams/{slug}/members/{email}`, `DELETE …` | **Idempotent upsert**: sending the same `PUT` twice changes nothing |
| 📚 Catalog | `GET /catalog` | Read-only and **cacheable** (`ETag` / `If-None-Match` → `304`) |
| 📦 Projects | `POST /teams/{slug}/projects`, `GET /projects?team=&runtime=`, `GET /projects/{id}` | **Synchronous** registration: `201 Created` |
| 🏗️ Environments | `POST /projects/{id}/environments`, `GET /environments/{id}` | **Asynchronous** command: `202 Accepted` + workflow, needs an `Idempotency-Key` |
| 🔄 Workflows | `GET /workflows/{id}`, `GET /workflows/{id}/events` | Poll, or **stream** status with Server-Sent Events. Jobs include the plan's changes and outputs |
| 🧩 Workloads | `PUT /projects/{id}/workload`, `GET /projects/{id}/workload` | **Versioned upsert** of a `score.yaml` body: `201` for a new version, `200` if nothing changed. Unknown fields get `422` |
| 🚀 Deployments | `POST /environments/{id}/deployments`, `GET /environments/{id}/deployments` | **Asynchronous** command: `202 Accepted` + workflow, needs an `Idempotency-Key`. Strategy `ROLLING`, `BLUE_GREEN` or `CANARY` |
| ✅ Reviews | `POST /provisioning-jobs/{id}/review` | **Four-eyes** command: `{"decision":"APPROVE"}` or `REJECT`, by a `MAINTAINER` or `OWNER` who didn't request the job. Sent to the workflow as a Temporal update, so the answer comes from the workflow itself |
| 🧭 Drift | `POST /environments/{id}/drift-checks`, `GET /environments/{id}/drift-checks`, `POST /environments/{id}/reconcile` | **Asynchronous** commands with an `Idempotency-Key`: `202` + workflow. `409` while another workflow runs or when the environment isn't `DRIFTED` |
| 🔑 Database credentials | `GET /admin/database-credentials`, `POST /admin/database-credentials/rotate` | Platform admins only: the control plane's current Vault-issued user, its lease and an on-demand rotation. Passwords are never returned |
| 🧾 Audit | `GET /teams/{slug}/audit-logs?before=&limit=` | Read-only, **cursor-paginated**, append-only underneath |

All paths start with `/api/v1`. Errors use RFC 9457 `application/problem+json`.

```bash
curl -X POST http://127.0.0.1:8090/api/v1/projects/$PROJECT/environments \
  -H "Authorization: Bearer $TOKEN" -H 'Idempotency-Key: staging-2026-12-17' -H 'Content-Type: application/json' \
  -d '{"environment":"staging","cloud":"aws","region":"eu-west-2","resources":{"cpu":"1000m","memory":"2Gi"}}'
```

## Hard problems handled in Phase 1

- **Duplicate requests:** idempotency keys are stored with a SHA-256 hash of the normalised request, so `"cpu":"1"` and `"cpu":"1000m"` count as the same request. A retry replays the original workflow (`200`, `Idempotent-Replayed: true`). Reusing a key for a different request returns `409`.
- **Concurrent duplicates:** a PostgreSQL advisory lock on (user, key) makes parallel retries wait and replay instead of racing. A test fires 20 identical requests at once and gets exactly one `202` and nineteen `200`s.
- **Two jobs on the same infrastructure:** a partial unique index allows only **one active provisioning job per Terraform workspace**, enforced by the database itself.
- **Quota races:** a row lock on the team serialises project registration, so parallel requests can't overshoot the quota.
- **Team isolation:** outsiders get `404` (not `403`) for another team's teams, projects, environments and workflows, so names can't be discovered by probing.
- **Production guardrails:** only a `MAINTAINER` or `OWNER` can request production, and production jobs are marked `requiresApproval`.
- **Last owner protection:** a team can never lose its last owner.
- **Tamper-proof audit:** every change writes an audit row in the same transaction, and a database trigger blocks `UPDATE` and `DELETE` on `audit_logs`.
- **Secrets:** the `secrets_metadata` table only holds references, never values. Since Phase 4 it also records the Vault path and lease TTL of each environment's database credentials.

## Hard problems handled in Phase 2

- **Lost jobs:** the job and an `outbox_events` row are written in the same transaction. A relay publishes unsent rows to SQS using `FOR UPDATE SKIP LOCKED`, so a crash after the commit can't lose a job, and several API instances can relay at once.
- **Ordering:** SQS FIFO with the workspace as the message group. Jobs for one workspace run in order, and different workspaces run in parallel.
- **Duplicate delivery:** SQS delivers at least once. Every worker event has an ID stored in `processed_events`, and each transition checks the job's current status, so a repeated event changes nothing. Phase 4 replaced `processed_events` with the Temporal workflow, which only acts on the event it is waiting for. The worker reuses a stored plan or apply result instead of running Terraform twice.
- **Approving one plan and applying another:** apply runs the exact plan file saved at plan time, after checking its SHA-256. Reviewers approve what will actually run.
- **Four-eyes approval:** production plans wait in `AWAITING_APPROVAL`. The requester can't approve their own plan, a `DEVELOPER` gets `403`, an outsider gets `404`, and a second review gets `409`. Rejecting cancels the environment and frees the workspace.
- **Retries and poison messages:** failed attempts back off through the visibility timeout (10s, 20s, 40s). After 3 attempts the job fails and the workspace is unlocked. A message that keeps failing goes to the dead-letter queue after 5 receives.
- **Slow Terraform runs:** the worker extends the message's visibility every 60 seconds while Terraform runs, so a long apply isn't handed to a second worker.
- **State locking:** the S3 backend uses native lock files (`use_lockfile`), so no DynamoDB lock table is needed.
- **Secrets:** RDS uses `manage_master_user_password`, so the password lives in Secrets Manager and never in Terraform state. Sensitive outputs are hidden from the API.

The full schema is in [docs/database.md](docs/database.md), with 16 tables.

## Hard problems handled in Phase 3

- **Unpinned images:** the image must carry a tag or a digest, and `latest` is refused with `422`, so a rollback always has an exact version to return to.
- **Two releases at once:** a partial unique index allows only one `PENDING` or `IN_PROGRESS` deployment per environment, and jobs for one environment share a FIFO message group.
- **Repeated jobs and events:** each commit carries a `Deploy-Id` trailer, so a redelivered job finds its commit and doesn't commit twice. Repeated events are absorbed by the Temporal workflow (`processed_events` before Phase 4), and events for a release that has already finished are ignored.
- **Bad releases:** Argo Rollouts aborts when readiness probes fail before the progress deadline. The worker sees `Degraded` or an abort (or a 6 minute timeout), commits the previous `values.yaml` back, waits for the Rollout to become healthy again, and marks the deployment `ROLLED_BACK`. A failed first release removes its app directory instead.
- **Git is the source of truth:** a rollback is a new commit, not a `kubectl` command, so Argo CD's self-heal doesn't undo it and the history shows what happened and why.
- **Resource limits:** the Score `limits` must fit the CPU and memory requested for the environment, or the API returns `422` before anything is committed.
- **Least privilege:** the worker's Kubernetes token can only `get`, `list` and `watch` Rollouts. Argo CD's project only allows the workload kinds into team namespaces.
- **Hardened pods:** the chart runs containers as non-root with a read-only root filesystem and no privilege escalation.
- **Production:** only a `MAINTAINER` or `OWNER` can deploy to production, and production runs 3 replicas.
- **No user data in API logs:** log lines carry only IDs. Unexpected errors are logged as an error ID with the exception types and source line, never the message, because messages can hold SQL row values or emails. A test fails if a user's email, subject or name shows up in the API's output.

## Hard problems handled in Phase 4

- **Crashes mid-workflow:** provisioning, releases, drift checks and reconciles are Temporal workflows, so their progress lives in Temporal and not in the API's memory. The smoke test restarts the API in the middle of a provisioning run and the run still finishes. The hand-written state machines are gone.
- **Starting a workflow once:** the request transaction writes a `workflow-starts` outbox row. The relay starts the workflow under a fixed ID (`provision-<id>`, `deploy-<id>`, …) and Temporal rejects a second start, so relay retries and several API instances can't start it twice.
- **Duplicate jobs and events:** activities send SQS jobs with the deduplication ID `<job>:<action>`. Worker events are signalled into their workflow, which only acts on the event it's waiting for. An event whose workflow is gone is dropped if the job already finished, and redelivered otherwise.
- **Work that never finishes:** a plan gets 30 minutes, an apply 60, a release 30, a drift check 15, and an approval 72 hours. When one runs out, the workflow fails the job, unlocks the workspace and writes the audit log.
- **Two reviewers at once:** a review is a Temporal update. Its validator checks the stage and the four-eyes rule inside the workflow, so only one review can win, and a review after the timeout is refused.
- **No static database password for the API:** the API logs in to Vault with AppRole and gets a Postgres user with a 1 hour lease. At two thirds of the lease it gets a new user, swaps it into the connection pool and lets connections in use finish. It revokes the old lease 30 seconds later and Vault drops the old user. A test sends requests throughout a rotation and none fail.
- **Tables outliving their users:** every Vault-issued user joins a `NOLOGIN` owner role and switches to it on login, so the tables it creates belong to the owner and survive the user being dropped.
- **Terraform without stored database secrets:** the Terraform worker gets a Postgres user with a 30 minute lease for each job. It and the Vault token only exist in the Terraform process's environment, and both are revoked when the run ends.
- **A database user per workload environment:** Terraform creates the environment's database, an owner role, a Vault role, and a Kubernetes auth role bound to the workload's service account in its namespace. The Vault Secrets Operator writes the `<app>-db` Secret and restarts the Rollout when the user rotates. The manifest only refers to the Secret, so no password goes into Git. Users from other environments can't connect to the database.
- **RDS master password:** in RDS mode, Vault receives the master password from Secrets Manager through an ephemeral resource and a write-only argument, so it never lands in Terraform state.
- **Drift findings that leak secrets:** a refresh-only plan reports which attributes changed, never their values. Only one check runs per environment at a time (partial unique index), and releases wait until it finishes, so a release can't be reported as drift.
- **Reconciling the wrong thing:** only a `DRIFTED` environment can be reconciled, the plan always needs four-eyes approval, and a rejected or failed reconcile leaves the environment `DRIFTED`. If Kubernetes drifted too, the last successful release is committed again.

## Roadmap

| Phase | Scope | Status |
|---|---|---|
| 1 | Spring Boot control plane, PostgreSQL schema, OIDC + RBAC, teams, projects, catalog, environment requests, workflows, audit, Docker Compose, CI | ✅ Built and tested |
| 2 | Terraform worker fed by SQS FIFO (with DLQs) through a transactional outbox. AWS provisioning on LocalStack of VPC, subnets, security groups and Route 53, with EKS and RDS PostgreSQL checked by `terraform plan`. S3 remote state with native locking. Plan → four-eyes approval → apply | ✅ Built and tested |
| 3 | Score workloads (`score.yaml`) turned into Helm values, a deployment worker that commits to a GitOps repo, Argo CD and Argo Rollouts on kind, rolling, blue-green and canary releases, automatic rollback on failed health checks, ECR checked by `terraform plan` | ✅ Built and tested |
| 4 | Temporal workflows, HCP Vault dynamic credentials and rotation, drift detection, failure recovery | ✅ Built and tested |
| 5 | Prometheus, Grafana, OpenTelemetry, Loki, cost tracking, usage quotas, multi-tenancy, billing, Next.js dashboard | 🔜 Next |

## Run locally

You need Docker, [kind](https://kind.sigs.k8s.io/) 0.33 and `kubectl`. Java 25 is only needed to run the tests outside Docker.

```bash
cd backend && ./mvnw verify && cd ..                          # 22 tests: PostgreSQL 17 + LocalStack SQS
cd workers/terraform-worker && ./mvnw verify && cd ../..      # 5 Terraform worker tests
cd workers/deployment-worker && ./mvnw verify && cd ../..     # 11 deployment worker tests, against a real Git repo
bash scripts/cluster-up.sh              # kind cluster, local registry on 127.0.0.1:5001, Argo CD, Argo Rollouts, Vault Secrets Operator
docker compose up -d --build --wait     # PostgreSQL x2, Keycloak, LocalStack, Gitea, Temporal, Vault, platform Terraform, API on 127.0.0.1:8090, workers
bash scripts/smoke-test.sh              # 62 end-to-end checks: Terraform on LocalStack, then three releases and a rollback on kind
docker compose run --rm --entrypoint sh platform-init /infrastructure/scripts/plan-paid-services.sh   # EKS, RDS, ECR and RDS Vault connection plan check
(cd infrastructure/terraform/hcp-vault && terraform init -backend=false && terraform test)   # HCP Vault plan with mocked providers
docker compose down -v && bash scripts/cluster-down.sh
```

Gitea is on http://127.0.0.1:3000 (user `devflow`, password `gitops-local-only`), and the GitOps repo is `devflow/gitops`. The Temporal UI is on http://127.0.0.1:8233. Vault is on http://127.0.0.1:8200: `vault-init` initialises and unseals it on every `up`, and keeps the unseal key and root token in the `vault-bootstrap` volume, never in the repository. Run `cluster-up.sh` before Compose: Gitea and the deployment worker join the `kind` Docker network so Argo CD and the worker can reach each other.

The first `up` downloads the AWS provider for Terraform (about 170 MB). It's kept in the `tf-plugins` volume, which `down -v` deletes.

```mermaid
flowchart LR
  subgraph COMPOSE[Docker Compose]
    LS[LocalStack 4.12] --> INIT[platform-init: bootstrap + platform Terraform]
    INIT --> API[DevFlow API]
    INIT --> TW[Terraform worker]
    PG[(PostgreSQL 17)] --> API
    TMP[Temporal dev server] --- API
    VI[vault-init: unseal, engines, AppRoles] --> VT[Vault]
    VT -- API user --> API
    VT -- per-job user --> TW
    VT --- WDB[(Workload PostgreSQL)]
    KC[Keycloak 26.6] --> API
    API -- SQS --> TW
    TW -- SQS --> API
    GT[Gitea] --> GI[gitops-init: repo + chart]
    API -- SQS --> DW[Deployment worker]
    DW -- SQS --> API
    DW -- commit --> GT
  end
  subgraph KIND[kind cluster]
    ARGO[Argo CD] --> RO[Argo Rollouts + workloads]
    VSO[Vault Secrets Operator] -- db Secret --> RO
  end
  VSO -- Kubernetes auth --> VT
  RO --> WDB
  REG[(Registry 127.0.0.1:5001)] --> RO
  GT --> ARGO
  DW -- watch --> RO
  classDef app fill:#00C853,stroke:#00843a,color:#fff
  classDef iac fill:#7B42BC,stroke:#4b2475,color:#fff
  classDef cloud fill:#FFD600,stroke:#a68b00,color:#3d3300
  classDef data fill:#FF9800,stroke:#b36b00,color:#fff
  classDef sec fill:#E53935,stroke:#8e1c1a,color:#fff
  classDef ci fill:#2088FF,stroke:#0b4fa8,color:#fff
  class API,DW,ARGO,RO app
  class INIT,TW,GI,VI iac
  class LS cloud
  class PG,REG,WDB data
  class KC,VT,VSO sec
  class GT,TMP ci
  style COMPOSE fill:#eceff1,stroke:#90a4ae
  style KIND fill:#e3f2fd,stroke:#64b5f6
```

Local Keycloak users (realm `devflow`, client `devflow-cli`). These passwords are for local development only:

| User | Password | Role in the smoke test |
|---|---|---|
| `alice` | `alice-local-only` | Team owner, requests production |
| `dave` | `dave-local-only` | Developer, promoted to maintainer to approve alice's plan |
| `mallory` | `mallory-local-only` | Outsider |
| `admin` | `admin-local-only` | Platform admin (`devflow-admin` realm role) |

```bash
TOKEN=$(curl -s -d grant_type=password -d client_id=devflow-cli -d username=alice -d password=alice-local-only \
  http://localhost:8180/realms/devflow/protocol/openid-connect/token | jq -r .access_token)
```

## CI/CD

| File | Trigger | What it does |
|---|---|---|
| `.github/workflows/ci.yml` | PRs and pushes to `main` | `backend`: `mvn verify` with Testcontainers. `worker`: `mvn verify` for both workers. `terraform`: `fmt -check` and `validate` on every root, plus `terraform test` for HCP Vault with mocked providers. `chart`: `helm lint`, a render for each strategy, and the Vault resources. `stack`: a kind cluster with Argo CD, Argo Rollouts and the Vault Secrets Operator, the full Docker Compose stack with Temporal and Vault, the smoke test, and the EKS, RDS, ECR and RDS Vault connection plan check |

## Status

- **Verified locally:** backend `mvn verify` (22 tests), Terraform worker `mvn verify` (5 tests), deployment worker `mvn verify` (11 tests), `helm lint`, `terraform fmt` and `validate`, and the full stack with real Terraform runs on LocalStack 4.12 and real releases on kind (62/62 smoke checks, plus the EKS, RDS and ECR plan check).
- **Not run against real AWS:** everything is applied to LocalStack and kind. EKS, RDS and ECR are only checked with `terraform plan`.

## Limitations

- The local Keycloak realm enables the password grant so scripts can get tokens. A real deployment would use the authorisation code flow with PKCE for the portal, and client credentials for automation.
- LocalStack's free edition has no EKS, RDS or ECR, so the worker skips RDS and ECR locally (`DEVFLOW_UNSUPPORTED_SERVICES=rds,ecr`) and says so in the plan summary. EKS is off unless `enable_eks=true`.
- If a worker crashes during an apply, the S3 lock file can stay behind and needs a manual `terraform force-unlock`.
- There's no destroy endpoint yet, and a cancelled environment can't be requested again under the same name.
- There's no frontend yet. The brief puts the dashboard after the provisioning engine.
- There's no ingress controller yet, so the `dns` resource resolves to the Route 53 name but no traffic reaches the pods from outside the cluster.
- Canary weights follow the replica count (no traffic router), so with 2 replicas a 25% step really means 1 of 2 pods.
- Rollback only reacts to failed health checks. Metric-based analysis (error rate, latency) needs Prometheus, which comes in Phase 5.
- The application CI pipeline that builds images and pushes them to ECR isn't built. The smoke test builds and pushes to the local registry itself.
- HCP Vault is only checked with `terraform test` and mocked providers. A real `terraform plan` needs an HCP account and service principal, which this project doesn't use.
- Locally, Temporal runs as the dev server with in-memory storage, so restarting the `temporal` container loses running workflows. Production would use Temporal Cloud or a Temporal cluster on its own database.
- Local Vault uses file storage and a single unseal key kept in a Docker volume. HCP Vault manages storage, unsealing and backups in production.
- The Vault Secrets Operator restarts the Rollout when a workload's user rotates, so the pods restart once per lease. A connection pool that reloads credentials in place would avoid that.
- Locally the deployment worker uses a long-lived ServiceAccount token. On EKS it would use a projected token through IRSA or EKS Pod Identity.
- Production deployments need a `MAINTAINER`, but they don't go through four-eyes approval like production infrastructure does.
