package com.devflow.deployer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Compares what runs, and what Git asks for, with the last release DevFlow made; reads only, never changes the cluster or Git. */
@Component
public class DriftInspector {

    static final String ARGOCD_NAMESPACE = "argocd";

    private final GitOpsRepository git;
    private final KubernetesApi kubernetes;

    public DriftInspector(GitOpsRepository git, KubernetesApi kubernetes) {
        this.git = git;
        this.kubernetes = kubernetes;
    }

    public List<Map<String, Object>> inspect(DeploymentJob job) {
        Optional<String> values = git.current(job.directory() + "/values.yaml");
        return findings(job, values.map(DeploymentProcessor::imageOf), kubernetes.rollout(job.namespace(), job.project()),
                kubernetes.application(ARGOCD_NAMESPACE, job.application()));
    }

    static List<Map<String, Object>> findings(DeploymentJob job, Optional<String> gitImage, Optional<Map<String, Object>> rollout,
                                              Optional<Map<String, Object>> application) {
        List<Map<String, Object>> found = new ArrayList<>();
        String expected = job.expectedImage();
        // Someone committed to the environment's directory without going through DevFlow
        String inGit = gitImage.orElse(null);
        if (!expected.equals(inGit)) {
            found.add(finding("GitOps", job.directory() + "/values.yaml", "image", expected, inGit));
        }
        if (rollout.isEmpty()) {
            found.add(finding("Rollout", job.namespace() + "/" + job.project(), "exists", "true", "false"));
        } else {
            String running = image(rollout.get());
            if (!expected.equals(running)) {
                found.add(finding("Rollout", job.namespace() + "/" + job.project(), "image", expected, running));
            }
        }
        // OutOfSync means the cluster was changed by hand and Argo CD has not put it back yet
        String sync = application.map(a -> String.valueOf(path(a, "status", "sync", "status"))).orElse(null);
        if (!"Synced".equals(sync)) {
            found.add(finding("Application", ARGOCD_NAMESPACE + "/" + job.application(), "sync", "Synced", sync));
        }
        return found;
    }

    @SuppressWarnings("unchecked")
    private static String image(Map<String, Object> rollout) {
        Object containers = path(rollout, "spec", "template", "spec", "containers");
        if (containers instanceof List<?> list && !list.isEmpty() && list.getFirst() instanceof Map<?, ?> first) {
            return String.valueOf(((Map<String, Object>) first).get("image"));
        }
        return null;
    }

    private static Object path(Map<String, Object> root, String... keys) {
        Object current = root;
        for (String key : keys) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(key);
        }
        return current;
    }

    private static Map<String, Object> finding(String kind, String name, String field, String expected, String actual) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("kind", kind);
        f.put("name", name);
        f.put("field", field);
        f.put("expected", expected);
        f.put("actual", actual);
        return f;
    }
}
