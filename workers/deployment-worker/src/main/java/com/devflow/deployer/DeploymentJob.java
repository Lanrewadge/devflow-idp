package com.devflow.deployer;

import java.util.Map;

/**
 * A message from the control plane: kind DEPLOY is one release, with the normalised score.yaml as workload;
 * kind DRIFT_CHECK compares the cluster with the last release (checkId, expectedImage), changes nothing and carries no sizing fields.
 */
public record DeploymentJob(String messageId, String deploymentId, String workflowId, String team, String project,
                            String environment, String namespace, String application, String image, String strategy,
                            Integer replicas, Integer cpuMillicores, Integer memoryMib, Integer workloadVersion,
                            Map<String, Object> workload, Map<String, Object> outputs,
                            String kind, String checkId, String expectedImage, String expectedDeploymentId) {

    /** Where this environment's desired state lives in the GitOps repository. */
    public String directory() {
        return "apps/" + team + "/" + project + "/" + environment;
    }

    public boolean driftCheck() {
        return "DRIFT_CHECK".equals(kind);
    }
}
