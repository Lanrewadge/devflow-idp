package com.devflow.deployer;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Read-only Kubernetes access with a service-account token; the same layout as in-cluster credentials (token and ca.crt). */
@Component
public class KubernetesApi {

    private final DeployerProperties props;
    private final JsonMapper json;
    private HttpClient client;

    public KubernetesApi(DeployerProperties props, JsonMapper json) {
        this.props = props;
        this.json = json;
    }

    public Optional<Map<String, Object>> rollout(String namespace, String name) {
        return get("/apis/argoproj.io/v1alpha1/namespaces/" + namespace + "/rollouts/" + name);
    }

    /** An Argo CD Application, for its sync status. */
    public Optional<Map<String, Object>> application(String namespace, String name) {
        return get("/apis/argoproj.io/v1alpha1/namespaces/" + namespace + "/applications/" + name);
    }

    @SuppressWarnings("unchecked")
    private Optional<Map<String, Object>> get(String path) {
        try {
            // Re-read each call: projected service-account tokens rotate
            String token = Files.readString(props.kubernetesCredentials().resolve("token")).trim();
            HttpRequest request = HttpRequest.newBuilder(URI.create(props.kubernetesApi() + path))
                    .header("Authorization", "Bearer " + token).header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(15)).GET().build();
            HttpResponse<String> response = client().send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return Optional.empty();
            }
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Kubernetes API " + path + " returned " + response.statusCode() + ": " + response.body());
            }
            return Optional.of(json.readValue(response.body(), Map.class));
        } catch (IOException e) {
            throw new UncheckedIOException("Kubernetes API " + props.kubernetesApi() + " unreachable: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }

    private synchronized HttpClient client() {
        if (client == null) {
            client = HttpClient.newBuilder().sslContext(trusting(props.kubernetesCredentials().resolve("ca.crt")))
                    .connectTimeout(Duration.ofSeconds(10)).build();
        }
        return client;
    }

    private static SSLContext trusting(Path caFile) {
        try (InputStream in = Files.newInputStream(caFile)) {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int i = 0;
            for (var cert : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                store.setCertificateEntry("ca-" + i++, cert);
            }
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            return context;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the cluster CA " + caFile + ": " + e.getMessage(), e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Invalid cluster CA " + caFile, e);
        }
    }
}
