package com.devflow.deployer;

import java.util.Map;

/** The message the control plane publishes for one release; the workload is the normalised score.yaml. */
public record DeploymentJob(String messageId, String deploymentId, String workflowId, String team, String project,
                            String environment, String namespace, String application, String image, String strategy,
                            int replicas, int cpuMillicores, int memoryMib, int workloadVersion,
                            Map<String, Object> workload, Map<String, Object> outputs) {

    /** Where this environment's desired state lives in the GitOps repository. */
    public String directory() {
        return "apps/" + team + "/" + project + "/" + environment;
    }
}
