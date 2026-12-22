package com.devflow.deployer;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(DeployerProperties.class)
public class DeploymentWorkerApplication {

    public static void main(String[] args) {
        SpringApplication.run(DeploymentWorkerApplication.class, args);
    }
}
