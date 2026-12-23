package com.devflow.credentials;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.json.JsonMapper;

/** With devflow.vault.enabled the control plane has no static database password: Vault issues every user the pool logs in as. */
@Configuration
@ConditionalOnProperty(name = "devflow.vault.enabled", havingValue = "true")
@EnableConfigurationProperties(VaultProperties.class)
public class VaultDataSourceConfig {

    @Bean(destroyMethod = "shutdown")
    public VaultDatabaseCredentials vaultDatabaseCredentials(VaultProperties properties, JsonMapper json) {
        return new VaultDatabaseCredentials(new VaultClient(properties.address(), json), properties);
    }

    @Bean
    @ConfigurationProperties("spring.datasource.hikari")
    public HikariDataSource dataSource(DataSourceProperties properties, VaultDatabaseCredentials credentials) {
        VaultClient.DatabaseLogin login = credentials.initial();
        HikariDataSource dataSource = properties.initializeDataSourceBuilder().type(HikariDataSource.class)
                .username(login.username()).password(login.password()).build();
        credentials.attach(dataSource);
        return dataSource;
    }

    @Bean
    public RotationTimer rotationTimer(VaultDatabaseCredentials credentials) {
        return new RotationTimer(credentials);
    }

    public static class RotationTimer {

        private final VaultDatabaseCredentials credentials;

        RotationTimer(VaultDatabaseCredentials credentials) {
            this.credentials = credentials;
        }

        @Scheduled(fixedDelayString = "${devflow.vault.check-interval:PT15S}")
        public void tick() {
            credentials.rotateIfDue();
        }
    }
}
