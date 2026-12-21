package com.devflow.worker;

import java.net.URI;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(WorkerProperties.class)
public class AwsConfig {

    private static AwsCredentialsProvider credentials(WorkerProperties props) {
        return props.local() ? StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"))
                : DefaultCredentialsProvider.builder().build();
    }

    @Bean(destroyMethod = "close")
    SqsClient sqsClient(WorkerProperties props) {
        var builder = SqsClient.builder().region(Region.of(props.region())).credentialsProvider(credentials(props));
        return props.local() ? builder.endpointOverride(URI.create(props.awsEndpoint())).build() : builder.build();
    }

    @Bean(destroyMethod = "close")
    S3Client s3Client(WorkerProperties props) {
        var builder = S3Client.builder().region(Region.of(props.region())).credentialsProvider(credentials(props));
        return props.local() ? builder.endpointOverride(URI.create(props.awsEndpoint())).forcePathStyle(true).build() : builder.build();
    }
}
