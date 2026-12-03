package com.filesphere.integration;

import com.filesphere.FileSphereApplication;
import com.filesphere.dto.IntegrityVerificationReportResponse;
import com.filesphere.dto.RestoreCheckpointResponse;
import com.filesphere.entity.*;
import com.filesphere.exception.IntegrityViolationException;
import com.filesphere.repository.*;
import com.filesphere.service.FileService;
import com.filesphere.service.FileVersionService;
import com.filesphere.service.IntegrityVerificationService;
import com.filesphere.service.RecoveryService;
import com.filesphere.util.FileUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.web.MockMultipartFile;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end persistence verification across full Spring context restart using real
 * disk-backed AES-256-GCM encrypted objects and file-backed H2 in MySQL mode:
 *  - Verified checkpoints survive permanent deletion + restart and restore cleanly.
 *  - Tampered encrypted disk objects are caught across restart, fail-closed on future downloads,
 *    and never corrupt untouched earlier checkpoints.
 */
class PersistentRecoveryCheckpointRestartIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void checkpointsAndCorruptionIncidentsPersistAcrossRestart_andRealDiskTamperingFailsClosed() throws Exception {
        String dbFile = tempDir.resolve("filesphere-recovery-restart").toAbsolutePath().toString().replace("\\", "/");
        String storageDir = tempDir.resolve("storage").toAbsolutePath().toString().replace("\\", "/");
        String encKey = Base64.getEncoder().encodeToString(new byte[32]);

        long userId;
        long v1CheckpointId;
        long deletedFileCheckpointId;
        long tamperedFileId;
        String tamperedKey;

        byte[] cleanV1 = "ORIGINAL-CLEAN-V1-DOCUMENT-BYTES".getBytes(StandardCharsets.UTF_8);
        byte[] cleanV2 = "SUBSEQUENT-V2-BYTES-WILL-BE-TAMPERED".getBytes(StandardCharsets.UTF_8);
        byte[] deletedDoc = "PERMANENTLY-DELETED-YET-RECOVERABLE".getBytes(StandardCharsets.UTF_8);

        // Context #1: upload files, create v2, trash+permanently delete one file, tamper v2 ciphertext on disk
        try (ConfigurableApplicationContext ctx1 = startDemoContext(dbFile, storageDir, encKey)) {
            UserRepository users = ctx1.getBean(UserRepository.class);
            FileService fileService = ctx1.getBean(FileService.class);
            FileVersionService versionService = ctx1.getBean(FileVersionService.class);
            FileRepository files = ctx1.getBean(FileRepository.class);
            RecoveryCheckpointRepository checkpoints = ctx1.getBean(RecoveryCheckpointRepository.class);

            User user = new User();
            user.setName("Recovery Restart");
            user.setEmail("recovery-restart@example.com");
            user.setPassword("hashed");
            user.setRole(Role.USER);
            user.setStorageQuotaBytes(10L * 1024 * 1024 * 1024);
            userId = users.saveAndFlush(user).getId();

            // File 1: upload v1, then v2
            long f1 = fileService.uploadFile(userId,
                    new MockMultipartFile("file", "ledger.txt", "text/plain", cleanV1), null).getId();
            versionService.uploadNewVersion(f1, userId,
                    new MockMultipartFile("file", "ledger.txt", "text/plain", cleanV2));
            tamperedFileId = f1;

            List<RecoveryCheckpoint> f1Cps = checkpoints.findByOwnerIdAndSourceFileIdAndRecoveryStatusNotOrderByVersionNumberDescIdDesc(
                    userId, f1, CheckpointRecoveryStatus.EXPIRED);
            assertEquals(2, f1Cps.size());
            v1CheckpointId = f1Cps.stream().filter(c -> c.getVersionNumber() == 1).findFirst().orElseThrow().getId();

            File f1Entity = files.findByIdAndOwnerId(f1, userId).orElseThrow();
            tamperedKey = f1Entity.getS3Key();

            // File 2: upload, move to Trash, and permanently delete -> object retained by checkpoint!
            long f2 = fileService.uploadFile(userId,
                    new MockMultipartFile("file", "backup-keep.txt", "text/plain", deletedDoc), null).getId();
            fileService.trashFile(f2, userId);
            fileService.permanentlyDeleteFile(f2, userId);

            deletedFileCheckpointId = checkpoints.findByOwnerIdOrderByCreatedAtDescIdDesc(
                            userId, org.springframework.data.domain.PageRequest.of(0, 10)).getContent().stream()
                    .filter(c -> "backup-keep.txt".equals(c.getOriginalName()))
                    .findFirst().orElseThrow().getId();

            // Directly flip a byte near the end of v2's encrypted ciphertext on disk (real disk corruption!)
            Path tamperedDiskPath = Path.of(storageDir).resolve(tamperedKey);
            byte[] cipherBytes = Files.readAllBytes(tamperedDiskPath);
            cipherBytes[cipherBytes.length - 3] ^= 0x5A;
            Files.write(tamperedDiskPath, cipherBytes);
        }

        // Context #2: Restart -> tampered v2 detection persists CORRUPTED + incident; v1 & deleted file restore cleanly!
        try (ConfigurableApplicationContext ctx2 = startDemoContext(dbFile, storageDir, encKey)) {
            IntegrityVerificationService verification = ctx2.getBean(IntegrityVerificationService.class);
            RecoveryService recoveryService = ctx2.getBean(RecoveryService.class);
            FileService fileService = ctx2.getBean(FileService.class);
            IntegrityIncidentRepository incidents = ctx2.getBean(IntegrityIncidentRepository.class);
            RecoveryCheckpointRepository checkpoints = ctx2.getBean(RecoveryCheckpointRepository.class);
            FileVersionRepository versions = ctx2.getBean(FileVersionRepository.class);

            // Manual verification catches tampered ciphertext -> marks CORRUPTED + creates incident
            IntegrityVerificationReportResponse report = verification.verifyFile(tamperedFileId, userId);
            assertFalse(report.verified());
            assertEquals(IntegrityStatus.CORRUPTED, report.integrityStatus());
            assertNotNull(report.incidentId());

            // Subsequent download attempt fails closed BEFORE streaming bytes
            assertThrows(IntegrityViolationException.class, () -> fileService.downloadFile(tamperedFileId, userId));

            // Earlier v1 checkpoint stayed VERIFIED & recovers ledger.txt cleanly as v3!
            RecoveryCheckpoint v1Cp = checkpoints.findByIdAndOwnerId(v1CheckpointId, userId).orElseThrow();
            assertEquals(IntegrityStatus.VERIFIED, v1Cp.getIntegrityStatus());

            RestoreCheckpointResponse restoredV1 = recoveryService.restoreCheckpoint(v1CheckpointId, userId, null);
            assertEquals(3, restoredV1.restoredVersionNumber());
            assertEquals(FileUtils.sha256Hex(cleanV1), restoredV1.verifiedChecksum());

            try (InputStream restoredStream = fileService.downloadFile(tamperedFileId, userId)) {
                assertArrayEquals(cleanV1, restoredStream.readAllBytes());
            }

            // Corrupted v2 historical version stays preserved as CORRUPTED for forensics
            FileVersion v2History = versions.findByFileIdOrderByVersionNumberDesc(tamperedFileId).stream()
                    .filter(v -> v.getVersionNumber() == 2)
                    .findFirst().orElseThrow();
            assertEquals(IntegrityStatus.CORRUPTED, v2History.getIntegrityStatus());

            // Permanently deleted file checkpoint survived restart and recovers cleanly!
            RestoreCheckpointResponse recoveredDeleted = recoveryService.restoreCheckpoint(deletedFileCheckpointId, userId, null);
            assertTrue(recoveredDeleted.createdNewFileRecord());
            try (InputStream delStream = fileService.downloadFile(recoveredDeleted.restoredFileId(), userId)) {
                assertArrayEquals(deletedDoc, delStream.readAllBytes());
            }

            assertTrue(incidents.countByOwnerIdAndStatus(userId, IntegrityIncidentStatus.OPEN) >= 1);
        }

        // Context #3: Restart once more to verify recovered files and audit trails remain durable across reboot
        try (ConfigurableApplicationContext ctx3 = startDemoContext(dbFile, storageDir, encKey)) {
            FileRepository files = ctx3.getBean(FileRepository.class);
            RecoveryAuditLogRepository audits = ctx3.getBean(RecoveryAuditLogRepository.class);

            List<File> active = files.findByOwnerIdAndDeletedFalse(userId);
            assertEquals(2, active.size());
            assertTrue(active.stream().allMatch(f -> f.getIntegrityStatus() == IntegrityStatus.VERIFIED));

            assertTrue(audits.findByOwnerIdOrderByOccurredAtDescIdDesc(
                            userId, org.springframework.data.domain.PageRequest.of(0, 20)).getContent().stream()
                    .filter(a -> a.getAction() == RecoveryAuditAction.RESTORE_SUCCEEDED)
                    .count() >= 2);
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
                        "JWT_SECRET=demo-recovery-restart-secret-key-at-least-64-characters-long-999",
                        "app.storage.provider=local",
                        "FILESPHERE_LOCAL_STORAGE_DIR=" + storageDir,
                        "app.storage.local-dir=" + storageDir,
                        "app.storage.local-encryption-key=" + encKey,
                        "aws.s3.multipart-recovery-interval-ms=3600000",
                        "aws.s3.multipart-cleanup-interval-ms=3600000"
                )
                .run();
    }
}
