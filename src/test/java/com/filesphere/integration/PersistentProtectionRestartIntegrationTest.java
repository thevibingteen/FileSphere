package com.filesphere.integration;

import com.filesphere.FileSphereApplication;
import com.filesphere.entity.*;
import com.filesphere.exception.ProtectiveModeActiveException;
import com.filesphere.repository.AccountProtectionStateRepository;
import com.filesphere.repository.ProtectionAuditLogRepository;
import com.filesphere.repository.SecurityAlertRepository;
import com.filesphere.repository.UserRepository;
import com.filesphere.service.FileService;
import com.filesphere.service.FileVersionService;
import com.filesphere.service.ProtectiveModeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.domain.PageRequest;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Automatic Protective Mode persistence across full backend restart
 * against a file-backed database, and verifies pre-existing historical alerts
 * do not passively trigger protective mode on startup or normal read activity.
 */
class PersistentProtectionRestartIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void activeProtectiveModeSurvivesRestart_whileHistoricalAlertDoesNotActivatePassively() {
        String dbFile = tempDir.resolve("filesphere-protection-restart").toAbsolutePath().toString().replace("\\", "/");
        String storageDir = tempDir.resolve("storage").toAbsolutePath().toString();
        String encKey = Base64.getEncoder().encodeToString(new byte[32]);

        long protectedUserId;
        long historicalAlertUserId;
        long survivingFileId;

        // 1. Context #1: User 1 triggers protective mode via 8 deletions; User 2 receives a historical OPEN alert directly
        try (ConfigurableApplicationContext ctx1 = startDemoContext(dbFile, storageDir, encKey)) {
            UserRepository users = ctx1.getBean(UserRepository.class);
            FileService fileService = ctx1.getBean(FileService.class);
            SecurityAlertRepository alerts = ctx1.getBean(SecurityAlertRepository.class);
            AccountProtectionStateRepository states = ctx1.getBean(AccountProtectionStateRepository.class);

            User u1 = new User();
            u1.setName("Protected User");
            u1.setEmail("protected-restart@example.com");
            u1.setPassword("hashed");
            u1.setRole(Role.USER);
            u1.setStorageQuotaBytes(10L * 1024 * 1024 * 1024);
            u1 = users.saveAndFlush(u1);
            protectedUserId = u1.getId();

            User u2 = new User();
            u2.setName("Legacy Alert User");
            u2.setEmail("legacy-alert@example.com");
            u2.setPassword("hashed");
            u2.setRole(Role.USER);
            u2.setStorageQuotaBytes(10L * 1024 * 1024 * 1024);
            u2 = users.saveAndFlush(u2);
            historicalAlertUserId = u2.getId();

            List<Long> uploadedIds = new ArrayList<>();
            for (int i = 1; i <= 9; i++) {
                MockMultipartFile mf = new MockMultipartFile(
                        "file", "p" + i + ".txt", "text/plain",
                        ("prot-payload-" + i + "-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
                uploadedIds.add(fileService.uploadFile(protectedUserId, mf, null).getId());
            }
            survivingFileId = uploadedIds.get(8);

            for (int i = 0; i < 8; i++) {
                fileService.trashFile(uploadedIds.get(i), protectedUserId);
            }

            assertTrue(states.existsByUserIdAndStatus(protectedUserId, ProtectionStatus.ACTIVE));

            // Simulate pre-Phase-7 historical OPEN HIGH alert in DB without any AccountProtectionState row
            Instant past = Instant.now().minusSeconds(600);
            SecurityAlert legacy = new SecurityAlert();
            legacy.setUser(u2);
            legacy.setDetectedAt(past);
            legacy.setLastDetectedAt(past);
            legacy.setMonitoringWindowSeconds(300);
            legacy.setWindowStartAt(past.minusSeconds(300));
            legacy.setWindowEndAt(past);
            legacy.setDetectionCategories("MASS_DELETION");
            legacy.setRiskScore(80);
            legacy.setSeverity(AlertSeverity.CRITICAL);
            legacy.setSuspiciousOperationCount(8);
            legacy.setDeletedFilesCount(8);
            legacy.setModifiedFilesCount(0);
            legacy.setUploadedFilesCount(0);
            legacy.setUploadedTotalBytes(0L);
            legacy.setExplanation("Historical alert before Phase 7 deployment.");
            legacy.setStatus(AlertStatus.OPEN);
            legacy.setDeduplicationKey("LEGACY:" + UUID.randomUUID());
            legacy.setActiveDeduplicationKey("LEGACY:ACTIVE:" + u2.getId());
            legacy.setCreatedAt(past);
            legacy.setUpdatedAt(past);
            alerts.saveAndFlush(legacy);

            assertFalse(states.existsByUserIdAndStatus(historicalAlertUserId, ProtectionStatus.ACTIVE));
        }

        // 2. Context #2: Full restart -> User 1 remains locked; User 2 historical alert does NOT trigger passive activation
        try (ConfigurableApplicationContext ctx2 = startDemoContext(dbFile, storageDir, encKey)) {
            AccountProtectionStateRepository states = ctx2.getBean(AccountProtectionStateRepository.class);
            ProtectionAuditLogRepository audits = ctx2.getBean(ProtectionAuditLogRepository.class);
            ProtectiveModeService protectionService = ctx2.getBean(ProtectiveModeService.class);
            FileService fileService = ctx2.getBean(FileService.class);
            FileVersionService versionService = ctx2.getBean(FileVersionService.class);

            assertTrue(states.existsByUserIdAndStatus(protectedUserId, ProtectionStatus.ACTIVE));
            assertEquals(ProtectionStatus.ACTIVE, protectionService.getOwnProtectionStatus(protectedUserId).getStatus());

            // Destructive ops stay blocked after restart
            assertThrows(ProtectiveModeActiveException.class,
                    () -> fileService.trashFile(survivingFileId, protectedUserId));

            MockMultipartFile verFile = new MockMultipartFile(
                    "file", "p9.txt", "text/plain", ("ver-after-restart-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
            assertThrows(ProtectiveModeActiveException.class,
                    () -> versionService.uploadNewVersion(survivingFileId, protectedUserId, verFile));

            // Blocked attempts were persisted into protection audit logs across restart
            assertTrue(audits.findByAccountIdOrderByOccurredAtDescIdDesc(protectedUserId, PageRequest.of(0, 10))
                    .getContent().stream()
                    .anyMatch(a -> a.getEventType() == ProtectionAuditEventType.PROTECTION_OPERATION_BLOCKED));

            // Historical alert user stays INACTIVE on startup and benign operations
            assertEquals(ProtectionStatus.INACTIVE,
                    protectionService.getOwnProtectionStatus(historicalAlertUserId).getStatus());
            assertFalse(states.existsByUserIdAndStatus(historicalAlertUserId, ProtectionStatus.ACTIVE));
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
                        "JWT_SECRET=demo-protection-restart-secret-key-at-least-64-characters-long-888",
                        "app.storage.provider=local",
                        "app.storage.local-dir=" + storageDir,
                        "app.storage.local-encryption-key=" + encKey,
                        "aws.s3.multipart-recovery-interval-ms=3600000",
                        "aws.s3.multipart-cleanup-interval-ms=3600000"
                )
                .run();
    }
}
