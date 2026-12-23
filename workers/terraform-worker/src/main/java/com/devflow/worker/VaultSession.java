package com.devflow.worker;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One job's Vault login: the Terraform process gets VAULT_TOKEN and a short-lived Postgres admin user through its
 * environment only, so neither reaches a plan file or the logs; close() revokes the token, and with it the user.
 */
public class VaultSession implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(VaultSession.class);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private final String address;
    private final JsonMapper json;
    private final String token;
    private final Map<String, String> environment = new LinkedHashMap<>();

    private VaultSession(String address, JsonMapper json, String token) {
        this.address = address;
        this.json = json;
        this.token = token;
    }

    /** Without Vault the providers still need an address; nothing contacts it unless a Vault resource exists. */
    public static VaultSession open(WorkerProperties.Vault vault, JsonMapper json) {
        if (vault == null || !vault.enabled()) {
            VaultSession none = new VaultSession(null, json, null);
            none.environment.put("VAULT_ADDR", vault == null || vault.address() == null ? "http://127.0.0.1:8200" : vault.address());
            none.environment.put("VAULT_TOKEN", "vault-disabled");
            return none;
        }
        JsonNode login = call(vault.address(), json, "POST", "/v1/auth/approle/login", null,
                Map.of("role_id", read(vault.roleIdFile()), "secret_id", read(vault.secretIdFile())));
        VaultSession session = new VaultSession(vault.address(), json, login.path("auth").path("client_token").asString());
        try {
            JsonNode creds = call(vault.address(), json, "GET", "/v1/" + vault.databaseCredentialsPath(), session.token, null).path("data");
            session.environment.put("VAULT_ADDR", vault.address());
            session.environment.put("VAULT_TOKEN", session.token);
            session.environment.put("PGUSER", creds.path("username").asString());
            session.environment.put("PGPASSWORD", creds.path("password").asString());
            return session;
        } catch (RuntimeException e) {
            session.close();
            throw e;
        }
    }

    public Map<String, String> environment() {
        return environment;
    }

    @Override
    public void close() {
        if (token == null) {
            return;
        }
        try {
            call(address, json, "POST", "/v1/auth/token/revoke-self", token, Map.of());
        } catch (RuntimeException e) {
            log.warn("Revoking the job's Vault token failed; it expires on its own: {}", e.getMessage());
        }
    }

    private static JsonNode call(String address, JsonMapper json, String method, String path, String token, Map<String, ?> body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(address + path)).timeout(Duration.ofSeconds(10))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (token != null) {
            request.header("X-Vault-Token", token);
        }
        try {
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("Vault " + method + " " + path + " answered " + response.statusCode());
            }
            return response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
        } catch (IOException e) {
            throw new UncheckedIOException("Vault " + method + " " + path + " failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted calling Vault", e);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file).trim();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }
}
