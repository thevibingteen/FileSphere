package com.filesphere.service;

import com.filesphere.dto.*;
import com.filesphere.entity.*;
import com.filesphere.exception.*;
import com.filesphere.repository.*;
import com.filesphere.util.FileUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MultipartUploadServiceTest {

    @Mock private MultipartUploadSessionRepository sessionRepository;
    @Mock private MultipartUploadPartRepository partRepository;
    @Mock private FileRepository fileRepository;
    @Mock private FileVersionRepository fileVersionRepository;
    @Mock private FolderRepository folderRepository;
    @Mock private UserRepository userRepository;
    @Mock private FileShareRepository fileShareRepository;
    @Mock private S3Service s3Service;
    @Mock private ActivityLogService activityLogService;
    @Mock private PlatformTransactionManager transactionManager;

    private FileService fileService;
    private MultipartUploadService service;
    private User owner;
    private User editor;
    private User viewer;

    @BeforeEach
    void setUp() {
        lenient().when(transactionManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        lenient().when(s3Service.getStorageProvider()).thenReturn("s3");
        lenient().when(s3Service.getUploadMode()).thenReturn("S3_PRESIGNED");
        lenient().when(s3Service.isS3Mode()).thenReturn(true);

        fileService = new FileService(
                fileRepository, fileVersionRepository, folderRepository, userRepository,
                fileShareRepository, s3Service, activityLogService, sessionRepository, partRepository);

        service = new MultipartUploadService(
                sessionRepository, partRepository, fileRepository, fileVersionRepository,
                folderRepository, userRepository, fileService, s3Service, activityLogService, transactionManager);

        owner = new User();
        owner.setId(1L);
        owner.setName("Owner");
        owner.setEmail("owner@example.com");
        owner.setStorageQuotaBytes(10L * 1024 * 1024 * 1024); // 10 GB

        editor = new User();
        editor.setId(2L);
        editor.setName("Editor");
        editor.setEmail("editor@example.com");
        editor.setStorageQuotaBytes(10L * 1024 * 1024 * 1024);

        viewer = new User();
        viewer.setId(3L);
        viewer.setName("Viewer");
        viewer.setEmail("viewer@example.com");
        viewer.setStorageQuotaBytes(10L * 1024 * 1024 * 1024);
    }

    private MultipartInitRequest initRequest(String filename, String contentType, long size, Long folderId) {
        MultipartInitRequest req = new MultipartInitRequest();
        req.setFilename(filename);
        req.setContentType(contentType);
        req.setSize(size);
        req.setFolderId(folderId);
        return req;
    }

    @Test
    void initNewFileUpload_acceptsThreeGigabyteVideoAgainstTenGigabyteQuotaWithoutAllocatingBytes() {
        long threeGb = 3L * 1024L * 1024L * 1024L;
        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.sumRetainedBytesByOwner(1L)).thenReturn(0L);
        when(sessionRepository.sumActiveReservedBytesByOwner(eq(1L), any(LocalDateTime.class))).thenReturn(0L);
        when(s3Service.initiateMultipartUpload(anyString(), eq("video/x-matroska"))).thenReturn("aws-mp-3gb");
        when(sessionRepository.saveAndFlush(any(MultipartUploadSession.class))).thenAnswer(inv -> inv.getArgument(0));

        MultipartInitResponse resp = service.initNewFileUpload(1L, initRequest("movie-4k.mkv", "", threeGb, null));

        assertEquals("S3_PRESIGNED", resp.getUploadMode());
        assertEquals(16L * 1024 * 1024, resp.getPartSizeBytes());
        assertEquals(192, resp.getTotalParts());
        assertEquals("aws-mp-3gb", resp.getUploadId());

        ArgumentCaptor<MultipartUploadSession> captor = ArgumentCaptor.forClass(MultipartUploadSession.class);
        verify(sessionRepository).saveAndFlush(captor.capture());
        assertEquals(threeGb, captor.getValue().getDeclaredSize());
        assertEquals("video/x-matroska", captor.getValue().getContentType());
        assertTrue(captor.getValue().isReservedBytesActive());
        assertEquals(1L, captor.getValue().getQuotaOwner().getId());
    }

    @Test
    void initNewFileUpload_supportsAllVideoFormats_andRejectsTooLargeOrDisallowedOrDangerousMime() {
        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.sumRetainedBytesByOwner(1L)).thenReturn(0L);
        when(sessionRepository.sumActiveReservedBytesByOwner(eq(1L), any(LocalDateTime.class))).thenReturn(0L);
        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenReturn("aws-vid");
        when(sessionRepository.saveAndFlush(any(MultipartUploadSession.class))).thenAnswer(inv -> inv.getArgument(0));

        for (String name : List.of("a.mkv", "b.mp4", "c.mov", "d.avi", "e.webm")) {
            assertNotNull(service.initNewFileUpload(1L, initRequest(name, null, 1024L, null)));
        }

        long overFiveGb = 5L * 1024L * 1024L * 1024L + 1L;
        assertThrows(InvalidRequestException.class, () ->
                service.initNewFileUpload(1L, initRequest("huge.mkv", "video/x-matroska", overFiveGb, null)));

        assertThrows(InvalidRequestException.class, () ->
                service.initNewFileUpload(1L, initRequest("payload.exe", "application/octet-stream", 1024L, null)));

        assertThrows(InvalidRequestException.class, () ->
                service.initNewFileUpload(1L, initRequest("evil.mkv", "text/html", 1024L, null)));
    }

    @Test
    void initNewFileUpload_accountsForActiveQuotaReservations() {
        long threeGb = 3L * 1024L * 1024L * 1024L;
        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.sumRetainedBytesByOwner(1L)).thenReturn(5L * 1024L * 1024L * 1024L); // 5 GB stored
        when(sessionRepository.sumActiveReservedBytesByOwner(eq(1L), any(LocalDateTime.class)))
                .thenReturn(3L * 1024L * 1024L * 1024L); // 3 GB reserved in active session

        // Remaining quota = 2 GB; another 3 GB request must fail without calling S3
        assertThrows(StorageQuotaExceededException.class, () ->
                service.initNewFileUpload(1L, initRequest("next.mp4", "video/mp4", threeGb, null)));
        verify(s3Service, never()).initiateMultipartUpload(anyString(), any());
    }

    @Test
    void initNewVersionUpload_enforcesEditorPermissionAndReservesAgainstFileOwnerQuota() {
        File target = new File();
        target.setId(55L);
        target.setOwner(owner);
        target.setOriginalName("demo.mp4");
        target.setS3Key("users/1/folders/root/v1-demo.mp4");
        target.setChecksum("abc123");
        target.setCurrentVersion(1);

        FileShare viewerShare = new FileShare();
        viewerShare.setFile(target);
        viewerShare.setSharedWith(viewer);
        viewerShare.setShareType(ShareType.USER);
        viewerShare.setPermission(SharePermission.VIEWER);

        when(fileRepository.findByIdForUpdate(55L)).thenReturn(Optional.of(target));
        when(fileRepository.findById(55L)).thenReturn(Optional.of(target));
        when(fileShareRepository.findByFileIdAndRevokedFalse(55L)).thenReturn(List.of(viewerShare));

        assertThrows(UnauthorizedActionException.class, () ->
                service.initNewVersionUpload(55L, 3L, initRequest("demo.mp4", "video/mp4", 2048L, null)));

        FileShare editorShare = new FileShare();
        editorShare.setFile(target);
        editorShare.setSharedWith(editor);
        editorShare.setShareType(ShareType.USER);
        editorShare.setPermission(SharePermission.EDITOR);
        when(fileShareRepository.findByFileIdAndRevokedFalse(55L)).thenReturn(List.of(editorShare));
        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(userRepository.findById(2L)).thenReturn(Optional.of(editor));
        when(fileRepository.sumRetainedBytesByOwner(1L)).thenReturn(0L);
        when(sessionRepository.sumActiveReservedBytesByOwner(eq(1L), any(LocalDateTime.class))).thenReturn(0L);
        when(s3Service.initiateMultipartUpload(anyString(), eq("video/mp4"))).thenReturn("aws-ver-2");
        when(sessionRepository.saveAndFlush(any(MultipartUploadSession.class))).thenAnswer(inv -> inv.getArgument(0));

        MultipartInitResponse resp = service.initNewVersionUpload(55L, 2L, initRequest("demo.mp4", "video/mp4", 2048L, null));
        assertNotEquals(target.getS3Key(), resp.getObjectKey());

        ArgumentCaptor<MultipartUploadSession> captor = ArgumentCaptor.forClass(MultipartUploadSession.class);
        verify(sessionRepository).saveAndFlush(captor.capture());
        assertEquals(2L, captor.getValue().getOwner().getId());
        assertEquals(1L, captor.getValue().getQuotaOwner().getId());
    }

    @Test
    void generatePartUrls_rejectsWrongOwnerExpiredSessionOrBadPartNumber() {
        MultipartUploadSession session = new MultipartUploadSession();
        session.setId(10L);
        session.setSessionId("sess-1");
        session.setOwner(owner);
        session.setQuotaOwner(owner);
        session.setS3Key("users/1/k.mkv");
        session.setS3UploadId("up-1");
        session.setTotalParts(3);
        session.setStatus(MultipartUploadStatus.INITIATED);
        session.setExpiresAt(LocalDateTime.now().plusHours(1));

        MultipartPartUrlsRequest req = new MultipartPartUrlsRequest();
        req.setPartNumbers(List.of(1, 2));

        // Foreign user -> 404
        when(sessionRepository.findBySessionIdAndOwnerIdForUpdate("sess-1", 99L)).thenReturn(Optional.empty());
        when(sessionRepository.findBySessionIdAndOwnerId("sess-1", 99L)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> service.generatePartUrls("sess-1", 99L, req));

        // Out of range part number -> 400
        when(sessionRepository.findBySessionIdAndOwnerIdForUpdate("sess-1", 1L)).thenReturn(Optional.of(session));
        MultipartPartUrlsRequest badPartReq = new MultipartPartUrlsRequest();
        badPartReq.setPartNumbers(List.of(4));
        assertThrows(InvalidRequestException.class, () -> service.generatePartUrls("sess-1", 1L, badPartReq));

        // Expired session -> marks EXPIRED, releases quota reservation, aborts S3
        session.setExpiresAt(LocalDateTime.now().minusMinutes(5));
        assertThrows(InvalidRequestException.class, () -> service.generatePartUrls("sess-1", 1L, req));
        assertEquals(MultipartUploadStatus.EXPIRED, session.getStatus());
        assertFalse(session.isReservedBytesActive());
        verify(s3Service).abortMultipartUpload("users/1/k.mkv", "up-1");
    }

    @Test
    void completeUpload_retainsCompletedS3ObjectAndQuotaOnTransientStorageOrDatabaseFailure() {
        MultipartUploadSession session = new MultipartUploadSession();
        session.setId(11L);
        session.setSessionId("sess-fail");
        session.setOwner(owner);
        session.setQuotaOwner(owner);
        session.setS3Key("users/1/fail.mkv");
        session.setS3UploadId("up-fail");
        session.setOriginalName("fail.mkv");
        session.setContentType("video/x-matroska");
        session.setDeclaredSize(1024L);
        session.setPartSizeBytes(1024L);
        session.setTotalParts(1);
        session.setStatus(MultipartUploadStatus.IN_PROGRESS);
        session.setReservedBytesActive(true);
        session.setExpiresAt(LocalDateTime.now().plusHours(1));

        MultipartCompleteRequest.CompletedPartDto partDto = new MultipartCompleteRequest.CompletedPartDto();
        partDto.setPartNumber(1);
        partDto.setETag("\"e1\"");
        MultipartCompleteRequest req = new MultipartCompleteRequest();
        req.setParts(List.of(partDto));

        when(sessionRepository.findBySessionIdAndOwnerId("sess-fail", 1L)).thenReturn(Optional.of(session));
        when(sessionRepository.findBySessionIdAndOwnerIdForUpdate("sess-fail", 1L)).thenReturn(Optional.of(session));
        when(sessionRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(session));
        when(sessionRepository.findById(11L)).thenReturn(Optional.of(session));

        // 1. Transient storage failure -> marks FAILED_RETRYABLE, keeps quota reserved & never deletes completed object
        when(s3Service.completeMultipartUpload(anyString(), anyString(), anyLong(), anyList(), any()))
                .thenThrow(new StorageException("S3 temporarily unreachable"));

        assertThrows(StorageException.class, () -> service.completeUpload("sess-fail", 1L, req));
        assertEquals(MultipartUploadStatus.FAILED_RETRYABLE, session.getStatus());
        assertEquals("RETRY_PENDING", session.getFinalizationPhase());
        assertTrue(session.isReservedBytesActive());
        assertNotNull(session.getFinalizationKey());
        assertNotNull(session.getFinalizationStartedAt());
        verify(s3Service, never()).deleteObject(anyString());
        verify(s3Service, never()).abortMultipartUpload(anyString(), anyString());

        // 2. DB failure after S3 complete -> retains completed S3 object & cached checksum, marks FAILED_RETRYABLE
        session.setStatus(MultipartUploadStatus.IN_PROGRESS);
        session.setFinalizedChecksum(null);
        session.setFinalizedSize(null);
        session.setReservedBytesActive(true);
        String sha = FileUtils.sha256Hex("abc".getBytes(StandardCharsets.UTF_8));
        doReturn(new S3Service.CompletedMultipartResult("ver-1", "\"final-etag\"", 1024L, sha))
                .when(s3Service).completeMultipartUpload(anyString(), anyString(), anyLong(), anyList(), any());
        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.findByS3Key("users/1/fail.mkv")).thenReturn(Optional.empty());
        when(fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(1L, sha)).thenReturn(Optional.empty());
        when(fileRepository.saveAndFlush(any(File.class))).thenThrow(new DataIntegrityViolationException("db error"));

        assertThrows(DataIntegrityViolationException.class, () -> service.completeUpload("sess-fail", 1L, req));
        verify(s3Service, never()).deleteObject("users/1/fail.mkv");
        assertEquals(MultipartUploadStatus.FAILED_RETRYABLE, session.getStatus());
        assertEquals(sha, session.getFinalizedChecksum());
        assertEquals(1024L, session.getFinalizedSize());
        assertTrue(session.isReservedBytesActive());
    }

    @Test
    void cleanupExpiredSessions_abortsS3AndReleasesQuotaReservations() {
        MultipartUploadSession expired1 = new MultipartUploadSession();
        expired1.setId(101L);
        expired1.setSessionId("exp-1");
        expired1.setS3Key("users/1/exp1.mp4");
        expired1.setS3UploadId("up-exp1");
        expired1.setReservedBytesActive(true);
        expired1.setStatus(MultipartUploadStatus.IN_PROGRESS);
        expired1.setExpiresAt(LocalDateTime.now().minusMinutes(1));

        when(sessionRepository.findExpiredActiveSessions(any(LocalDateTime.class))).thenReturn(List.of(expired1));
        when(sessionRepository.findById(101L)).thenReturn(Optional.of(expired1));

        int count = service.cleanupExpiredSessions();
        assertEquals(1, count);
        assertEquals(MultipartUploadStatus.EXPIRED, expired1.getStatus());
        assertFalse(expired1.isReservedBytesActive());
        verify(s3Service).abortMultipartUpload("users/1/exp1.mp4", "up-exp1");
        verify(partRepository).deleteBySessionId(101L);
    }

    @Test
    void resumeUpload_reconcilesS3ListPartsPreservesSameUploadIdAndRefreshesExpiry() {
        LocalDateTime now = LocalDateTime.now();
        MultipartUploadSession session = new MultipartUploadSession();
        session.setId(201L);
        session.setSessionId("sess-res");
        session.setOwner(owner);
        session.setQuotaOwner(owner);
        session.setS3Key("users/1/folders/root/movie.mkv");
        session.setS3UploadId("aws-up-keep");
        session.setOriginalName("movie.mkv");
        session.setContentType("video/x-matroska");
        session.setDeclaredSize(40L * 1024 * 1024);
        session.setPartSizeBytes(16L * 1024 * 1024);
        session.setTotalParts(3);
        session.setStatus(MultipartUploadStatus.PAUSED);
        session.setReservedBytesActive(true);
        session.setLastActivityAt(now.minusHours(10));
        session.setExpiresAt(now.plusHours(38));

        MultipartUploadPart staleDbPart3 = new MultipartUploadPart();
        staleDbPart3.setSession(session);
        staleDbPart3.setPartNumber(3);
        staleDbPart3.setETag("\"stale\"");
        staleDbPart3.setSizeBytes(8L * 1024 * 1024);

        MultipartUploadPart existingDbPart1 = new MultipartUploadPart();
        existingDbPart1.setSession(session);
        existingDbPart1.setPartNumber(1);
        existingDbPart1.setETag("\"e1\"");
        existingDbPart1.setSizeBytes(16L * 1024 * 1024);

        when(sessionRepository.findBySessionIdAndOwnerId("sess-res", 1L)).thenReturn(Optional.of(session));
        when(sessionRepository.findBySessionIdAndOwnerIdForUpdate("sess-res", 1L)).thenReturn(Optional.of(session));
        when(s3Service.listUploadedParts("users/1/folders/root/movie.mkv", "aws-up-keep")).thenReturn(List.of(
                new S3Service.UploadedPartInfo(1, "\"e1\"", 16L * 1024 * 1024),
                new S3Service.UploadedPartInfo(2, "\"e2\"", 16L * 1024 * 1024)
        ));
        when(partRepository.findBySessionIdOrderByPartNumberAsc(201L)).thenReturn(List.of(existingDbPart1, staleDbPart3));
        when(partRepository.save(any(MultipartUploadPart.class))).thenAnswer(inv -> inv.getArgument(0));

        MultipartSessionStatusResponse resumed = service.resumeUpload("sess-res", 1L);

        assertEquals("aws-up-keep", resumed.getUploadId());
        assertEquals("users/1/folders/root/movie.mkv", resumed.getObjectKey());
        assertEquals(MultipartUploadStatus.IN_PROGRESS, resumed.getStatus());
        assertEquals(2, resumed.getCompletedParts().size());
        assertEquals(List.of(3), resumed.getMissingPartNumbers());
        assertEquals(32L * 1024 * 1024, resumed.getUploadedBytes());
        assertTrue(session.getExpiresAt().isAfter(now.plusHours(47)));
        verify(partRepository).delete(staleDbPart3);
    }

    @Test
    void pauseAndConfirmAndOwnershipAndIdempotentCompletionWorkProperly() {
        MultipartUploadSession session = new MultipartUploadSession();
        session.setId(301L);
        session.setSessionId("sess-pause");
        session.setOwner(owner);
        session.setQuotaOwner(owner);
        session.setS3Key("users/1/folders/root/clip.mp4");
        session.setS3UploadId("aws-up-p");
        session.setOriginalName("clip.mp4");
        session.setContentType("video/mp4");
        session.setDeclaredSize(32L * 1024 * 1024);
        session.setPartSizeBytes(16L * 1024 * 1024);
        session.setTotalParts(2);
        session.setStatus(MultipartUploadStatus.IN_PROGRESS);
        session.setReservedBytesActive(true);
        session.setExpiresAt(LocalDateTime.now().plusHours(10));

        when(sessionRepository.findBySessionIdAndOwnerId("sess-pause", 99L)).thenReturn(Optional.empty());
        when(sessionRepository.findBySessionIdAndOwnerIdForUpdate("sess-pause", 99L)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> service.pauseUpload("sess-pause", 99L));
        assertThrows(ResourceNotFoundException.class, () -> service.getSessionStatus("sess-pause", 99L));

        when(sessionRepository.findBySessionIdAndOwnerIdForUpdate("sess-pause", 1L)).thenReturn(Optional.of(session));
        MultipartSessionStatusResponse paused = service.pauseUpload("sess-pause", 1L);
        assertEquals(MultipartUploadStatus.PAUSED, paused.getStatus());
        assertTrue(session.isReservedBytesActive());
        verify(s3Service, never()).abortMultipartUpload(anyString(), anyString());

        // Confirm duplicate part upsert updates cleanly without throwing
        MultipartUploadPart p1 = new MultipartUploadPart();
        p1.setSession(session);
        p1.setPartNumber(1);
        p1.setETag("\"old\"");
        p1.setSizeBytes(16L * 1024 * 1024);
        when(partRepository.findBySessionIdAndPartNumber(301L, 1)).thenReturn(Optional.of(p1));
        when(partRepository.findBySessionIdOrderByPartNumberAsc(301L)).thenReturn(List.of(p1));

        MultipartPartConfirmRequest confirmReq = new MultipartPartConfirmRequest();
        confirmReq.setETag("\"new-etag\"");
        confirmReq.setSizeBytes(16L * 1024 * 1024);
        MultipartSessionStatusResponse afterConfirm = service.confirmUploadedPart("sess-pause", 1L, 1, confirmReq);
        assertEquals("\"new-etag\"", afterConfirm.getCompletedParts().get(0).eTag());

        // Scheduler must never expire COMPLETED or active/unexpired sessions
        session.setStatus(MultipartUploadStatus.COMPLETED);
        session.setCompletedFileId(77L);
        session.setReservedBytesActive(false);

        File completedEntity = new File();
        completedEntity.setId(77L);
        completedEntity.setOriginalName("clip.mp4");
        completedEntity.setContentType("video/mp4");
        completedEntity.setSize(32L * 1024 * 1024);
        completedEntity.setCurrentVersion(1);

        when(sessionRepository.findBySessionIdAndOwnerId("sess-pause", 1L)).thenReturn(Optional.of(session));
        when(sessionRepository.findById(301L)).thenReturn(Optional.of(session));
        when(fileRepository.findById(77L)).thenReturn(Optional.of(completedEntity));

        FileResponse idempotent = service.completeUpload("sess-pause", 1L, new MultipartCompleteRequest());
        assertEquals(77L, idempotent.getId());
        verify(s3Service, never()).completeMultipartUpload(anyString(), anyString(), anyLong(), anyList(), any());
    }

    @Test
    void recoverInterruptedFinalizations_recoversCompletingSessionWithCompletedS3ObjectWithoutDuplicatesAndReleasesQuotaOnce() {
        String key = "users/1/folders/root/movie-recover.mkv";
        String sha = FileUtils.sha256Hex("movie-bytes".getBytes(StandardCharsets.UTF_8));

        MultipartUploadSession session = new MultipartUploadSession();
        session.setId(401L);
        session.setSessionId("sess-rec-401");
        session.setOwner(owner);
        session.setQuotaOwner(owner);
        session.setS3Key(key);
        session.setS3UploadId("up-401");
        session.setOriginalName("movie-recover.mkv");
        session.setContentType("video/x-matroska");
        session.setDeclaredSize(4096L);
        session.setPartSizeBytes(2048L);
        session.setTotalParts(2);
        session.setStatus(MultipartUploadStatus.COMPLETING);
        session.setFinalizationKey("fin-key-401");
        session.setFinalizationStartedAt(LocalDateTime.now().minusMinutes(5));
        session.setReservedBytesActive(true);
        session.setExpiresAt(LocalDateTime.now().plusHours(40));

        when(sessionRepository.findSessionsNeedingFinalizationRecovery(any(LocalDateTime.class)))
                .thenReturn(List.of(session));
        when(sessionRepository.findBySessionIdAndOwnerId("sess-rec-401", 1L)).thenReturn(Optional.of(session));
        when(sessionRepository.findBySessionIdAndOwnerIdForUpdate("sess-rec-401", 1L)).thenReturn(Optional.of(session));
        when(sessionRepository.findByIdForUpdate(401L)).thenReturn(Optional.of(session));
        when(sessionRepository.findById(401L)).thenReturn(Optional.of(session));
        when(s3Service.inspectObjectMetadata(key)).thenReturn(Optional.of(
                new S3Service.ObjectInspectionResult(key, 4096L, "\"e-rec\"", "v-rec", "video/x-matroska", true, java.time.Instant.now(), "AES256")));
        when(s3Service.verifyCompletedMultipartObject(key, 4096L, null, false))
                .thenReturn(new S3Service.CompletedMultipartResult("v-rec", "\"e-rec\"", 4096L, sha));
        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.findByS3Key(key)).thenReturn(Optional.empty());
        when(fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(1L, sha)).thenReturn(Optional.empty());
        when(fileRepository.saveAndFlush(any(File.class))).thenAnswer(inv -> {
            File f = inv.getArgument(0);
            f.setId(888L);
            return f;
        });
        when(fileVersionRepository.saveAndFlush(any(FileVersion.class))).thenAnswer(inv -> inv.getArgument(0));
        when(sessionRepository.saveAndFlush(any(MultipartUploadSession.class))).thenAnswer(inv -> inv.getArgument(0));

        int recovered = service.recoverInterruptedFinalizations();
        assertEquals(1, recovered);
        assertEquals(MultipartUploadStatus.COMPLETED, session.getStatus());
        assertEquals("COMPLETED", session.getFinalizationPhase());
        assertEquals(888L, session.getCompletedFileId());
        assertFalse(session.isReservedBytesActive());
        verify(s3Service, never()).completeMultipartUpload(anyString(), anyString(), anyLong(), anyList(), any());
        verify(s3Service, never()).deleteObject(anyString());
        verify(fileRepository, times(1)).saveAndFlush(any(File.class));
        verify(fileVersionRepository, times(1)).saveAndFlush(any(FileVersion.class));
        verify(activityLogService, times(1)).log(eq(owner), eq(ActivityAction.UPLOAD), contains("movie-recover.mkv"));
    }

    @Test
    void cleanupExpiredSessions_neverExpiresOrDeletesCompletingFailedRetryableOrCompletedSessions() {
        MultipartUploadSession completing = new MultipartUploadSession();
        completing.setId(501L);
        completing.setStatus(MultipartUploadStatus.COMPLETING);
        completing.setReservedBytesActive(true);
        completing.setExpiresAt(LocalDateTime.now().minusHours(5));

        MultipartUploadSession retryable = new MultipartUploadSession();
        retryable.setId(502L);
        retryable.setStatus(MultipartUploadStatus.FAILED_RETRYABLE);
        retryable.setReservedBytesActive(true);
        retryable.setExpiresAt(LocalDateTime.now().minusHours(5));

        when(sessionRepository.findExpiredActiveSessions(any(LocalDateTime.class))).thenReturn(List.of(completing, retryable));
        when(sessionRepository.findById(501L)).thenReturn(Optional.of(completing));
        when(sessionRepository.findById(502L)).thenReturn(Optional.of(retryable));

        int cleaned = service.cleanupExpiredSessions();
        assertEquals(0, cleaned);
        verify(s3Service, never()).abortMultipartUpload(anyString(), anyString());
        verify(s3Service, never()).deleteObject(anyString());
    }

    @Test
    void completeUpload_whenFileRowAlreadyExistsForKey_createsMissingVersionAndCompletesWithoutDuplicateFile() {
        String key = "users/1/folders/root/partial-commit.mkv";
        String sha = FileUtils.sha256Hex("partial".getBytes(StandardCharsets.UTF_8));

        MultipartUploadSession session = new MultipartUploadSession();
        session.setId(601L);
        session.setSessionId("sess-partial-601");
        session.setOwner(owner);
        session.setQuotaOwner(owner);
        session.setS3Key(key);
        session.setS3UploadId("up-601");
        session.setOriginalName("partial-commit.mkv");
        session.setContentType("video/x-matroska");
        session.setDeclaredSize(2048L);
        session.setPartSizeBytes(2048L);
        session.setTotalParts(1);
        session.setStatus(MultipartUploadStatus.FAILED_RETRYABLE);
        session.setFinalizedSize(2048L);
        session.setFinalizedChecksum(sha);
        session.setFinalizedEtag("\"etag-p\"");
        session.setFinalizedVersionId("ver-p");
        session.setReservedBytesActive(true);
        session.setExpiresAt(LocalDateTime.now().plusHours(48));

        File existingFile = new File();
        existingFile.setId(909L);
        existingFile.setOwner(owner);
        existingFile.setOriginalName("partial-commit.mkv");
        existingFile.setS3Key(key);
        existingFile.setSize(2048L);
        existingFile.setChecksum(sha);
        existingFile.setCurrentVersion(1);

        when(sessionRepository.findBySessionIdAndOwnerId("sess-partial-601", 1L)).thenReturn(Optional.of(session));
        when(sessionRepository.findBySessionIdAndOwnerIdForUpdate("sess-partial-601", 1L)).thenReturn(Optional.of(session));
        when(sessionRepository.findByIdForUpdate(601L)).thenReturn(Optional.of(session));
        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.findByS3Key(key)).thenReturn(Optional.of(existingFile));
        when(fileVersionRepository.findByFileIdAndS3Key(909L, key)).thenReturn(Optional.empty());
        when(fileVersionRepository.saveAndFlush(any(FileVersion.class))).thenAnswer(inv -> inv.getArgument(0));
        when(sessionRepository.saveAndFlush(any(MultipartUploadSession.class))).thenAnswer(inv -> inv.getArgument(0));

        FileResponse recovered = service.completeUpload("sess-partial-601", 1L, new MultipartCompleteRequest());
        assertEquals(909L, recovered.getId());
        assertEquals(MultipartUploadStatus.COMPLETED, session.getStatus());
        assertFalse(session.isReservedBytesActive());
        verify(fileRepository, never()).saveAndFlush(any(File.class));
        verify(fileVersionRepository, times(1)).saveAndFlush(any(FileVersion.class));
        verify(s3Service, never()).completeMultipartUpload(anyString(), anyString(), anyLong(), anyList(), any());
    }
}
