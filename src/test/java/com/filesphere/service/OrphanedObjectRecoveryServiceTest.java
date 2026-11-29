package com.filesphere.service;

import com.filesphere.entity.*;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.MultipartUploadSessionRepository;
import com.filesphere.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OrphanedObjectRecoveryServiceTest {

    @Mock private S3Service s3Service;
    @Mock private FileRepository fileRepository;
    @Mock private MultipartUploadSessionRepository sessionRepository;
    @Mock private UserRepository userRepository;
    @Mock private MultipartUploadService multipartUploadService;

    @Test
    void inspectAndReconcileOrphans_reconcilesSessionBackedAndPreservesSessionlessOrphansWithoutGuessing() {
        User owner = new User();
        owner.setId(7L);

        String trackedKey = "users/7/folders/root/" + UUID.randomUUID() + "-tracked-movie.mkv";
        String orphanedNoSessionKey = "users/1/folders/root/" + UUID.randomUUID() + "-Ramayana_3GB.mkv";
        String unmanagedKey = "users/1/folders/root/" + UUID.randomUUID() + "-unmanaged.bin";

        MultipartUploadSession session = new MultipartUploadSession();
        session.setSessionId("sess-tracked-7");
        session.setOwner(owner);
        session.setQuotaOwner(owner);
        session.setS3Key(trackedKey);
        session.setStatus(MultipartUploadStatus.COMPLETING);

        S3Service.ObjectInspectionResult trackedObj = new S3Service.ObjectInspectionResult(
                trackedKey, 12_582_912L, "\"etag-7\"", "ver-7", "video/x-matroska", true, Instant.now(), "AES256");
        S3Service.ObjectInspectionResult orphanObj = new S3Service.ObjectInspectionResult(
                orphanedNoSessionKey, 3_349_527_609L, "\"etag-3gb-639\"", null, "video/matroska", true, Instant.now(), "AES256");
        S3Service.ObjectInspectionResult ignoredUnmanaged = new S3Service.ObjectInspectionResult(
                unmanagedKey, 500L, "\"etag-u\"", null, "application/octet-stream", false, Instant.now(), "AES256");

        when(s3Service.listManagedObjects("users/")).thenReturn(List.of(trackedObj, orphanObj, ignoredUnmanaged));
        when(fileRepository.findByS3Key(trackedKey)).thenReturn(Optional.empty());
        when(fileRepository.findByS3Key(orphanedNoSessionKey)).thenReturn(Optional.empty());

        when(sessionRepository.findByS3Key(trackedKey)).thenReturn(Optional.of(session));
        when(sessionRepository.findByS3Key(orphanedNoSessionKey)).thenReturn(Optional.empty());
        when(multipartUploadService.recoverSessionBySessionId("sess-tracked-7", 7L)).thenReturn(true);
        when(userRepository.findById(1L)).thenReturn(Optional.empty());

        OrphanedObjectRecoveryService recoveryService = new OrphanedObjectRecoveryService(
                s3Service, fileRepository, sessionRepository, userRepository, multipartUploadService);

        OrphanedObjectRecoveryService.OrphanRecoveryReport report = recoveryService.inspectAndReconcileOrphans();

        assertEquals(3, report.totalManagedObjectsScanned());
        assertEquals(List.of("sess-tracked-7"), report.reconciledSessionIds());
        assertEquals(1, report.unmatchedObjects().size());

        OrphanedObjectRecoveryService.UnmatchedObjectEntry unmatched = report.unmatchedObjects().get(0);
        assertEquals(orphanedNoSessionKey, unmatched.s3Key());
        assertEquals(1L, unmatched.parsedOwnerId());
        assertEquals("Ramayana_3GB.mkv", unmatched.parsedFilename());
        assertEquals(3_349_527_609L, unmatched.sizeBytes());
        assertEquals("NO_MATCHING_SESSION_AND_OWNER_NOT_IN_DB", unmatched.reason());

        // Never delete orphaned completed objects and never guess File rows without a trusted session
        verify(s3Service, never()).deleteObject(anyString());
        verify(fileRepository, never()).save(any());
        verify(fileRepository, never()).saveAndFlush(any());
    }
}
