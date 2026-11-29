package com.filesphere.integration;

import com.filesphere.config.S3Config;
import com.filesphere.service.S3Service;
import com.filesphere.util.FileUtils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Optional live AWS S3 verification test.
 * Excluded from standard "mvn test"; run manually against a configured private bucket via:
 *   $env:FILESPHERE_RUN_LIVE_S3_TESTS="true"
 *   $env:AWS_PROFILE="filesphere-dev"
 *   $env:AWS_REGION="ap-south-1"
 *   $env:AWS_S3_BUCKET_NAME="filesphere-dev-thevibingteen-2026"
 *   mvn test -Plive-aws
 */
@Tag("live-aws")
@EnabledIfEnvironmentVariable(named = "FILESPHERE_RUN_LIVE_S3_TESTS", matches = "true")
class LiveAwsS3IntegrationTest {

    @Test
    void liveS3UploadPresignedDownloadMultipartAndAbortLifecycle() throws Exception {
        String region = System.getenv("AWS_REGION");
        String bucket = System.getenv("AWS_S3_BUCKET_NAME");
        assertNotNull(region, "AWS_REGION must be set for live AWS test");
        assertNotNull(bucket, "AWS_S3_BUCKET_NAME must be set for live AWS test");

        S3Config config = new S3Config();
        ReflectionTestUtils.setField(config, "region", region);
        ReflectionTestUtils.setField(config, "endpointOverride", "");

        try (S3Client client = config.s3Client();
             S3Presigner presigner = config.s3Presigner()) {
            S3Service service = new S3Service(client, presigner, "s3", bucket, "", "filesphere-storage");
            HttpClient http = HttpClient.newHttpClient();

            // 1. Small single-part upload -> stream download -> presigned URL download -> delete & confirm gone
            String smallKey = "live-tests/" + UUID.randomUUID() + "-sample.txt";
            byte[] smallPayload = ("FileSphere live AWS S3 test " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
            String smallSha = FileUtils.sha256Hex(smallPayload);

            try {
                String versionId = service.uploadObject(smallKey, smallPayload, "text/plain");
                assertNotNull(versionId);

                try (InputStream in = service.getObjectStream(smallKey)) {
                    assertEquals(smallSha, FileUtils.sha256Hex(in));
                }

                String presignedUrl = service.generatePresignedDownloadUrl(smallKey, Duration.ofMinutes(2), "sample.txt");
                HttpResponse<byte[]> getResp = http.send(
                        HttpRequest.newBuilder(URI.create(presignedUrl)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, getResp.statusCode());
                assertArrayEquals(smallPayload, getResp.body());
            } finally {
                service.deleteObject(smallKey);
            }

            S3Exception missingAfterDelete = assertThrows(S3Exception.class, () ->
                    client.headObject(HeadObjectRequest.builder().bucket(bucket).key(smallKey).build()));
            assertEquals(404, missingAfterDelete.statusCode());

            // 2. Real 2-part multipart upload via presigned URLs (5 MB + 1 KB), verify SHA-256 & cleanup
            String mpKey = "live-tests/" + UUID.randomUUID() + "-multipart.bin";
            int part1Len = 5 * 1024 * 1024;
            int part2Len = 1024;
            byte[] part1 = new byte[part1Len];
            byte[] part2 = new byte[part2Len];
            Arrays.fill(part1, (byte) 'A');
            Arrays.fill(part2, (byte) 'B');

            byte[] full = new byte[part1Len + part2Len];
            System.arraycopy(part1, 0, full, 0, part1Len);
            System.arraycopy(part2, 0, full, part1Len, part2Len);
            String fullSha = FileUtils.sha256Hex(full);

            String mpUploadId = service.initiateMultipartUpload(mpKey, "application/octet-stream");
            try {
                String u1 = service.generatePresignedPartUploadUrl(mpKey, mpUploadId, 1, Duration.ofMinutes(5));
                String u2 = service.generatePresignedPartUploadUrl(mpKey, mpUploadId, 2, Duration.ofMinutes(5));

                HttpResponse<Void> p1Resp = http.send(
                        HttpRequest.newBuilder(URI.create(u1))
                                .PUT(HttpRequest.BodyPublishers.ofByteArray(part1)).build(),
                        HttpResponse.BodyHandlers.discarding());
                assertEquals(200, p1Resp.statusCode());
                String etag1 = p1Resp.headers().firstValue("ETag").orElseThrow();

                HttpResponse<Void> p2Resp = http.send(
                        HttpRequest.newBuilder(URI.create(u2))
                                .PUT(HttpRequest.BodyPublishers.ofByteArray(part2)).build(),
                        HttpResponse.BodyHandlers.discarding());
                assertEquals(200, p2Resp.statusCode());
                String etag2 = p2Resp.headers().firstValue("ETag").orElseThrow();

                S3Service.CompletedMultipartResult completed = service.completeMultipartUpload(
                        mpKey,
                        mpUploadId,
                        full.length,
                        List.of(
                                new S3Service.CompletedPartInfo(1, etag1),
                                new S3Service.CompletedPartInfo(2, etag2)),
                        fullSha);
                assertEquals(full.length, completed.sizeBytes());
                assertEquals(fullSha, completed.checksum());
            } finally {
                service.deleteObject(mpKey);
            }

            // 3. Separate incomplete multipart upload -> abort & confirm cleanup
            String abortKey = "live-tests/" + UUID.randomUUID() + "-abort.bin";
            String abortId = service.initiateMultipartUpload(abortKey, "application/octet-stream");
            String abortUrl1 = service.generatePresignedPartUploadUrl(abortKey, abortId, 1, Duration.ofMinutes(5));
            HttpResponse<Void> abortPartResp = http.send(
                    HttpRequest.newBuilder(URI.create(abortUrl1))
                            .PUT(HttpRequest.BodyPublishers.ofByteArray("partial-chunk".getBytes(StandardCharsets.UTF_8))).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(200, abortPartResp.statusCode());

            service.abortMultipartUpload(abortKey, abortId);
            S3Exception noSuchUpload = assertThrows(S3Exception.class, () ->
                    client.listParts(ListPartsRequest.builder().bucket(bucket).key(abortKey).uploadId(abortId).build()));
            assertEquals(404, noSuchUpload.statusCode());
        }
    }
}
