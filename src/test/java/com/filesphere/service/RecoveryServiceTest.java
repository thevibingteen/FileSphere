package com.filesphere.service;

import com.filesphere.config.IntegrityProperties;
import com.filesphere.dto.RecoveryCheckpointResponse;
import com.filesphere.dto.RestoreCheckpointRequest;
import com.filesphere.dto.RestoreCheckpointResponse;
import com.filesphere.entity.*;
import com.filesphere.exception.IntegrityViolationException;
import com.filesphere.exception.ProtectiveModeActiveException;
import com.filesphere.repository.*;
import com.filesphere.util.FileUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RecoveryServiceTest {

    @Mock private RecoveryCheckpointRepository checkpointRepository;
    @Mock private IntegrityIncidentRepository incidentRepository;
    @Mock private RecoveryAuditLogRepository auditLogRepository;
    @Mock private FileRepository fileRepository;
    @Mock private FileVersionRepository fileVersionRepository;
    @Mock private FolderRepository folderRepository;
    @Mock private UserRepository userRepository;
    @Mock private ActivityLogService activityLogService;
    @Mock private IntegrityVerificationService verificationService;
    @Mock private S3Service s3Service;
    @Mock private RansomwareDetectionService ransomwareDetectionService;
    @Mock private ProtectiveModeService protectiveModeService;
    @Mock private PlatformTransactionManager txManager;

    private IntegrityProperties properties;
    private RecoveryService service;
    private User owner;

    @BeforeEach
    void setUp() {
        lenient().when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        properties = new IntegrityProperties();
        service = new RecoveryService(
                checkpointRepository, incidentRepository, auditLogRepository,
                fileRepository, fileVersionRepository, folderRepository,
                userRepository, activityLogService, verificationService, s3Service,
                properties, ransomwareDetectionService, protectiveModeService, txManager,
                Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC));

        owner = new User();
        owner.setId(1L);
        owner.setEmail("owner@test.com");
        owner.setStorageQuotaBytes(10_000_000L);
    }

    @Test
    void evaluateAndCreateCheckpoint_skipsCreationWhenRiskAtOrAboveThreshold_orProtectiveActive() {
        File file = new File();
        file.setId(10L);
        file.setOwner(owner);
        file.setOriginalName("report.pdf");
        file.setS3Key("users/1/report.pdf");
        file.setContentType("application/pdf");
        file.setSize(128L);

        FileVersion fv = new FileVersion();
        fv.setId(100L);
        fv.setFile(file);
        fv.setVersionNumber(1);
        fv.setS3Key("users/1/report.pdf");
        fv.setChecksum("a".repeat(64));
        fv.setIntegrityStatus(IntegrityStatus.VERIFIED);

        when(fileRepository.findByIdAndOwnerId(10L, 1L)).thenReturn(Optional.of(file));
        when(fileVersionRepository.findById(100L)).thenReturn(Optional.of(fv));
        when(protectiveModeService.isProtectionActive(1L)).thenReturn(false);
        when(ransomwareDetectionService.getCurrentRiskScore(1L)).thenReturn(25); // equal to max threshold 25 -> untrusted!
        when(userRepository.findById(1L)).thenReturn(Optional.of(owner));

        Optional<RecoveryCheckpointResponse> skippedHighRisk =
                service.evaluateAndCreateCheckpoint(1L, 10L, 100L, "DIRECT_UPLOAD");
        assertTrue(skippedHighRisk.isEmpty());
        verify(checkpointRepository, never()).saveAndFlush(any());
        verify(auditLogRepository).save(argThat(a -> a.getAction() == RecoveryAuditAction.CHECKPOINT_SKIPPED_UNTRUSTED_STATE));

        // Even with risk 0, active Protective Mode blocks automatic checkpoint creation
        when(protectiveModeService.isProtectionActive(1L)).thenReturn(true);
        when(ransomwareDetectionService.getCurrentRiskScore(1L)).thenReturn(0);
        Optional<RecoveryCheckpointResponse> skippedProtective =
                service.evaluateAndCreateCheckpoint(1L, 10L, 100L, "DIRECT_UPLOAD");
        assertTrue(skippedProtective.isEmpty());
        verify(checkpointRepository, never()).saveAndFlush(any());
    }

    @Test
    void filterDeletableStorageKeys_preservesKeysReferencedByRetainedCheckpoints() {
        when(checkpointRepository.findRetainedS3Keys(
                any(), eq(CheckpointRecoveryStatus.EXPIRED), any()))
                .thenReturn(List.of("users/1/protected.bin"));

        Set<String> deletable = service.filterDeletableStorageKeys(
                List.of("users/1/protected.bin", "users/1/unprotected.bin"));

        assertFalse(deletable.contains("users/1/protected.bin"));
        assertTrue(deletable.contains("users/1/unprotected.bin"));
    }

    @Test
    void restoreCheckpoint_abortsWithoutMutatingFileIfVerificationFailsBeforeCommit() {
        RecoveryCheckpoint cp = new RecoveryCheckpoint();
        cp.setOwnerId(1L);
        cp.setSourceFileId(10L);
        cp.setOriginalName("doc.txt");
        cp.setS3Key("users/1/doc.txt");
        cp.setExpectedChecksum("b".repeat(64));
        cp.setSizeBytes(50L);
        cp.setIntegrityStatus(IntegrityStatus.VERIFIED);
        cp.setRecoveryStatus(CheckpointRecoveryStatus.ACTIVE);

        when(checkpointRepository.findByIdAndOwnerId(55L, 1L)).thenReturn(Optional.of(cp));
        when(verificationService.verifyBeforeRestore(cp, 1L))
                .thenThrow(IntegrityViolationException.corrupted("Checksum mismatch",
                        IntegrityFailureReason.CHECKSUM_MISMATCH, 10L, 55L, "b".repeat(64), "c".repeat(64)));

        assertThrows(IntegrityViolationException.class,
                () -> service.restoreCheckpoint(55L, 1L, new RestoreCheckpointRequest()));
        verify(fileRepository, never()).saveAndFlush(any());
        verify(fileVersionRepository, never()).saveAndFlush(any());
    }

    @Test
    void restoreCheckpoint_recreatesDeletedFileEvenDuringActiveProtectiveMode() {
        byte[] cleanBytes = "recovered-document-bytes".getBytes(StandardCharsets.UTF_8);
        String sha = FileUtils.sha256Hex(cleanBytes);

        RecoveryCheckpoint cp = new RecoveryCheckpoint();
        cp.setOwnerId(1L);
        cp.setSourceFileId(999L); // permanently purged
        cp.setSourceFolderId(888L); // deleted folder -> fallback to root
        cp.setOriginalName("important.txt");
        cp.setContentType("text/plain");
        cp.setSizeBytes((long) cleanBytes.length);
        cp.setS3Key("users/1/folders/888/important.txt");
        cp.setExpectedChecksum(sha);
        cp.setVersionNumber(2);
        cp.setIntegrityStatus(IntegrityStatus.VERIFIED);
        cp.setRecoveryStatus(CheckpointRecoveryStatus.ACTIVE);
        cp.setSourceFileDeleted(true);

        when(checkpointRepository.findByIdAndOwnerId(77L, 1L)).thenReturn(Optional.of(cp));
        when(verificationService.verifyBeforeRestore(cp, 1L))
                .thenReturn(new IntegrityVerificationService.StreamVerificationOutcome(
                        true, true, IntegrityFailureReason.NONE, sha, cleanBytes.length, "OK"));
        when(protectiveModeService.isProtectionActive(1L)).thenReturn(true);
        when(checkpointRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(cp));
        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(folderRepository.findByIdAndOwnerIdAndDeletedFalse(888L, 1L)).thenReturn(Optional.empty());
        when(fileRepository.findByIdAndOwnerId(999L, 1L)).thenReturn(Optional.empty());
        when(fileRepository.findByS3Key("users/1/folders/888/important.txt")).thenReturn(Optional.empty());
        when(fileRepository.sumRetainedBytesByOwner(1L)).thenReturn(0L);
        when(fileRepository.findByOwnerIdAndFolderIsNullAndDeletedFalse(1L)).thenReturn(List.of());
        when(fileRepository.saveAndFlush(any(File.class))).thenAnswer(inv -> {
            File f = inv.getArgument(0);
            f.setId(202L);
            return f;
        });
        when(fileVersionRepository.saveAndFlush(any(FileVersion.class))).thenAnswer(inv -> inv.getArgument(0));
        when(checkpointRepository.saveAndFlush(any(RecoveryCheckpoint.class))).thenAnswer(inv -> inv.getArgument(0));

        RestoreCheckpointResponse res = service.restoreCheckpoint(77L, 1L, null);

        assertEquals(202L, res.restoredFileId());
        assertTrue(res.createdNewFileRecord());
        assertTrue(res.originalFolderUnavailable());
        assertTrue(res.protectiveModeRemainedActive());
        assertEquals(sha, res.verifiedChecksum());
        assertEquals(IntegrityStatus.VERIFIED, res.integrityStatus());
        verify(protectiveModeService, never()).releaseProtection(any(), any());
    }

    @Test
    void purgeCheckpoint_isBlockedWhileProtectiveModeIsActive() {
        doThrow(new ProtectiveModeActiveException("Blocked", ProtectedOperation.PERMANENT_DELETE))
                .when(protectiveModeService)
                .assertOperationAllowed(1L, ProtectedOperation.PERMANENT_DELETE, 44L);

        assertThrows(ProtectiveModeActiveException.class, () -> service.purgeCheckpoint(44L, 1L));
        verify(checkpointRepository, never()).saveAndFlush(any());
    }
}
