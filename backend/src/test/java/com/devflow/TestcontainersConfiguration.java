package com.devflow;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgresContainer() {
		return new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));
	}

	@Bean
	LocalStackContainer localStackContainer() {
		return new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.12")).withServices("sqs");
	}

	@Bean
	DynamicPropertyRegistrar awsProperties(LocalStackContainer localStack) {
		return registry -> {
			registry.add("devflow.aws.endpoint", () -> localStack.getEndpoint().toString());
			registry.add("devflow.aws.region", localStack::getRegion);
			registry.add("devflow.messaging.create-queues", () -> "true");
		};
	}

}
