package com.devflow.credentials;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The four Vault calls the control plane needs; responses are never logged, they carry tokens and passwords. */
public class VaultClient {

    public record Token(String value, long ttlSeconds) {
    }

    public record DatabaseLogin(String username, String password, String leaseId, long leaseSeconds) {
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String address;
    private final JsonMapper json;

    public VaultClient(String address, JsonMapper json) {
        this.address = address.endsWith("/") ? address.substring(0, address.length() - 1) : address;
        this.json = json;
    }

    public Token appRoleLogin(String roleId, String secretId) {
        JsonNode auth = call("POST", "/v1/auth/approle/login", null, Map.of("role_id", roleId, "secret_id", secretId)).get("auth");
        return new Token(auth.get("client_token").asString(), auth.get("lease_duration").asLong());
    }

    public DatabaseLogin databaseCredentials(Token token, String path) {
        JsonNode body = call("GET", "/v1/" + path, token, null);
        JsonNode data = body.get("data");
        return new DatabaseLogin(data.get("username").asString(), data.get("password").asString(), body.get("lease_id").asString(),
                body.get("lease_duration").asLong());
    }

    /** Revokes the token and every lease it created, so Vault drops the database users it issued. */
    public void revokeSelf(Token token) {
        call("POST", "/v1/auth/token/revoke-self", token, Map.of());
    }

    private JsonNode call(String method, String path, Token token, Map<String, ?> body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(address + path)).timeout(Duration.ofSeconds(10))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (token != null) {
            request.header("X-Vault-Token", token.value());
        }
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("Vault " + method + " " + path + " answered " + response.statusCode());
            }
            return response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
        } catch (IOException e) {
            throw new IllegalStateException("Vault " + method + " " + path + " failed: " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted calling Vault", e);
        }
    }
}
