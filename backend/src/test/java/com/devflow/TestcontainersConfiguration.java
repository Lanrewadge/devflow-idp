package com.devflow;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

	// Temporal's single-binary dev server; its own type, so it can be injected next to the other containers
	static class TemporalContainer extends GenericContainer<TemporalContainer> {

		TemporalContainer() {
			super(DockerImageName.parse("temporalio/temporal:1.11.0"));
			withCommand("server", "start-dev", "--ip", "0.0.0.0", "--headless");
			withExposedPorts(7233);
			waitingFor(Wait.forLogMessage(".*Temporal Server:.*", 1));
		}

		String target() {
			return getHost() + ":" + getMappedPort(7233);
		}
	}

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
	TemporalContainer temporalContainer() {
		return new TemporalContainer();
	}

	@Bean
	DynamicPropertyRegistrar awsProperties(LocalStackContainer localStack, TemporalContainer temporal) {
		return registry -> {
			registry.add("devflow.aws.endpoint", () -> localStack.getEndpoint().toString());
			registry.add("devflow.aws.region", localStack::getRegion);
			registry.add("devflow.messaging.create-queues", () -> "true");
			registry.add("devflow.temporal.target", temporal::target);
			registry.add("devflow.temporal.drift.schedule-enabled", () -> "false");
		};
	}

}
