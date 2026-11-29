package com.filesphere.service;

import com.filesphere.dto.MultipartInitRequest;
import com.filesphere.dto.MultipartInitResponse;
import com.filesphere.dto.UploadConfigResponse;
import com.filesphere.entity.MultipartUploadSession;
import com.filesphere.entity.MultipartUploadStatus;
import com.filesphere.entity.User;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileShareRepository;
import com.filesphere.repository.FileVersionRepository;
import com.filesphere.repository.FolderRepository;
import com.filesphere.repository.MultipartUploadPartRepository;
import com.filesphere.repository.MultipartUploadSessionRepository;
import com.filesphere.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class Phase4FMultipartQueueServiceTest {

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

    private MultipartUploadService service;
    private User owner;

    @BeforeEach
    void setUp() {
        lenient().when(transactionManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        FileService fileService = new FileService(
                fileRepository, fileVersionRepository, folderRepository, userRepository,
                fileShareRepository, s3Service, activityLogService, sessionRepository, partRepository);
        service = new MultipartUploadService(
                sessionRepository, partRepository, fileRepository, fileVersionRepository,
                folderRepository, userRepository, fileService, s3Service, activityLogService, transactionManager);

        owner = new User();
        owner.setId(1L);
        owner.setName("Owner");
        owner.setEmail("owner@filesphere.dev");
        owner.setStorageQuotaBytes(10L * 1024 * 1024 * 1024);

        lenient().when(s3Service.getStorageProvider()).thenReturn("s3");
        lenient().when(s3Service.getUploadMode()).thenReturn("S3_PRESIGNED");
    }

    @Test
    void initNewFileUpload_withSameClientUploadId_returnsExistingSessionWithoutDuplicateReservationOrS3Init() {
        MultipartUploadSession existing = new MultipartUploadSession();
        existing.setId(701L);
        existing.setSessionId("sess-dedup-701");
        existing.setClientUploadId("queue-item-123");
        existing.setOwner(owner);
        existing.setQuotaOwner(owner);
        existing.setOriginalName("queue-video.mp4");
        existing.setDeclaredSize(12L * 1024 * 1024);
        existing.setPartSizeBytes(5L * 1024 * 1024);
        existing.setTotalParts(3);
        existing.setS3Key("users/1/folders/root/dedup-queue-video.mp4");
        existing.setS3UploadId("up-dedup-701");
        existing.setStatus(MultipartUploadStatus.INITIATED);
        existing.setReservedBytesActive(true);
        existing.setExpiresAt(LocalDateTime.now().plusHours(48));

        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(sessionRepository.findExpiredActiveSessionsForOwner(eq(1L), any(LocalDateTime.class))).thenReturn(List.of());
        when(sessionRepository.findActiveByOwnerAndClientUploadId(eq(1L), eq("queue-item-123"), any(LocalDateTime.class)))
                .thenReturn(List.of(existing));

        MultipartInitRequest req = new MultipartInitRequest();
        req.setFilename("queue-video.mp4");
        req.setSize(12L * 1024 * 1024);
        req.setContentType("video/mp4");
        req.setClientUploadId("queue-item-123");

        MultipartInitResponse resp = service.initNewFileUpload(1L, req);
        assertEquals("sess-dedup-701", resp.getSessionId());
        assertEquals("up-dedup-701", resp.getUploadId());
        verify(s3Service, never()).initiateMultipartUpload(anyString(), anyString());
        verify(sessionRepository, never()).saveAndFlush(any());
    }

    @Test
    void getUploadConfig_returnsCallerQuotaAndConcurrencyLimits() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.sumRetainedBytesByOwner(1L)).thenReturn(3L * 1024 * 1024 * 1024);
        when(sessionRepository.sumActiveReservedBytesByOwner(eq(1L), any(LocalDateTime.class)))
                .thenReturn(1L * 1024 * 1024 * 1024);

        UploadConfigResponse cfg = service.getUploadConfig(1L);
        assertEquals(10L * 1024 * 1024 * 1024, cfg.getStorageQuotaBytes());
        assertEquals(3L * 1024 * 1024 * 1024, cfg.getStorageUsedBytes());
        assertEquals(1L * 1024 * 1024 * 1024, cfg.getReservedBytes());
        assertEquals(6L * 1024 * 1024 * 1024, cfg.getRemainingQuotaBytes());
        assertEquals(2, cfg.getMaxConcurrentSmallUploads());
        assertEquals(1, cfg.getMaxConcurrentLargeUploads());
        assertEquals(3, cfg.getMultipartPartConcurrency());
    }
}
