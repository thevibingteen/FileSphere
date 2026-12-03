package com.filesphere.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;

/**
 * Configures AWS SDK v2 S3Client and S3Presigner when STORAGE_PROVIDER=s3.
 * Uses DefaultCredentialsProvider (supporting AWS CLI login_session / signin,
 * IAM roles, environment variables, or shared profiles without hardcoded secrets).
 */
@Configuration
@ConditionalOnProperty(name = "app.storage.provider", havingValue = "s3")
public class S3Config {

    @Value("${aws.region:ap-south-1}")
    private String region;

    @Value("${aws.s3.endpoint-override:}")
    private String endpointOverride;

    @Bean
    public S3Client s3Client() {
        Region awsRegion = resolveRegion();
        S3ClientBuilder builder = S3Client.builder()
                .region(awsRegion)
                .credentialsProvider(DefaultCredentialsProvider.builder().build());

        if (endpointOverride != null && !endpointOverride.isBlank()) {
            builder.endpointOverride(URI.create(endpointOverride.trim()))
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build());
        }
        return builder.build();
    }

    @Bean
    public S3Presigner s3Presigner() {
        Region awsRegion = resolveRegion();
        S3Presigner.Builder builder = S3Presigner.builder()
                .region(awsRegion)
                .credentialsProvider(DefaultCredentialsProvider.builder().build());

        if (endpointOverride != null && !endpointOverride.isBlank()) {
            builder.endpointOverride(URI.create(endpointOverride.trim()))
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build());
        }
        return builder.build();
    }

    private Region resolveRegion() {
        String trimmed = region != null ? region.trim() : "";
        if (trimmed.isEmpty() || !trimmed.matches("^[a-z0-9-]+$")) {
            throw new IllegalStateException(
                    "Invalid AWS_REGION configuration: specify a valid AWS region (for example 'ap-south-1').");
        }
        return Region.of(trimmed);
    }
}
