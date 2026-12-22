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

echo
if [ "$FAILED" -eq 0 ]; then echo "All smoke checks passed"; else echo "$FAILED smoke check(s) failed"; exit 1; fi
