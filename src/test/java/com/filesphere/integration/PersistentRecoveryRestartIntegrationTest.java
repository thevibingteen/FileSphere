package com.filesphere.integration;

import com.filesphere.FileSphereApplication;
import com.filesphere.entity.*;
import com.filesphere.repository.*;
import com.filesphere.service.S3Service;
import com.filesphere.util.FileUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies real persistent database survival across application restarts using
 * file-backed H2 ("local-demo" profile behavior) and automatic startup recovery
 * of interrupted COMPLETING sessions, contrasting volatile in-memory behavior.
 */
class PersistentRecoveryRestartIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void persistentFileBackedDb_retainsSessionAcrossRestartAndStartupSchedulerRecoversMissingMetadata() {
        String dbFile = tempDir.resolve("filesphere-demo-restart").toAbsolutePath().toString().replace("\\", "/");
        String storageDir = tempDir.resolve("storage").toAbsolutePath().toString();
        String encKey = Base64.getEncoder().encodeToString(new byte[32]);

        byte[] p1 = "PERSISTENT-PART-ONE-".getBytes(StandardCharsets.UTF_8);
        byte[] p2 = "PART-TWO-FINAL".getBytes(StandardCharsets.UTF_8);
        byte[] full = "PERSISTENT-PART-ONE-PART-TWO-FINAL".getBytes(StandardCharsets.UTF_8);
        String expectedSha = FileUtils.sha256Hex(full);

        String sessionId = "restart-rec-" + UUID.randomUUID();
        String s3Key = "users/1/folders/root/" + UUID.randomUUID() + "-movie-restart.mkv";

        // 1. Context #1: User created & S3 completed multipart assembly, then crashed right before Phase C DB commit
        try (ConfigurableApplicationContext ctx1 = startDemoContext(dbFile, storageDir, encKey)) {
            UserRepository users = ctx1.getBean(UserRepository.class);
            MultipartUploadSessionRepository sessions = ctx1.getBean(MultipartUploadSessionRepository.class);
            S3Service s3 = ctx1.getBean(S3Service.class);

            User user = new User();
            user.setName("Demo Owner");
            user.setEmail("demo-restart@example.com");
            user.setPassword("hashed");
            user.setRole(Role.USER);
            user.setStorageQuotaBytes(10L * 1024 * 1024 * 1024);
            User savedUser = users.saveAndFlush(user);

            String uploadId = s3.initiateMultipartUpload(s3Key, "video/x-matroska");
            var r1 = s3.uploadLocalMultipartPart(uploadId, 1, new ByteArrayInputStream(p1));
            var r2 = s3.uploadLocalMultipartPart(uploadId, 2, new ByteArrayInputStream(p2));
            s3.completeMultipartUpload(
                    s3Key,
                    uploadId,
                    full.length,
                    List.of(
                            new S3Service.CompletedPartInfo(1, r1.eTag()),
                            new S3Service.CompletedPartInfo(2, r2.eTag())),
                    expectedSha);

            MultipartUploadSession staleSession = new MultipartUploadSession();
            staleSession.setSessionId(sessionId);
            staleSession.setOwner(savedUser);
            staleSession.setQuotaOwner(savedUser);
            staleSession.setS3Key(s3Key);
            staleSession.setS3UploadId(uploadId);
            staleSession.setOriginalName("movie-restart.mkv");
            staleSession.setContentType("video/x-matroska");
            staleSession.setDeclaredSize((long) full.length);
            staleSession.setPartSizeBytes(5L * 1024 * 1024);
            staleSession.setTotalParts(2);
            staleSession.setStatus(MultipartUploadStatus.COMPLETING);
            staleSession.setFinalizationKey(UUID.randomUUID().toString());
            staleSession.setFinalizationPhase("VERIFYING_INTEGRITY");
            staleSession.setFinalizationStartedAt(LocalDateTime.now().minusMinutes(5));
            staleSession.setReservedBytesActive(true);
            staleSession.setLastActivityAt(LocalDateTime.now().minusMinutes(5));
            staleSession.setExpiresAt(LocalDateTime.now().plusHours(48));
            sessions.saveAndFlush(staleSession);

            // File metadata is still absent before restart recovery
            assertTrue(ctx1.getBean(FileRepository.class).findByS3Key(s3Key).isEmpty());
        }

        // 2. Context #2: Restart against the SAME file-backed DB -> ApplicationReadyEvent recovers automatically!
        try (ConfigurableApplicationContext ctx2 = startDemoContext(dbFile, storageDir, encKey)) {
            FileRepository files = ctx2.getBean(FileRepository.class);
            FileVersionRepository versions = ctx2.getBean(FileVersionRepository.class);
            ActivityLogRepository logs = ctx2.getBean(ActivityLogRepository.class);
            MultipartUploadSessionRepository sessions = ctx2.getBean(MultipartUploadSessionRepository.class);

            MultipartUploadSession recovered = sessions.findByS3Key(s3Key).orElseThrow();
            assertEquals(MultipartUploadStatus.COMPLETED, recovered.getStatus());
            assertFalse(recovered.isReservedBytesActive());
            assertNotNull(recovered.getCompletedFileId());

            File persistedFile = files.findByS3Key(s3Key).orElseThrow();
            assertEquals(recovered.getCompletedFileId(), persistedFile.getId());
            assertEquals("movie-restart.mkv", persistedFile.getOriginalName());
            assertEquals(expectedSha, persistedFile.getChecksum());
            assertEquals(full.length, persistedFile.getSize());

            List<FileVersion> persistedVersions = versions.findByFileIdOrderByVersionNumberDesc(persistedFile.getId());
            assertEquals(1, persistedVersions.size());
            assertEquals(expectedSha, persistedVersions.get(0).getChecksum());

            assertTrue(logs.findByUserIdOrderByCreatedAtDesc(
                    recovered.getOwner().getId(), org.springframework.data.domain.PageRequest.of(0, 10))
                    .stream().anyMatch(a -> a.getAction() == ActivityAction.UPLOAD
                            && a.getDescription().contains("movie-restart.mkv")));
        }

        // 3. Contrast with an ephemeral in-memory DB context: it starts empty cleanly (no leaked data)
        try (ConfigurableApplicationContext memCtx = new SpringApplicationBuilder(FileSphereApplication.class)
                .profiles("test")
                .properties(
                        "spring.main.web-application-type=none",
                        "spring.datasource.url=jdbc:h2:mem:mem_contrast_" + UUID.randomUUID() + ";MODE=MySQL",
                        "JWT_SECRET=contrast-test-secret-key-at-least-64-characters-long-for-hs256-000",
                        "app.storage.local-dir=" + storageDir,
                        "app.storage.local-encryption-key=" + encKey,
                        "aws.s3.multipart-cleanup-interval-ms=3600000",
                        "aws.s3.multipart-recovery-interval-ms=3600000")
                .run("--spring.datasource.url=jdbc:h2:mem:mem_contrast_" + UUID.randomUUID() + ";MODE=MySQL")) {
            assertTrue(memCtx.getBean(FileRepository.class).findByS3Key(s3Key).isEmpty());
            assertTrue(memCtx.getBean(MultipartUploadSessionRepository.class).findByS3Key(s3Key).isEmpty());
        }
    }

    private ConfigurableApplicationContext startDemoContext(String dbFile, String storageDir, String encKey) {
        return new SpringApplicationBuilder(FileSphereApplication.class)
                .profiles("local-demo")
                .properties(
                        "spring.main.web-application-type=none",
                        "DEMO_DB_URL=jdbc:h2:file:" + dbFile + ";MODE=MySQL;DB_CLOSE_ON_EXIT=TRUE",
                        "DEMO_DB_USERNAME=sa",
                        "DEMO_DB_PASSWORD=",
                        "JWT_SECRET=demo-restart-secret-key-at-least-64-characters-long-for-hs256-123",
                        "app.storage.provider=local",
                        "app.storage.local-dir=" + storageDir,
                        "app.storage.local-encryption-key=" + encKey,
                        "app.upload.finalization-stale-seconds=0",
                        "aws.s3.multipart-cleanup-interval-ms=3600000",
                        "aws.s3.multipart-recovery-interval-ms=3600000")
                .run();
    }
}
