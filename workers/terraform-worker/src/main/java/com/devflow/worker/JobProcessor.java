package com.devflow.worker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import tools.jackson.databind.json.JsonMapper;

/** Plans, applies and drift-checks one job; plans are stored once and applied exactly as reviewed. */
@Component
public class JobProcessor {

    private static final Logger log = LoggerFactory.getLogger(JobProcessor.class);

    private final TerraformRunner terraform;
    private final EventPublisher events;
    private final S3Client s3;
    private final WorkerProperties props;
    private final JsonMapper json;

    public JobProcessor(TerraformRunner terraform, EventPublisher events, S3Client s3, WorkerProperties props, JsonMapper json) {
        this.terraform = terraform;
        this.events = events;
        this.s3 = s3;
        this.props = props;
        this.json = json;
    }

    public void process(JobMessage job, int attempt) {
        switch (job.action()) {
            case "PLAN" -> plan(job, attempt);
            case "APPLY" -> apply(job, attempt);
            case "DRIFT_CHECK" -> driftCheck(job, attempt);
            default -> throw new IllegalArgumentException("Unknown action " + job.action());
        }
    }

    @SuppressWarnings("unchecked")
    void plan(JobMessage job, int attempt) {
        // A redelivered PLAN must not replace a plan that may already be under review
        Optional<String> stored = read(summaryKey(job));
        if (stored.isPresent()) {
            Map<String, Object> summary = json.readValue(stored.get(), Map.class);
            events.publish(WorkerEvent.of(job.jobId(), "PLANNED", attempt)
                    .withPlan((String) summary.get("text"), (List<Map<String, Object>>) summary.get("changes")));
            return;
        }
        events.publish(WorkerEvent.of(job.jobId(), "PLAN_STARTED", attempt));
        Map<String, Object> variables = variables(job);
        Path root = terraform.prepare(job, variables);
        try (VaultSession vault = VaultSession.open(props.vault(), json)) {
            Map<String, String> env = vault.environment();
            terraform.run(root, env, props.planTimeout(), "init", "-no-color", "-input=false", "-backend-config=backend.hcl");
            terraform.run(root, env, props.planTimeout(), "plan", "-no-color", "-input=false", "-lock-timeout=60s", "-out=tfplan");
            TerraformJson.PlanSummary plan = TerraformJson.plan(json, terraform.run(root, env, props.planTimeout(), "show", "-no-color", "-json", "tfplan"));
            String text = plan.text() + skippedNote(variables);
            byte[] planFile = Files.readAllBytes(root.resolve("tfplan"));
            s3.putObject(r -> r.bucket(props.stateBucket()).key(job.planKey()).serverSideEncryption("AES256"), RequestBody.fromBytes(planFile));
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("text", text);
            summary.put("changes", plan.changes());
            summary.put("sha256", sha256(planFile));
            s3.putObject(r -> r.bucket(props.stateBucket()).key(summaryKey(job)).serverSideEncryption("AES256"),
                    RequestBody.fromString(json.writeValueAsString(summary)));
            log.info("Planned job {} ({}): {}", job.jobId(), job.workspace(), text);
            events.publish(WorkerEvent.of(job.jobId(), "PLANNED", attempt).withPlan(text, plan.changes()));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } finally {
            terraform.cleanup(job);
        }
    }

    @SuppressWarnings("unchecked")
    void apply(JobMessage job, int attempt) {
        // Applying twice would fail on a stale plan, so a finished job just reports its recorded result again
        Optional<String> done = read(resultKey(job));
        if (done.isPresent()) {
            Map<String, Object> result = json.readValue(done.get(), Map.class);
            List<WorkerEvent.Resource> resources = ((List<Map<String, Object>>) result.get("resources")).stream()
                    .map(m -> new WorkerEvent.Resource((String) m.get("address"), (String) m.get("type"), (String) m.get("providerId"))).toList();
            events.publish(WorkerEvent.of(job.jobId(), "APPLIED", attempt).withResult(resources, (Map<String, Object>) result.get("outputs")));
            return;
        }
        events.publish(WorkerEvent.of(job.jobId(), "APPLY_STARTED", attempt));
        Path root = terraform.prepare(job, variables(job));
        try (VaultSession vault = VaultSession.open(props.vault(), json)) {
            Map<String, String> env = vault.environment();
            byte[] planFile = s3.getObjectAsBytes(r -> r.bucket(props.stateBucket()).key(job.planKey())).asByteArray();
            Map<String, Object> summary = json.readValue(read(summaryKey(job)).orElseThrow(), Map.class);
            if (!sha256(planFile).equals(summary.get("sha256"))) {
                throw new TerraformRunner.TerraformException("Stored plan does not match the reviewed plan checksum; refusing to apply");
            }
            Files.write(root.resolve("tfplan"), planFile);
            terraform.run(root, env, props.planTimeout(), "init", "-no-color", "-input=false", "-backend-config=backend.hcl");
            terraform.run(root, env, props.applyTimeout(), "apply", "-no-color", "-input=false", "-lock-timeout=60s", "tfplan");
            // Baseline for drift checks: state as the cloud reads it back right after this apply
            terraform.run(root, env, props.planTimeout(), "apply", "-refresh-only", "-auto-approve", "-no-color", "-input=false", "-lock-timeout=60s");
            List<WorkerEvent.Resource> resources = TerraformJson.stateResources(json, terraform.run(root, env, props.planTimeout(), "show", "-no-color", "-json"));
            Map<String, Object> outputs = TerraformJson.outputs(json, terraform.run(root, env, props.planTimeout(), "output", "-no-color", "-json"));
            s3.putObject(r -> r.bucket(props.stateBucket()).key(resultKey(job)).serverSideEncryption("AES256"),
                    RequestBody.fromString(json.writeValueAsString(Map.of("resources", resources, "outputs", outputs))));
            log.info("Applied job {} ({}): {} resources", job.jobId(), job.workspace(), resources.size());
            events.publish(WorkerEvent.of(job.jobId(), "APPLIED", attempt).withResult(resources, outputs));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } finally {
            terraform.cleanup(job);
        }
    }

    /** A refresh-only plan compares the post-apply baseline with the real resources; it never writes state, so it is safe at any time. */
    void driftCheck(JobMessage job, int attempt) {
        Path root = terraform.prepare(job, variables(job));
        try (VaultSession vault = VaultSession.open(props.vault(), json)) {
            Map<String, String> env = vault.environment();
            terraform.run(root, env, props.planTimeout(), "init", "-no-color", "-input=false", "-backend-config=backend.hcl");
            terraform.run(root, env, props.planTimeout(), "plan", "-refresh-only", "-no-color", "-input=false", "-lock-timeout=60s", "-out=drift.tfplan");
            List<Map<String, Object>> drift = TerraformJson.drift(json, terraform.run(root, env, props.planTimeout(), "show", "-no-color", "-json", "drift.tfplan"));
            // Addresses and attribute names only, never values
            log.info("Drift check {} ({}): {} drifted resources {}", job.jobId(), job.workspace(), drift.size(),
                    drift.stream().map(d -> d.get("address") + "" + d.get("changedAttributes")).toList());
            events.publish(WorkerEvent.of(job.jobId(), "DRIFT_CHECKED", attempt).withDrift(drift));
        } finally {
            terraform.cleanup(job);
        }
    }

    Map<String, Object> variables(JobMessage job) {
        Map<String, Object> variables = new LinkedHashMap<>(job.variables());
        variables.put("state_bucket", props.stateBucket());
        variables.put("local_endpoint", props.local() ? props.awsEndpoint() : "");
        variables.put("enable_rds", props.supports("rds"));
        variables.put("enable_ecr", props.supports("ecr"));
        WorkerProperties.Databases databases = props.databases();
        if (databases != null) {
            variables.put("workload_db_host", databases.workloadHost() == null ? "" : databases.workloadHost());
            variables.put("database_credentials_ttl", databases.credentialsTtlSeconds());
            variables.put("database_credentials_max_ttl", databases.credentialsMaxTtlSeconds());
        }
        return variables;
    }

    private String skippedNote(Map<String, Object> variables) {
        List<String> skipped = new ArrayList<>();
        if (Boolean.FALSE.equals(variables.get("enable_rds")) && "postgresql".equals(variables.get("database"))) {
            skipped.add("RDS");
        }
        if (Boolean.FALSE.equals(variables.get("enable_ecr"))) {
            skipped.add("ECR");
        }
        return skipped.stream().map(s -> " (" + s + " skipped: not available on this target)").reduce("", String::concat);
    }

    private Optional<String> read(String key) {
        try {
            return Optional.of(s3.getObjectAsBytes(r -> r.bucket(props.stateBucket()).key(key)).asUtf8String());
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        }
    }

    private static String summaryKey(JobMessage job) {
        return "plans/" + job.jobId() + ".json";
    }

    private static String resultKey(JobMessage job) {
        return "results/" + job.jobId() + ".json";
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
