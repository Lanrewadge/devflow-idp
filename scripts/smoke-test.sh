#!/usr/bin/env bash
# End-to-end check of DevFlow with real Keycloak tokens, Terraform on LocalStack and GitOps releases on kind; usage: smoke-test.sh [api-url] [keycloak-url]
set -uo pipefail
BASE=${1:-http://127.0.0.1:8090}
KC=${2:-http://localhost:8180}
FAILED=0
BODY=$(mktemp)
trap 'rm -f "$BODY"' EXIT

token() { # username password -> prints access token
  curl -s --max-time 15 -d grant_type=password -d client_id=devflow-cli -d "username=$1" -d "password=$2" \
    "$KC/realms/devflow/protocol/openid-connect/token" | jq -r .access_token
}
call() { # token method path [json] [idempotency-key] [extra-header]; sets CODE and writes body to $BODY
  local args=(-s -o "$BODY" -w '%{http_code}' --max-time 15 -X "$2")
  [ -n "$1" ] && args+=(-H "Authorization: Bearer $1")
  [ -n "${4:-}" ] && args+=(-H 'Content-Type: application/json' --data "$4")
  [ -n "${5:-}" ] && args+=(-H "Idempotency-Key: $5")
  [ -n "${6:-}" ] && args+=(-H "$6")
  CODE=$(curl "${args[@]}" "$BASE$3" || true)
  CODE=${CODE:-000}
}
expect() { # description expected-code
  if [ "$CODE" = "$2" ]; then echo "PASS  $1 -> $CODE"; else echo "FAIL  $1 -> got $CODE, want $2: $(cat "$BODY")"; FAILED=$((FAILED + 1)); fi
}
check() { # description actual expected
  if [ "$2" = "$3" ]; then echo "PASS  $1"; else echo "FAIL  $1: got $2, want $3"; FAILED=$((FAILED + 1)); fi
}
await_status() { # token workflow-id wanted-status seconds; prints the final status
  local deadline=$((SECONDS + $4)) status=""
  while [ "$SECONDS" -lt "$deadline" ]; do
    call "$1" GET "/api/v1/workflows/$2"
    status=$(jq -r .status "$BODY")
    [ "$status" = "$3" ] && break
    case "$status" in FAILED|CANCELLED) break ;; esac
    sleep 3
  done
  echo "$status"
}
aws_local() { # runs the AWS CLI inside the LocalStack container
  docker compose exec -T localstack awslocal --region eu-west-2 "$@"
}
kube() { # kubectl against the local kind cluster
  "${KUBECTL:-kubectl}" --context kind-devflow "$@"
}
release() { # environment-id image strategy; sets RELEASE to the workflow id
  call "$ALICE" POST "/api/v1/environments/$1/deployments" "{\"image\":\"$2\",\"strategy\":\"$3\"}" "release-$1-$2-$3"
  RELEASE=$(jq -r .workflowId "$BODY")
}
env_body() { # environment cpu
  echo "{\"environment\":\"$1\",\"cloud\":\"aws\",\"region\":\"eu-west-2\",\"resources\":{\"cpu\":\"$2\",\"memory\":\"2Gi\"}}"
}

for i in $(seq 40); do
  call "" GET /actuator/health/readiness
  [ "$CODE" = 200 ] && break
  echo "waiting for $BASE (attempt $i, status $CODE)"
  sleep 3
done
expect "readiness (database reachable)" 200

ALICE=$(token alice alice-local-only)
DAVE=$(token dave dave-local-only)
MALLORY=$(token mallory mallory-local-only)
ADMIN=$(token admin admin-local-only)
check "Keycloak issued tokens for all four users" "$([ ${#ALICE} -gt 100 ] && [ ${#DAVE} -gt 100 ] && [ ${#MALLORY} -gt 100 ] && [ ${#ADMIN} -gt 100 ] && echo yes)" yes

call "" GET /api/v1/me
expect "no token" 401
call "not-a-real-token" GET /api/v1/me
expect "forged token" 401
for t in "$ALICE" "$DAVE" "$MALLORY"; do call "$t" GET /api/v1/me; done
expect "users are provisioned on first sign-in" 200

call "$ALICE" GET /api/v1/catalog
expect "service catalog" 200
call "$ALICE" GET /api/v1/catalog "" "" 'If-None-Match: "catalog-v1"'
expect "catalog revalidation with ETag" 304

TEAM="payments-$(date +%s)"
call "$ALICE" POST /api/v1/teams "{\"slug\":\"$TEAM\",\"name\":\"Payments\"}"
expect "alice creates team $TEAM" 201
call "$ALICE" PUT "/api/v1/teams/$TEAM/members/dave@devflow.local" '{"role":"DEVELOPER"}'
expect "alice adds dave as DEVELOPER" 200

call "$ALICE" POST "/api/v1/teams/$TEAM/projects" '{"name":"payment-service","runtime":"spring-boot","database":"postgresql"}'
expect "register project payment-service" 201
PROJECT=$(jq -r .id "$BODY")

KEY="smoke-$(date +%s)-staging"
call "$ALICE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body staging 1000m)" "$KEY"
expect "request staging environment (async)" 202
WORKFLOW=$(jq -r .workflowId "$BODY")
call "$ALICE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body staging 1)" "$KEY"
expect "retry with the same key replays" 200
check "replay returns the same workflow" "$(jq -r .workflowId "$BODY")" "$WORKFLOW"
call "$ALICE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body staging 2)" "$KEY"
expect "same key with a different body" 409

call "$DAVE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body production 2)" "smoke-$(date +%s)-dave-prod"
expect "developer requests production" 403
call "$DAVE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body development 250m)" "smoke-$(date +%s)-dave-dev"
expect "developer requests development" 202
call "$ALICE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body production 2)" "smoke-$(date +%s)-prod"
expect "owner requests production" 202
check "production needs approval" "$(jq -r .requiresApproval "$BODY")" true

call "$ALICE" GET "/api/v1/workflows/$WORKFLOW"
expect "workflow status" 200
check "workflow was picked up" "$(jq -r '.status | test("PENDING|RUNNING|SUCCEEDED")' "$BODY")" true
STREAM=$(curl -s -N --max-time 3 -H "Authorization: Bearer $ALICE" "$BASE/api/v1/workflows/$WORKFLOW/events" || true)
check "workflow status streams over SSE" "$([ "$(grep -c '^event:status' <<< "$STREAM")" -ge 1 ] && echo yes)" yes

call "$MALLORY" GET "/api/v1/projects/$PROJECT"
expect "outsider cannot see the project" 404
call "$MALLORY" GET "/api/v1/workflows/$WORKFLOW"
expect "outsider cannot see the workflow" 404

call "$ALICE" PATCH "/api/v1/teams/$TEAM" '{"projectQuota":1}'
expect "team owner cannot change quota" 403
call "$ADMIN" PATCH "/api/v1/teams/$TEAM" '{"projectQuota":1}'
expect "platform admin sets quota to 1" 200
call "$ALICE" POST "/api/v1/teams/$TEAM/projects" '{"name":"second-service","runtime":"go"}'
expect "project over quota" 422

call "$ALICE" GET "/api/v1/teams/$TEAM/audit-logs?limit=20"
expect "audit trail" 200
check "audit trail recorded the environment requests" "$(jq '[.items[] | select(.action == "ENVIRONMENT_REQUESTED")] | length' "$BODY")" 3

echo "--- Phase 2: real terraform plan/apply against LocalStack"
check "staging: worker planned and applied it" "$(await_status "$ALICE" "$WORKFLOW" SUCCEEDED 420)" SUCCEEDED
call "$ALICE" GET "/api/v1/workflows/$WORKFLOW"
check "staging: hostname output" "$(jq -r .provisioningJob.outputs.hostname "$BODY")" "payment-service-staging.$TEAM.devflow.internal"
check "staging: plan skipped RDS on LocalStack" "$(jq -r '.provisioningJob.planSummary | contains("RDS skipped")' "$BODY")" true
ENV_ID=$(jq -r .environmentId "$BODY")
call "$ALICE" GET "/api/v1/environments/$ENV_ID"
check "staging: environment READY" "$(jq -r .status "$BODY")" READY
check "staging: resources recorded" "$(jq '[.resources[] | select(.status == "ACTIVE")] | length > 3' "$BODY")" true
SG=$(jq -r '.resources[] | select(.address == "module.environment.aws_security_group.app") | .providerId' "$BODY")
check "staging: security group exists in AWS (LocalStack)" "$(aws_local ec2 describe-security-groups --group-ids "$SG" --query 'SecurityGroups[0].GroupName' --output text 2>/dev/null | tr -d '\r')" "$TEAM-payment-service-staging-app"
ZONE=$(aws_local route53 list-hosted-zones-by-name --dns-name devflow.internal --query 'HostedZones[0].Id' --output text | tr -d '\r')
check "staging: DNS record exists in Route 53" "$(aws_local route53 list-resource-record-sets --hosted-zone-id "$ZONE" --query "ResourceRecordSets[?Name=='payment-service-staging.$TEAM.devflow.internal.'].Type" --output text | tr -d '\r')" CNAME

call "$ALICE" GET "/api/v1/projects/$PROJECT"
DEV_ENV=$(jq -r '.environments[] | select(.name == "development") | .id' "$BODY")
call "$DAVE" GET "/api/v1/environments/$DEV_ENV"
DEV_WF=$(jq -r .latestWorkflowId "$BODY")
check "development: applied without approval" "$(await_status "$DAVE" "$DEV_WF" SUCCEEDED 420)" SUCCEEDED

call "$ALICE" GET "/api/v1/projects/$PROJECT"
PROD_ENV=$(jq -r '.environments[] | select(.name == "production") | .id' "$BODY")
call "$ALICE" GET "/api/v1/environments/$PROD_ENV"
PROD_WF=$(jq -r .latestWorkflowId "$BODY")
check "production: plan waits for approval" "$(await_status "$ALICE" "$PROD_WF" AWAITING_APPROVAL 420)" AWAITING_APPROVAL
call "$ALICE" GET "/api/v1/workflows/$PROD_WF"
PROD_JOB=$(jq -r .provisioningJob.id "$BODY")
check "production: reviewers can see the planned changes" "$(jq '.provisioningJob.planChanges | length > 0' "$BODY")" true
REVIEW='{"decision":"APPROVE","comment":"Reviewed the plan"}'
call "$ALICE" POST "/api/v1/provisioning-jobs/$PROD_JOB/review" "$REVIEW"
expect "production: requester cannot approve their own plan" 403
call "$DAVE" POST "/api/v1/provisioning-jobs/$PROD_JOB/review" "$REVIEW"
expect "production: a developer cannot approve" 403
call "$ALICE" PUT "/api/v1/teams/$TEAM/members/dave@devflow.local" '{"role":"MAINTAINER"}'
expect "alice promotes dave to MAINTAINER" 200
call "$DAVE" POST "/api/v1/provisioning-jobs/$PROD_JOB/review" "$REVIEW"
expect "production: a second maintainer approves" 200
check "production: applied after approval" "$(await_status "$ALICE" "$PROD_WF" SUCCEEDED 420)" SUCCEEDED
call "$ALICE" GET "/api/v1/teams/$TEAM/audit-logs?limit=50"
check "audit trail recorded the approval" "$(jq '[.items[] | select(.action == "PLAN_APPROVED")] | length' "$BODY")" 1

echo "--- Phase 3: Score workload released through Git, Argo CD and Argo Rollouts on kind"
ALICE=$(token alice alice-local-only)
IMAGE=localhost:5001/payment-service
for v in v1 v2; do
  docker build -q --build-arg "VERSION=$v" -t "$IMAGE:$v" examples/payment-service >/dev/null && docker push -q "$IMAGE:$v" >/dev/null
done
docker build -q --build-arg VERSION=v3 --build-arg HEALTHY=false -t "$IMAGE:v3" examples/payment-service >/dev/null && docker push -q "$IMAGE:v3" >/dev/null
check "example images pushed to the local registry" "$(curl -s http://127.0.0.1:5001/v2/payment-service/tags/list | jq -c '.tags | sort')" '["v1","v2","v3"]'

CODE=$(curl -s -o "$BODY" -w '%{http_code}' --max-time 15 -X PUT -H "Authorization: Bearer $ALICE" -H 'Content-Type: application/yaml' \
  --data-binary @examples/payment-service/score.yaml "$BASE/api/v1/projects/$PROJECT/workload")
expect "register score.yaml" 201

release "$ENV_ID" "$IMAGE:v1" ROLLING
expect "staging: release v1 (rolling) is accepted" 202
check "staging: v1 is live" "$(await_status "$ALICE" "$RELEASE" SUCCEEDED 300)" SUCCEEDED
call "$ALICE" GET "/api/v1/workflows/$RELEASE"
COMMIT=$(jq -r .deployment.gitCommit "$BODY")
check "staging: the release is a commit in the GitOps repository" \
  "$(curl -s -o /dev/null -w '%{http_code}' -u devflow:gitops-local-only "http://127.0.0.1:3000/api/v1/repos/devflow/gitops/git/commits/$COMMIT")" 200
check "staging: Rollout runs v1 on 2 ready pods" \
  "$(kube -n "$TEAM-staging" get rollout payment-service -o jsonpath='{.spec.template.spec.containers[0].image} {.status.readyReplicas}')" "$IMAGE:v1 2"
check "staging: hostname injected from the Terraform outputs" \
  "$(kube -n "$TEAM-staging" get rollout payment-service -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="PUBLIC_HOSTNAME")].value}')" \
  "payment-service-staging.$TEAM.devflow.internal"

release "$ENV_ID" "$IMAGE:v2" CANARY
expect "staging: release v2 (canary) is accepted" 202
check "staging: v2 is live after the canary steps" "$(await_status "$ALICE" "$RELEASE" SUCCEEDED 300)" SUCCEEDED
check "staging: Rollout finished all 4 canary steps on v2" \
  "$(kube -n "$TEAM-staging" get rollout payment-service -o jsonpath='{.spec.template.spec.containers[0].image} {.status.currentStepIndex}')" "$IMAGE:v2 4"

release "$ENV_ID" "$IMAGE:v3" BLUE_GREEN
expect "staging: release v3 (blue-green, failing readiness) is accepted" 202
check "staging: v3 fails" "$(await_status "$ALICE" "$RELEASE" FAILED 420)" FAILED
call "$ALICE" GET "/api/v1/workflows/$RELEASE"
check "staging: v3 was rolled back automatically" "$(jq -r .deployment.status "$BODY")" ROLLED_BACK
check "staging: the rollback is a revert commit" "$(jq -r '.deployment.revertCommit | length == 40' "$BODY")" true
check "staging: Rollout is back on v2 with 2 ready pods" \
  "$(kube -n "$TEAM-staging" get rollout payment-service -o jsonpath='{.spec.template.spec.containers[0].image} {.status.readyReplicas}')" "$IMAGE:v2 2"
call "$ALICE" GET "/api/v1/environments/$ENV_ID"
check "staging: environment reports v2 as deployed" "$(jq -r .deployedImage "$BODY")" "$IMAGE:v2"
call "$ALICE" GET "/api/v1/environments/$ENV_ID/deployments"
check "staging: release history" "$(jq -c '[.[].status]' "$BODY")" '["ROLLED_BACK","SUCCEEDED","SUCCEEDED"]'
call "$ALICE" GET "/api/v1/teams/$TEAM/audit-logs?limit=100"
check "audit trail recorded the rollback" "$(jq '[.items[] | select(.action == "DEPLOYMENT_ROLLED_BACK")] | length' "$BODY")" 1

echo "--- Phase 4: Temporal workflows, Vault-issued database credentials, drift detection and reconcile"
temporal() { # Temporal CLI inside the dev server container
  docker compose exec -T temporal temporal "$@"
}
psql_in() { # compose-service user database sql -> prints the result
  docker compose exec -T "$1" psql -U "$2" -d "$3" -tAc "$4" | tr -d '\r'
}
eventually() { # seconds expected command...; prints the command's last output
  local deadline=$((SECONDS + $1)) want=$2 out=""
  shift 2
  while :; do
    out=$("$@" 2>/dev/null)
    if [ "$out" = "$want" ] || [ "$SECONDS" -ge "$deadline" ]; then break; fi
    sleep 5
  done
  echo "$out"
}
await_api() {
  for i in $(seq 40); do
    call "" GET /actuator/health/readiness
    [ "$CODE" = 200 ] && break
    sleep 3
  done
}
refresh_tokens() { # Keycloak access tokens last 5 minutes and the drift section runs longer
  ALICE=$(token alice alice-local-only)
  DAVE=$(token dave dave-local-only)
  ADMIN=$(token admin admin-local-only)
}
drift_check() { # environment-id idempotency-key; sets CHECK to the latest check after it finishes
  call "$ALICE" POST "/api/v1/environments/$1/drift-checks" "" "$2"
  expect "drift check requested ($2)" 202
  await_status "$ALICE" "$(jq -r .workflowId "$BODY")" SUCCEEDED 300 >/dev/null
  call "$ALICE" GET "/api/v1/environments/$1/drift-checks?limit=1"
  CHECK=$(jq -c '.[0]' "$BODY")
  [ "$(jq -r .status <<< "$CHECK")" = DRIFTED ] || [ "$(jq -r .status <<< "$CHECK")" = CLEAN ] || echo "      check: $CHECK"
}

ALICE=$(token alice alice-local-only)
DAVE=$(token dave dave-local-only)
ADMIN=$(token admin admin-local-only)
call "$ALICE" GET "/api/v1/workflows/$WORKFLOW"
check "staging: provisioning ran as a Temporal workflow" "$(jq -r .engineWorkflowId "$BODY")" "provision-$WORKFLOW"
check "Temporal history shows it completed" \
  "$(temporal workflow describe --workflow-id "provision-$WORKFLOW" --output json | jq -r .workflowExecutionInfo.status | grep -ci completed)" 1
check "the drift sweep is scheduled in Temporal" "$(temporal schedule describe --schedule-id devflow-drift-sweep >/dev/null 2>&1 && echo yes)" yes

call "$ALICE" GET /api/v1/admin/database-credentials
expect "only platform admins see the control plane's database user" 403
call "$ADMIN" GET /api/v1/admin/database-credentials
expect "control plane database credentials" 200
OLD_USER=$(jq -r .username "$BODY")
check "the API runs as a Vault-issued Postgres user" "$([[ $OLD_USER == v-approle-devflow-* ]] && echo yes)" yes
call "$ADMIN" POST /api/v1/admin/database-credentials/rotate
expect "admin rotates them on demand" 200
check "rotation swapped in a new Postgres user" "$(jq -r --arg old "$OLD_USER" '.username != $old and (.username | startswith("v-approle-devflow-"))' "$BODY")" true
call "$ALICE" GET "/api/v1/projects/$PROJECT"
expect "requests keep working on the new user" 200
check "the old user is dropped after the grace period" \
  "$(eventually 120 0 psql_in db devflow devflow "SELECT count(*) FROM pg_roles WHERE rolname = '$OLD_USER'")" 0

call "$ADMIN" PATCH "/api/v1/teams/$TEAM" '{"projectQuota":2}'
expect "platform admin raises the quota to 2" 200
call "$ALICE" POST "/api/v1/teams/$TEAM/projects" '{"name":"ledger-service","runtime":"go","database":"postgresql"}'
expect "register project ledger-service" 201
LEDGER=$(jq -r .id "$BODY")
call "$DAVE" POST "/api/v1/projects/$LEDGER/environments" "$(env_body development 250m)" "smoke-$(date +%s)-ledger-dev"
expect "ledger-service: request development" 202
LEDGER_WF=$(jq -r .workflowId "$BODY")
docker compose restart backend >/dev/null 2>&1
await_api
expect "control plane restarted mid-workflow" 200
check "ledger-service: the workflow carried on after the restart" "$(await_status "$DAVE" "$LEDGER_WF" SUCCEEDED 420)" SUCCEEDED
call "$DAVE" GET "/api/v1/workflows/$LEDGER_WF"
LEDGER_ENV=$(jq -r .environmentId "$BODY")
LEDGER_DB=$(jq -r .provisioningJob.outputs.database_name "$BODY")
check "ledger-service: Vault role for the environment" "$(jq -r .provisioningJob.outputs.vault_auth_role "$BODY")" "env-$TEAM-ledger-service-development"
call "$DAVE" GET "/api/v1/environments/$LEDGER_ENV"
check "ledger-service: credentials are issued by Vault" "$(jq -r .databaseCredentials.provider "$BODY")" VAULT

LEDGER_IMAGE=localhost:5001/ledger-service:v1
docker build -q -t "$LEDGER_IMAGE" examples/ledger-service >/dev/null && docker push -q "$LEDGER_IMAGE" >/dev/null
CODE=$(curl -s -o "$BODY" -w '%{http_code}' --max-time 15 -X PUT -H "Authorization: Bearer $ALICE" -H 'Content-Type: application/yaml' \
  --data-binary @examples/ledger-service/score.yaml "$BASE/api/v1/projects/$LEDGER/workload")
expect "register ledger-service score.yaml" 201
release "$LEDGER_ENV" "$LEDGER_IMAGE" ROLLING
expect "ledger-service: release v1 is accepted" 202
check "ledger-service: v1 is live" "$(await_status "$ALICE" "$RELEASE" SUCCEEDED 300)" SUCCEEDED
LEDGER_NS="$TEAM-development"
secret() { # key -> decoded value of the Secret the Vault Secrets Operator keeps in sync
  kube -n "$LEDGER_NS" get secret ledger-service-db -o "jsonpath={.data.$1}" | base64 -d
}
check "ledger-service: DB_PASSWORD comes from the synced Secret, not the manifest" \
  "$(kube -n "$LEDGER_NS" get rollout ledger-service -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="DB_PASSWORD")].valueFrom.secretKeyRef.name}')" ledger-service-db
DB_USER=$(secret username)
check "ledger-service: Vault issued a user through Kubernetes auth" "$([[ $DB_USER == v-kubernet-* ]] && echo yes)" yes
check "ledger-service: the synced credentials log in and act as the database owner" \
  "$(docker compose exec -T -e PGPASSWORD="$(secret password)" workload-db psql -h 127.0.0.1 -U "$DB_USER" -d "$LEDGER_DB" -qtAc 'CREATE TABLE IF NOT EXISTS entries (id int); SELECT current_user' | tr -d '\r')" "${LEDGER_DB}_owner"
check "ledger-service: other environments' users cannot connect" \
  "$(docker compose exec -T -e PGPASSWORD="$(secret password)" workload-db psql -h 127.0.0.1 -U "$DB_USER" -d "${TEAM//-/_}_payment_service_staging" -tAc 'SELECT 1' >/dev/null 2>&1 && echo connected || echo refused)" refused
rotated() { [ "$(secret username)" != "$DB_USER" ] && echo yes; }
check "ledger-service: the Secret gets a new user before the lease runs out" "$(eventually 240 yes rotated)" yes
check "ledger-service: the old user is revoked when its lease ends" \
  "$(eventually 180 0 psql_in workload-db postgres postgres "SELECT count(*) FROM pg_roles WHERE rolname = '$DB_USER'")" 0

refresh_tokens
drift_check "$ENV_ID" "smoke-$ENV_ID-drift-before"
check "staging: an untouched environment has no drift" "$(jq -r .status <<< "$CHECK")" CLEAN
[ "$(jq -r .status <<< "$CHECK")" = CLEAN ] || echo "      findings: $(jq -c '[.terraform[], .kubernetes[]]' <<< "$CHECK")"
aws_local ec2 create-tags --resources "$SG" --tags Key=owner,Value=changed-by-hand >/dev/null
VALUES="http://127.0.0.1:3000/api/v1/repos/devflow/gitops/contents/apps/$TEAM/payment-service/staging/values.yaml"
FILE=$(curl -s -u devflow:gitops-local-only "$VALUES")
EDITED=$(jq -r .content <<< "$FILE" | base64 -d | sed "s|^image: .*|image: \"$IMAGE:v1\"|" | base64 -w0)
check "someone commits an image straight to the GitOps repository" \
  "$(curl -s -o /dev/null -w '%{http_code}' -u devflow:gitops-local-only -X PUT -H 'Content-Type: application/json' \
    --data "{\"message\":\"Hotfix by hand\",\"sha\":$(jq .sha <<< "$FILE"),\"content\":\"$EDITED\"}" "$VALUES")" 200
staging_image() { kube -n "$TEAM-staging" get rollout payment-service -o jsonpath='{.spec.template.spec.containers[0].image}'; }
check "Argo CD synced the out-of-band commit" "$(eventually 120 "$IMAGE:v1" staging_image)" "$IMAGE:v1"
drift_check "$ENV_ID" "smoke-$ENV_ID-drift-tampered"
check "staging: drift detected" "$(jq -r .status <<< "$CHECK")" DRIFTED
check "staging: Terraform drift names the security group" \
  "$(jq '[.terraform[] | select(.address == "module.environment.aws_security_group.app")] | length' <<< "$CHECK")" 1
check "staging: Kubernetes drift names the GitOps commit and the Rollout" \
  "$(jq -c '[.kubernetes[] | select(.field == "image") | .kind] | sort' <<< "$CHECK")" '["GitOps","Rollout"]'
call "$ALICE" GET "/api/v1/environments/$ENV_ID"
check "staging: environment is DRIFTED" "$(jq -r .status "$BODY")" DRIFTED
release "$ENV_ID" "$IMAGE:v2" ROLLING
expect "staging: no releases while DRIFTED" 409

refresh_tokens
call "$ALICE" POST "/api/v1/environments/$ENV_ID/reconcile" "" "smoke-$ENV_ID-reconcile"
expect "staging: reconcile requested" 202
RECONCILE=$(jq -r .workflowId "$BODY")
RECONCILE_JOB=$(jq -r .provisioningJobId "$BODY")
check "staging: reconcile always needs approval" "$(jq -r .requiresApproval "$BODY")" true
check "staging: reconcile plan waits for approval" "$(await_status "$ALICE" "$RECONCILE" AWAITING_APPROVAL 420)" AWAITING_APPROVAL
refresh_tokens
call "$ALICE" POST "/api/v1/provisioning-jobs/$RECONCILE_JOB/review" "$REVIEW"
expect "staging: requester cannot approve their own reconcile" 403
call "$DAVE" POST "/api/v1/provisioning-jobs/$RECONCILE_JOB/review" "$REVIEW"
expect "staging: a second maintainer approves" 200
check "staging: reconcile finished" "$(await_status "$ALICE" "$RECONCILE" SUCCEEDED 600)" SUCCEEDED
refresh_tokens
call "$ALICE" GET "/api/v1/environments/$ENV_ID"
check "staging: environment is READY again" "$(jq -r .status "$BODY")" READY
check "staging: the hand-added tag is gone" \
  "$(aws_local ec2 describe-security-groups --group-ids "$SG" --query "length(SecurityGroups[0].Tags[?Key=='owner'])" --output text | tr -d '\r')" 0
check "staging: Rollout is back on the last DevFlow release" "$(eventually 180 "$IMAGE:v2" staging_image)" "$IMAGE:v2"
drift_check "$ENV_ID" "smoke-$ENV_ID-drift-after"
check "staging: no drift after reconcile" "$(jq -r .status <<< "$CHECK")" CLEAN
call "$ALICE" GET "/api/v1/teams/$TEAM/audit-logs?limit=200"
check "audit trail recorded drift and reconcile" \
  "$(jq -c '[.items[] | select(.action | test("^(DRIFT_DETECTED|ENVIRONMENT_RECONCILED)$")) | .action] | unique' "$BODY")" '["DRIFT_DETECTED","ENVIRONMENT_RECONCILED"]'

echo
if [ "$FAILED" -eq 0 ]; then echo "All smoke checks passed"; else echo "$FAILED smoke check(s) failed"; exit 1; fi
