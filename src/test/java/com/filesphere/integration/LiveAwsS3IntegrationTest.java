package com.filesphere.integration;

import com.filesphere.service.S3Service;
import com.filesphere.util.FileUtils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Optional live AWS S3 verification test.
 * Excluded from standard "mvn test"; run manually against a configured private bucket via:
 *   FILESPHERE_RUN_LIVE_S3_TESTS=true AWS_REGION=... AWS_S3_BUCKET_NAME=... mvn test -Plive-aws
 */
@Tag("live-aws")
@EnabledIfEnvironmentVariable(named = "FILESPHERE_RUN_LIVE_S3_TESTS", matches = "true")
class LiveAwsS3IntegrationTest {

    @Test
    void liveS3UploadPresignedDownloadAndDeleteLifecycle() throws Exception {
        String region = System.getenv("AWS_REGION");
        String bucket = System.getenv("AWS_S3_BUCKET_NAME");
        assertNotNull(region, "AWS_REGION must be set for live AWS test");
        assertNotNull(bucket, "AWS_S3_BUCKET_NAME must be set for live AWS test");

        try (S3Client client = S3Client.builder()
                     .region(Region.of(region))
                     .credentialsProvider(DefaultCredentialsProvider.create())
                     .build();
             S3Presigner presigner = S3Presigner.builder()
                     .region(Region.of(region))
                     .credentialsProvider(DefaultCredentialsProvider.create())
                     .build()) {
            S3Service service = new S3Service(client, presigner, "s3", bucket, "", "filesphere-storage");
            String key = "live-tests/" + UUID.randomUUID() + "-sample.txt";
            byte[] payload = ("FileSphere live AWS S3 test " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);

            try {
                String versionId = service.uploadObject(key, payload, "text/plain");
                assertNotNull(versionId);

                try (InputStream in = service.getObjectStream(key)) {
                    assertEquals(FileUtils.sha256Hex(payload), FileUtils.sha256Hex(in));
                }

                String presignedUrl = service.generatePresignedDownloadUrl(key, Duration.ofMinutes(2), "sample.txt");
                HttpURLConnection conn = (HttpURLConnection) URI.create(presignedUrl).toURL().openConnection();
                conn.setRequestMethod("GET");
                assertEquals(200, conn.getResponseCode());
                try (InputStream body = conn.getInputStream()) {
                    assertArrayEquals(payload, body.readAllBytes());
                }
            } finally {
                service.deleteObject(key);
            }
        }
    }
}
