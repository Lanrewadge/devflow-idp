package com.devflow.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class TerraformJsonTest {

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void planSummaryCountsRealChangesAndSkipsNoOps() {
        String plan = """
                {"resource_changes": [
                  {"address": "module.environment.aws_security_group.app", "type": "aws_security_group", "change": {"actions": ["create"]}},
                  {"address": "module.environment.aws_route53_record.app", "type": "aws_route53_record", "change": {"actions": ["update"]}},
                  {"address": "module.environment.aws_db_instance.this[0]", "type": "aws_db_instance", "change": {"actions": ["delete", "create"]}},
                  {"address": "data.terraform_remote_state.platform", "type": "terraform_remote_state", "change": {"actions": ["read"]}},
                  {"address": "module.environment.aws_security_group.db[0]", "type": "aws_security_group", "change": {"actions": ["no-op"]}}
                ]}
                """;
        TerraformJson.PlanSummary summary = TerraformJson.plan(json, plan);
        assertThat(summary.text()).isEqualTo("2 to add, 1 to change, 1 to destroy");
        assertThat(summary.changes()).hasSize(3);
        assertThat(summary.changes().get(2).get("actions")).isEqualTo(List.of("delete", "create"));
    }

    @Test
    void stateResourcesWalkChildModulesAndSkipDataSources() {
        String state = """
                {"values": {"root_module": {
                  "resources": [{"address": "data.terraform_remote_state.platform", "mode": "data", "type": "terraform_remote_state", "values": {}}],
                  "child_modules": [{"resources": [
                    {"address": "module.environment.aws_security_group.app", "mode": "managed", "type": "aws_security_group", "values": {"id": "sg-0abc"}},
                    {"address": "module.environment.aws_route53_record.app", "mode": "managed", "type": "aws_route53_record", "values": {"id": "Z1_app_CNAME"}}
                  ]}]
                }}}
                """;
        List<WorkerEvent.Resource> resources = TerraformJson.stateResources(json, state);
        assertThat(resources).extracting(WorkerEvent.Resource::providerId).containsExactly("sg-0abc", "Z1_app_CNAME");
    }

    @Test
    void outputsHideSensitiveValues() {
        String outputs = """
                {"hostname": {"sensitive": false, "type": "string", "value": "payment-service-staging.payments.devflow.internal"},
                 "database_endpoint": {"sensitive": false, "type": "string", "value": null},
                 "token": {"sensitive": true, "type": "string", "value": "secret"}}
                """;
        assertThat(TerraformJson.outputs(json, outputs))
                .containsEntry("hostname", "payment-service-staging.payments.devflow.internal")
                .containsEntry("database_endpoint", null)
                .doesNotContainKey("token");
    }

    @Test
    void backendConfigUsesNativeS3LockingAndLocalEndpoint() {
        WorkerProperties local = new WorkerProperties("eu-west-2", "http://localstack:4566", "jobs.fifo", "events.fifo", "devflow-terraform-state",
                Path.of("/tf"), Path.of("/work"), "terraform", 3, Duration.ofSeconds(10), Duration.ofMinutes(10), Duration.ofMinutes(30), List.of("rds"),
                new WorkerProperties.Vault(false, null, null, null, null), new WorkerProperties.Databases("workload-db", 60, 120));
        String hcl = new TerraformRunner(local, json).backendConfig("devflow/payments/api/staging/terraform.tfstate");
        assertThat(hcl).contains("use_lockfile = true").contains("key          = \"devflow/payments/api/staging/terraform.tfstate\"")
                .contains("endpoints                   = { s3 = \"http://localstack:4566\" }");
        assertThat(local.supports("rds")).isFalse();
        assertThat(local.supports("ec2")).isTrue();
    }

    @Test
    void driftReportsChangedAttributeNamesButNeverValues() {
        String plan = """
                {"resource_drift": [
                  {"address": "module.environment.aws_security_group.app", "type": "aws_security_group",
                   "change": {"actions": ["update"], "before": {"name": "app", "tags": {}}, "after": {"name": "app", "tags": {"owner": "someone"}}}},
                  {"address": "module.environment.aws_route53_record.app", "type": "aws_route53_record",
                   "change": {"actions": ["delete"], "before": {"name": "app"}, "after": null}},
                  {"address": "module.database_access[0].postgresql_role.owner[0]", "type": "postgresql_role",
                   "change": {"actions": ["no-op"], "before": {}, "after": {}}}
                ]}
                """;
        List<Map<String, Object>> drift = TerraformJson.drift(json, plan);
        assertThat(drift).hasSize(2);
        assertThat(drift.get(0)).containsEntry("changedAttributes", List.of("tags")).containsEntry("actions", List.of("update"));
        assertThat(drift.get(1)).containsEntry("actions", List.of("delete"));
        assertThat(drift.toString()).doesNotContain("someone");
        assertThat(TerraformJson.drift(json, "{}")).isEmpty();
    }

    @Test
    void emptyValuesReadBackDifferentlyAreNotDrift() {
        String plan = """
                {"resource_drift": [
                  {"address": "module.database_access[0].vault_policy.app", "type": "vault_policy",
                   "change": {"actions": ["update"], "before": {"name": "p", "namespace": null, "rules": []},
                              "after": {"name": "p", "namespace": "", "rules": null, "extra": {"list": []}}}}
                ]}
                """;
        assertThat(TerraformJson.drift(json, plan)).isEmpty();
    }

    @Test
    void aTagAddedToABaselinedSecurityGroupIsTheOnlyDrift() {
        String rules = """
                [{"cidr_blocks": [], "description": "PostgreSQL from the app only", "from_port": 5432, "protocol": "tcp",
                  "security_groups": ["sg-app"], "self": false, "to_port": 5432}]""";
        String plan = """
                {"resource_drift": [
                  {"address": "module.environment.aws_security_group.app", "type": "aws_security_group",
                   "change": {"actions": ["update"],
                              "before": {"id": "sg-app", "ingress": %1$s, "egress": [],
                                         "tags": {"devflow:environment": "staging"}, "tags_all": {"devflow:environment": "staging"}},
                              "after": {"id": "sg-app", "ingress": %1$s, "egress": [],
                                        "tags": {"devflow:environment": "staging", "hand-added": "yes"},
                                        "tags_all": {"devflow:environment": "staging", "hand-added": "yes"}}}}
                ]}
                """.formatted(rules);
        List<Map<String, Object>> drift = TerraformJson.drift(json, plan);
        assertThat(drift).hasSize(1);
        assertThat(drift.get(0)).containsEntry("address", "module.environment.aws_security_group.app")
                .containsEntry("changedAttributes", List.of("tags", "tags_all"));
        assertThat(drift.toString()).doesNotContain("hand-added");
    }

    @Test
    void planChecksumIsStable() {
        assertThat(JobProcessor.sha256("plan".getBytes())).isEqualTo(JobProcessor.sha256("plan".getBytes())).hasSize(64);
    }
}
