package com.filesphere.integration;

import com.filesphere.FileSphereApplication;
import com.filesphere.entity.ActivityAction;
import com.filesphere.entity.AlertSeverity;
import com.filesphere.entity.AlertStatus;
import com.filesphere.entity.File;
import com.filesphere.entity.MultipartUploadSession;
import com.filesphere.entity.MultipartUploadStatus;
import com.filesphere.entity.Role;
import com.filesphere.entity.SecurityAlert;
import com.filesphere.entity.User;
import com.filesphere.repository.ActivityLogRepository;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.MultipartUploadSessionRepository;
import com.filesphere.repository.SecurityAlertRepository;
import com.filesphere.repository.SecurityBehaviorEventRepository;
import com.filesphere.repository.UserRepository;
import com.filesphere.service.FileService;
import com.filesphere.service.S3Service;
import com.filesphere.util.FileUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies persistent ransomware security alerts survive full application restart
 * against a persistent file-backed database (local-demo profile behavior) while
 * background multipart recovery after restart never generates false alerts.
 */
class PersistentSecurityAlertRestartIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void securityAlertsPersistAcrossApplicationRestart_whileBackgroundRecoveryCreatesNoAlert() {
        String dbFile = tempDir.resolve("filesphere-security-restart").toAbsolutePath().toString().replace("\\", "/");
        String storageDir = tempDir.resolve("storage").toAbsolutePath().toString();
        String encKey = Base64.getEncoder().encodeToString(new byte[32]);

        long userId;
        long createdAlertId;

        // 1. Context #1: User deletes 8 distinct files -> persistent OPEN HIGH alert created
        try (ConfigurableApplicationContext ctx1 = startDemoContext(dbFile, storageDir, encKey)) {
            UserRepository users = ctx1.getBean(UserRepository.class);
            FileService fileService = ctx1.getBean(FileService.class);
            SecurityAlertRepository alerts = ctx1.getBean(SecurityAlertRepository.class);

            User user = new User();
            user.setName("Restart Tester");
            user.setEmail("security-restart@example.com");
            user.setPassword("hashed");
            user.setRole(Role.USER);
            user.setStorageQuotaBytes(10L * 1024 * 1024 * 1024);
            User savedUser = users.saveAndFlush(user);
            userId = savedUser.getId();

            for (int i = 1; i <= 8; i++) {
                byte[] content = ("restart-payload-" + i + "-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
                MockMultipartFile mf = new MockMultipartFile("file", "f" + i + ".txt", "text/plain", content);
                long fileId = fileService.uploadFile(userId, mf, null).getId();
                fileService.trashFile(fileId, userId);
            }

            List<SecurityAlert> openAlerts = alerts.findByUserIdOrderByLastDetectedAtDescIdDesc(
                    userId, org.springframework.data.domain.PageRequest.of(0, 10)).getContent();
            assertEquals(1, openAlerts.size());
            SecurityAlert alert = openAlerts.get(0);
            createdAlertId = alert.getId();
            assertEquals(AlertStatus.OPEN, alert.getStatus());
            assertEquals(AlertSeverity.HIGH, alert.getSeverity());
            assertEquals(55, alert.getRiskScore());

            // Also stage a stale COMPLETING multipart upload session so ctx2 triggers startup recovery
            S3Service s3 = ctx1.getBean(S3Service.class);
            MultipartUploadSessionRepository sessions = ctx1.getBean(MultipartUploadSessionRepository.class);
            byte[] full = "RECOVERED-AFTER-RESTART-DATA".getBytes(StandardCharsets.UTF_8);
            String sha = FileUtils.sha256Hex(full);
            String key = "users/" + userId + "/folders/root/" + UUID.randomUUID() + "-bg-recover.mkv";
            String uploadId = s3.initiateMultipartUpload(key, "video/x-matroska");
            var part = s3.uploadLocalMultipartPart(uploadId, 1, new ByteArrayInputStream(full));
            s3.completeMultipartUpload(key, uploadId, full.length,
                    List.of(new S3Service.CompletedPartInfo(1, part.eTag())), sha);

            MultipartUploadSession session = new MultipartUploadSession();
            session.setSessionId("bg-sec-" + UUID.randomUUID());
            session.setOwner(savedUser);
            session.setQuotaOwner(savedUser);
            session.setS3Key(key);
            session.setS3UploadId(uploadId);
            session.setOriginalName("bg-recover.mkv");
            session.setContentType("video/x-matroska");
            session.setDeclaredSize((long) full.length);
            session.setPartSizeBytes(5L * 1024 * 1024);
            session.setTotalParts(1);
            session.setStatus(MultipartUploadStatus.COMPLETING);
            session.setFinalizationKey(UUID.randomUUID().toString());
            session.setFinalizationPhase("VERIFYING_INTEGRITY");
            session.setFinalizationStartedAt(LocalDateTime.now().minusMinutes(5));
            session.setReservedBytesActive(true);
            session.setLastActivityAt(LocalDateTime.now().minusMinutes(5));
            session.setExpiresAt(LocalDateTime.now().plusHours(48));
            sessions.saveAndFlush(session);
        }

        // 2. Context #2: Restart -> alert survived; background recovery recovered file WITHOUT inflating events/alerts
        try (ConfigurableApplicationContext ctx2 = startDemoContext(dbFile, storageDir, encKey)) {
            SecurityAlertRepository alerts = ctx2.getBean(SecurityAlertRepository.class);
            SecurityBehaviorEventRepository events = ctx2.getBean(SecurityBehaviorEventRepository.class);
            FileRepository files = ctx2.getBean(FileRepository.class);
            ActivityLogRepository logs = ctx2.getBean(ActivityLogRepository.class);

            SecurityAlert persisted = alerts.findByIdAndUserId(createdAlertId, userId).orElseThrow();
            assertEquals(AlertStatus.OPEN, persisted.getStatus());
            assertEquals(55, persisted.getRiskScore());
            assertEquals(8, persisted.getDeletedFilesCount());

            // Recovered file is present in ActivityLog & Files, but background recovery did NOT add a detection upload event
            List<File> allFiles = files.findByOwnerIdAndDeletedFalse(userId);
            assertEquals(1, allFiles.size());
            assertEquals("bg-recover.mkv", allFiles.get(0).getOriginalName());
            assertTrue(logs.findByUserIdOrderByCreatedAtDesc(userId, org.springframework.data.domain.PageRequest.of(0, 30))
                    .stream().anyMatch(l -> l.getAction() == ActivityAction.UPLOAD && l.getDescription().contains("bg-recover.mkv")));
            assertEquals(8, events.findAll().stream()
                    .filter(e -> e.getCategory() == com.filesphere.entity.SecurityEventCategory.FILE_UPLOAD_COMPLETED)
                    .count());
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
                        "JWT_SECRET=demo-security-restart-secret-key-at-least-64-characters-long-999",
                        "app.storage.provider=local",
                        "app.storage.local-dir=" + storageDir,
                        "app.storage.local-encryption-key=" + encKey,
                        "app.upload.finalization-stale-seconds=0",
                        "aws.s3.multipart-recovery-interval-ms=3600000",
                        "aws.s3.multipart-cleanup-interval-ms=3600000"
                )
                .run();
    }
}
