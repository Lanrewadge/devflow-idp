package com.devflow.deployer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HelmValuesTest {

    static DeploymentJob job(String strategy, Map<String, Object> workload, Map<String, Object> outputs) {
        return new DeploymentJob("m1", "d-1", "w-1", "payments", "payment-service", "staging", "payments-staging",
                "payments-payment-service-staging", "localhost:5001/payment-service:v2", strategy, 2, 1000, 2048, 3, workload, outputs, "DEPLOY", null, null, null);
    }

    static Map<String, Object> workload() {
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("name", "payment-service");
        w.put("containerName", "main");
        w.put("variables", Map.of("PUBLIC_HOSTNAME", "https://${resources.dns.host}/", "APP", "${metadata.name}", "LITERAL", "$${not.resolved}"));
        w.put("requests", Map.of("cpuMillicores", 50, "memoryMib", 32));
        w.put("limits", Map.of("cpuMillicores", 250, "memoryMib", 64));
        w.put("readinessProbe", Map.of("path", "/healthz", "port", 8080));
        w.put("livenessProbe", null);
        w.put("ports", List.of(Map.of("name", "web", "port", 80, "targetPort", 8080)));
        w.put("resources", Map.of("dns", "dns", "db", "postgres"));
        return w;
    }

    @Test
    @SuppressWarnings("unchecked")
    void rendersChartValuesWithResolvedPlaceholders() {
        Map<String, Object> values = HelmValues.render(job("BLUE_GREEN", workload(), Map.of("hostname", "payment-service-staging.payments.devflow.internal")));
        assertThat(values).containsEntry("app", "payment-service").containsEntry("strategy", "blueGreen").containsEntry("replicas", 2)
                .containsEntry("image", "localhost:5001/payment-service:v2").containsEntry("containerPorts", List.of(8080));
        assertThat((List<Map<String, Object>>) values.get("env")).contains(
                Map.of("name", "PUBLIC_HOSTNAME", "value", "https://payment-service-staging.payments.devflow.internal/"),
                Map.of("name", "APP", "value", "payment-service"),
                Map.of("name", "LITERAL", "value", "${not.resolved}"));
        assertThat((Map<String, Object>) values.get("resources")).isEqualTo(Map.of(
                "requests", Map.of("cpu", "50m", "memory", "32Mi"), "limits", Map.of("cpu", "250m", "memory", "64Mi")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void limitsDefaultToTheEnvironmentSize() {
        Map<String, Object> w = workload();
        w.put("requests", null);
        w.put("limits", null);
        w.put("variables", Map.of());
        Map<String, Object> values = HelmValues.render(job("ROLLING", w, Map.of()));
        assertThat(values).containsEntry("strategy", "rolling");
        assertThat((Map<String, Object>) values.get("resources")).isEqualTo(Map.of(
                "requests", Map.of("cpu", "1000m", "memory", "2048Mi"), "limits", Map.of("cpu", "1000m", "memory", "2048Mi")));
    }

    @Test
    void aMissingEnvironmentOutputFailsWithoutRetrying() {
        Map<String, Object> w = workload();
        w.put("variables", Map.of("DB_HOST", "${resources.db.host}"));
        assertThatThrownBy(() -> HelmValues.render(job("CANARY", w, Map.of("hostname", "x"))))
                .isInstanceOf(DeploymentFailedException.class).hasMessageContaining("database_endpoint");
        Map<String, Object> values = HelmValues.render(job("CANARY", w, Map.of("database_endpoint", "db.internal:5432")));
        assertThat(values.get("env")).isEqualTo(List.of(Map.of("name", "DB_HOST", "value", "db.internal")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void databaseCredentialsComeFromTheVaultSyncedSecret() {
        Map<String, Object> w = workload();
        w.put("variables", Map.of("DB_USER", "${resources.db.username}", "DB_PASSWORD", "${resources.db.password}", "DB_NAME", "${resources.db.name}"));
        assertThatThrownBy(() -> HelmValues.render(job("ROLLING", w, Map.of("database_endpoint", "workload-db"))))
                .isInstanceOf(DeploymentFailedException.class).hasMessageContaining("no Vault-issued database user");
        Map<String, Object> values = HelmValues.render(job("ROLLING", w, Map.of("database_endpoint", "workload-db",
                "database_name", "payments_payment_service_staging", "vault_auth_role", "env-payments-payment-service-staging")));
        assertThat((List<Map<String, Object>>) values.get("env")).contains(
                Map.of("name", "DB_USER", "valueFrom", Map.of("secretKeyRef", Map.of("name", "payment-service-db", "key", "username"))),
                Map.of("name", "DB_PASSWORD", "valueFrom", Map.of("secretKeyRef", Map.of("name", "payment-service-db", "key", "password"))),
                Map.of("name", "DB_NAME", "value", "payments_payment_service_staging"));
        assertThat(values).containsEntry("database", Map.of("vaultRole", "env-payments-payment-service-staging"));

        w.put("variables", Map.of("DB_URL", "postgres://${resources.db.username}@x"));
        assertThatThrownBy(() -> HelmValues.render(job("ROLLING", w, Map.of("database_endpoint", "workload-db", "vault_auth_role", "r"))))
                .isInstanceOf(DeploymentFailedException.class).hasMessageContaining("whole value");
    }
}
