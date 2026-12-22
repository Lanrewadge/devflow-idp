package com.devflow.deployer;

/** A failure that retrying cannot fix, such as a workload that needs an output the environment does not have. */
public class DeploymentFailedException extends RuntimeException {

    public DeploymentFailedException(String message) {
        super(message);
    }
}
