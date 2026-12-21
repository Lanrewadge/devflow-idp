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

DevFlow lets developers request infrastructure themselves instead of raising tickets with a DevOps team. A developer registers a service, asks for a `staging` environment on AWS, and gets back a workflow ID to follow. The platform then provisions the environment with Terraform and deploys the service to Kubernetes.

The control plane is a **modular monolith** written in **Java 25 and Spring Boot 4**. The slow, risky work (Terraform runs and deployments) runs in separate worker services that talk to it through Amazon SQS. This repository contains **Phase 1, the platform foundation**, and **Phase 2, the provisioning engine**.

## Architecture

DevFlow follows the five-plane layout of an Internal Developer Platform on AWS. DevFlow itself is the **platform orchestrator** in the middle, and it's built here from scratch rather than bought. Solid boxes are built and tested. Dashed boxes are planned for later phases.

The resource plane runs on **LocalStack 4.12** for now, so the whole loop works without an AWS account. EKS and RDS are written in Terraform and checked with `terraform plan`, but LocalStack's free edition can't run them, so they stay dashed.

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
    TP[Temporal]
    ARGO[Argo CD]
  end

  subgraph RP[Resource plane]
    direction LR
    EKS[Amazon EKS]
    RDS[(Amazon RDS PostgreSQL)]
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
    VAULT[HCP Vault]
  end

  DEV -- OIDC token --> ORC
  UI -.-> ORC
  APP -.-> CI
  CI -. push image .-> ECR
  ECR -.-> ORC
  ORC --- PG
  ORC -- validates JWT --> KC
  ORC -- jobs via outbox --> Q
  Q --> TW
  TW -- status events --> Q
  Q -.-> DW
  ORC -.-> TP
  PLAT --> TW
  TW -. terraform apply .-> EKS
  TW -.-> RDS
  TW -- terraform apply --> R53
  TW -- state, lock, plans --> S3
  DW -. Score to Helm .-> ARGO
  ARGO -.-> EKS
  ORC -. dynamic credentials .-> VAULT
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
  class PG,S3 data
  class KC sec
  class Q ci
  class PLAT,TW iac
  class R53 cloud
  class UI,DW,ARGO,OBS appPlanned
  class APP,CI,ECR,TP ciPlanned
  class EKS cloudPlanned
  class RDS dataPlanned
  class VAULT secPlanned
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
| Registry and CD | **Amazon ECR**, **Argo CD** | GitOps deployments to EKS |
| Resources | **EKS**, **RDS PostgreSQL**, **Route 53**, S3 state | Compute, data, DNS and Terraform remote state |
| Identity | **Keycloak** (OIDC) | Standard tokens. Any OIDC provider works |
| Secrets | **HCP Vault** | Short-lived dynamic database credentials, rotation and audited access, on any cloud |
| Observability | **Prometheus, Grafana, OpenTelemetry, Loki** | Works the same on AWS and Azure, and is the standard for Kubernetes |

### Requesting an environment

The API never holds an HTTP request open while Terraform runs. It records the request, queues a job and returns `202 Accepted` straight away with a workflow ID to poll or stream.

```mermaid
sequenceDiagram
  autonumber
  participant D as Developer
  participant A as DevFlow API
  participant P as PostgreSQL
  participant Q as SQS FIFO queues
  participant W as Terraform worker
  participant S as S3 state and plans
  participant R as Reviewer
  D->>A: POST /projects/{id}/environments + Idempotency-Key
  A->>A: Validate against the catalog, check role (production needs MAINTAINER)
  A->>P: Advisory lock on (user, key), replay if the key was seen
  A->>P: One transaction: environment, workspace, workflow, QUEUED job, audit log, outbox row
  A-->>D: 202 Accepted, Location: /workflows/{id}
  A-)Q: Outbox relay publishes PLAN (message group = workspace)
  Q-)W: Deliver the job, DLQ after 5 receives
  W->>S: terraform init and plan, store the plan and its SHA-256
  W-)Q: PLANNED event with the change summary
  Q-)A: State machine records the plan
  alt production
    A-->>D: status AWAITING_APPROVAL
    R->>A: POST /provisioning-jobs/{id}/review (a MAINTAINER who is not the requester)
  end
  A-)Q: APPLY
  Q-)W: Deliver the job
  W->>S: Check the SHA-256, apply the stored plan under the S3 state lock
  W-)Q: SUCCEEDED event with outputs and resources
  Q-)A: Environment READY, resources recorded, workspace unlocked, audit log
  A-->>D: event: status SUCCEEDED (Server-Sent Events)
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
| ✅ Reviews | `POST /provisioning-jobs/{id}/review` | **Four-eyes** command: `{"decision":"APPROVE"}` or `REJECT`, by a `MAINTAINER` or `OWNER` who didn't request the job |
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
- **Secrets:** the `secrets_metadata` table only holds references, never values. Vault paths will be added with the Phase 4 migration.

## Hard problems handled in Phase 2

- **Lost jobs:** the job and an `outbox_events` row are written in the same transaction. A relay publishes unsent rows to SQS using `FOR UPDATE SKIP LOCKED`, so a crash after the commit can't lose a job, and several API instances can relay at once.
- **Ordering:** SQS FIFO with the workspace as the message group. Jobs for one workspace run in order, and different workspaces run in parallel.
- **Duplicate delivery:** SQS delivers at least once. Every worker event has an ID stored in `processed_events`, and each transition checks the job's current status, so a repeated event changes nothing. The worker reuses a stored plan or apply result instead of running Terraform twice.
- **Approving one plan and applying another:** apply runs the exact plan file saved at plan time, after checking its SHA-256. Reviewers approve what will actually run.
- **Four-eyes approval:** production plans wait in `AWAITING_APPROVAL`. The requester can't approve their own plan, a `DEVELOPER` gets `403`, an outsider gets `404`, and a second review gets `409`. Rejecting cancels the environment and frees the workspace.
- **Retries and poison messages:** failed attempts back off through the visibility timeout (10s, 20s, 40s). After 3 attempts the job fails and the workspace is unlocked. A message that keeps failing goes to the dead-letter queue after 5 receives.
- **Slow Terraform runs:** the worker extends the message's visibility every 60 seconds while Terraform runs, so a long apply isn't handed to a second worker.
- **State locking:** the S3 backend uses native lock files (`use_lockfile`), so no DynamoDB lock table is needed.
- **Secrets:** RDS uses `manage_master_user_password`, so the password lives in Secrets Manager and never in Terraform state. Sensitive outputs are hidden from the API.

The full schema is in [docs/database.md](docs/database.md), with 15 tables.

## Roadmap

| Phase | Scope | Status |
|---|---|---|
| 1 | Spring Boot control plane, PostgreSQL schema, OIDC + RBAC, teams, projects, catalog, environment requests, workflows, audit, Docker Compose, CI | ✅ Built and tested |
| 2 | Terraform worker fed by SQS FIFO (with DLQs) through a transactional outbox. AWS provisioning on LocalStack of VPC, subnets, security groups and Route 53, with EKS and RDS PostgreSQL checked by `terraform plan`. S3 remote state with native locking. Plan → four-eyes approval → apply | ✅ Built and tested |
| 3 | Score workloads (`score.yaml`) turned into Helm releases, images in ECR, Argo CD GitOps, rolling, blue-green and canary releases, automatic rollback | 🔜 Next |
| 4 | Temporal workflows, HCP Vault dynamic credentials and rotation, drift detection, failure recovery | Planned |
| 5 | Prometheus, Grafana, OpenTelemetry, Loki, cost tracking, usage quotas, multi-tenancy, billing, Next.js dashboard | Planned |

## Run locally

You need Docker. Java 25 is only needed to run the tests outside Docker.

```bash
cd backend && ./mvnw verify && cd ..                       # 15 integration tests: PostgreSQL 17 + LocalStack SQS
cd workers/terraform-worker && ./mvnw verify && cd ../..   # 5 worker tests
docker compose up -d --build --wait     # PostgreSQL, Keycloak, LocalStack, platform Terraform, API on 127.0.0.1:8090, worker
bash scripts/smoke-test.sh              # 44 end-to-end checks, including real Terraform runs on LocalStack
docker compose run --rm --entrypoint sh platform-init /infrastructure/scripts/plan-paid-services.sh   # EKS and RDS plan check
docker compose down -v
```

The first `up` downloads the AWS provider for Terraform (about 170 MB). It's kept in the `tf-plugins` volume, which `down -v` deletes.

```mermaid
flowchart LR
  LS[LocalStack 4.12] --> INIT[platform-init: bootstrap + platform Terraform]
  INIT --> API[DevFlow API]
  INIT --> TW[Terraform worker]
  PG[(PostgreSQL 17)] --> API
  KC[Keycloak 26.6] --> API
  API -- SQS --> TW
  TW -- SQS --> API
  classDef app fill:#00C853,stroke:#00843a,color:#fff
  classDef iac fill:#7B42BC,stroke:#4b2475,color:#fff
  classDef cloud fill:#FFD600,stroke:#a68b00,color:#3d3300
  classDef data fill:#FF9800,stroke:#b36b00,color:#fff
  classDef sec fill:#E53935,stroke:#8e1c1a,color:#fff
  class API app
  class INIT,TW iac
  class LS cloud
  class PG data
  class KC sec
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
| `.github/workflows/ci.yml` | PRs and pushes to `main` | `backend`: `mvn verify` with Testcontainers. `worker`: `mvn verify`. `terraform`: `fmt -check` and `validate` on every root. `stack`: the full Docker Compose stack, the smoke test and the EKS and RDS plan check |

## Status

- **Verified locally:** backend `mvn verify` (15 integration tests), worker `mvn verify` (5 tests), `terraform fmt` and `validate`, and the Docker Compose stack with real Terraform runs on LocalStack 4.12 (44/44 smoke checks, plus the EKS and RDS plan check).
- **Not run against real AWS:** everything is applied to LocalStack. EKS and RDS are only checked with `terraform plan`.

## Limitations

- The local Keycloak realm enables the password grant so scripts can get tokens. A real deployment would use the authorisation code flow with PKCE for the portal, and client credentials for automation.
- LocalStack's free edition has no EKS or RDS, so the worker skips RDS locally (`DEVFLOW_UNSUPPORTED_SERVICES=rds`) and says so in the plan summary. EKS is off unless `enable_eks=true`.
- If a worker crashes during an apply, the S3 lock file can stay behind and needs a manual `terraform force-unlock`.
- There's no destroy endpoint yet, and a cancelled environment can't be requested again under the same name.
- There's no frontend yet. The brief puts the dashboard after the provisioning engine.
