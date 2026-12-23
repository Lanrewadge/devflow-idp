package com.devflow.worker;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Runs the Terraform CLI in an isolated copy of the configuration for one job. */
@Component
public class TerraformRunner {

    public static class TerraformException extends RuntimeException {
        public TerraformException(String message) {
            super(message);
        }
    }

    private final WorkerProperties props;
    private final JsonMapper json;

    public TerraformRunner(WorkerProperties props, JsonMapper json) {
        this.props = props;
        this.json = json;
    }

    /** Copies the Terraform tree for this job and writes its backend and variables; returns the root module directory. */
    public Path prepare(JobMessage job, Map<String, Object> variables) {
        Path jobDir = props.workDir().resolve(job.jobId());
        try {
            deleteRecursively(jobDir);
            try (Stream<Path> files = Files.walk(props.terraformRoot())) {
                for (Path source : (Iterable<Path>) files::iterator) {
                    Path relative = props.terraformRoot().relativize(source);
                    if (isLocalArtifact(relative)) {
                        continue;
                    }
                    Path target = jobDir.resolve(relative.toString());
                    if (Files.isDirectory(source)) {
                        Files.createDirectories(target);
                    } else {
                        Files.copy(source, target);
                    }
                }
            }
            Path root = jobDir.resolve("templates/environment");
            Files.writeString(root.resolve("backend.hcl"), backendConfig(job.stateKey()));
            Files.writeString(root.resolve("terraform.tfvars.json"), json.writeValueAsString(variables));
            return root;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String backendConfig(String stateKey) {
        StringBuilder hcl = new StringBuilder()
                .append("bucket       = \"").append(props.stateBucket()).append("\"\n")
                .append("key          = \"").append(stateKey).append("\"\n")
                .append("region       = \"").append(props.region()).append("\"\n")
                .append("encrypt      = true\n")
                .append("use_lockfile = true\n");
        if (props.local()) {
            hcl.append("endpoints                   = { s3 = \"").append(props.awsEndpoint()).append("\" }\n")
                    .append("use_path_style              = true\n")
                    .append("skip_credentials_validation = true\n")
                    .append("skip_requesting_account_id  = true\n")
                    .append("skip_metadata_api_check     = true\n");
        }
        return hcl.toString();
    }

    public String run(Path dir, Duration timeout, String... args) {
        return run(dir, Map.of(), timeout, args);
    }

    /** environment carries credentials, which never go into files in the job directory. */
    public String run(Path dir, Map<String, String> environment, Duration timeout, String... args) {
        List<String> command = new ArrayList<>();
        command.add(props.terraformBinary());
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile());
        builder.environment().put("TF_IN_AUTOMATION", "1");
        builder.environment().put("TF_INPUT", "0");
        if (props.local()) {
            builder.environment().put("AWS_ACCESS_KEY_ID", "test");
            builder.environment().put("AWS_SECRET_ACCESS_KEY", "test");
        }
        builder.environment().putAll(environment);
        try {
            Path out = Files.createTempFile(dir, "terraform-", ".out");
            Path err = Files.createTempFile(dir, "terraform-", ".err");
            builder.redirectOutput(out.toFile()).redirectError(err.toFile());
            Process process = builder.start();
            if (!process.waitFor(timeout.toSeconds(), TimeUnit.SECONDS)) {
                process.destroy();
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
                throw new TerraformException("terraform " + args[0] + " timed out after " + timeout);
            }
            String output = Files.readString(out, StandardCharsets.UTF_8);
            String errors = Files.readString(err, StandardCharsets.UTF_8);
            Files.deleteIfExists(out);
            Files.deleteIfExists(err);
            if (process.exitValue() != 0) {
                throw new TerraformException("terraform " + args[0] + " failed: " + tail(output + "\n" + errors));
            }
            return output;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TerraformException("terraform " + args[0] + " interrupted");
        }
    }

    public void cleanup(JobMessage job) {
        try {
            deleteRecursively(props.workDir().resolve(job.jobId()));
        } catch (IOException ignored) {
            // A leftover directory is replaced on the next run of the same job
        }
    }

    private static boolean isLocalArtifact(Path relative) {
        for (Path part : relative) {
            String name = part.toString();
            if (name.equals(".terraform") || name.endsWith(".tfstate") || name.endsWith(".tfstate.backup") || name.equals("tfplan")) {
                return true;
            }
        }
        return false;
    }

    static String tail(String output) {
        String trimmed = output.strip();
        return trimmed.length() <= 2000 ? trimmed : "…" + trimmed.substring(trimmed.length() - 2000);
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
