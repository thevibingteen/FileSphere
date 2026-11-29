package com.filesphere.service;

import com.filesphere.entity.File;
import com.filesphere.entity.FileShare;
import com.filesphere.entity.ShareType;
import com.filesphere.entity.User;
import com.filesphere.exception.ShareLinkExpiredException;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileShareRepository;
import com.filesphere.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Tests the rules for public share links: unknown, revoked, expired, deleted, and valid. */
@ExtendWith(MockitoExtension.class)
class FileShareServiceTest {

    @Mock private FileShareRepository fileShareRepository;
    @Mock private FileRepository fileRepository;
    @Mock private UserRepository userRepository;
    @Mock private S3Service s3Service;
    @Mock private ActivityLogService activityLogService;

    private FileShareService service;
    private User owner;
    private File file;

    @BeforeEach
    void setUp() {
        service = new FileShareService(fileShareRepository, fileRepository, userRepository,
                s3Service, activityLogService);

        owner = new User();
        owner.setId(1L);
        owner.setName("Owner");

        file = new File();
        file.setId(10L);
        file.setOwner(owner);
        file.setOriginalName("report.pdf");
        file.setS3Key("users/1/folders/root/abc-report.pdf");
    }

    private FileShare linkShare(LocalDateTime expiresAt) {
        FileShare share = new FileShare();
        share.setFile(file);
        share.setSharedBy(owner);
        share.setShareType(ShareType.LINK);
        share.setShareToken("tok");
        share.setExpiresAt(expiresAt);
        return share;
    }

    @Test
    void unknownOrRevokedToken_isRejected() {
        when(fileShareRepository.findByShareTokenAndRevokedFalse("nope")).thenReturn(Optional.empty());

        assertThrows(ShareLinkExpiredException.class, () -> service.resolveShareLink("nope"));
        verify(s3Service, never()).generatePresignedDownloadUrl(any(), any(), any());
    }

    @Test
    void expiredLink_isRejected_andNoUrlIsGenerated() {
        when(fileShareRepository.findByShareTokenAndRevokedFalse("tok"))
                .thenReturn(Optional.of(linkShare(LocalDateTime.now().minusMinutes(1))));

        ShareLinkExpiredException ex = assertThrows(ShareLinkExpiredException.class,
                () -> service.resolveShareLink("tok"));

        assertTrue(ex.getMessage().contains("expired"));
        verify(s3Service, never()).generatePresignedDownloadUrl(any(), any(), any());
    }

    @Test
    void linkToTrashedFile_isRejected() {
        file.setDeleted(true);
        when(fileShareRepository.findByShareTokenAndRevokedFalse("tok"))
                .thenReturn(Optional.of(linkShare(LocalDateTime.now().plusDays(1))));

        assertThrows(ShareLinkExpiredException.class, () -> service.resolveShareLink("tok"));
    }

    @Test
    void validLink_returnsShortLivedPresignedUrl() {
        when(fileShareRepository.findByShareTokenAndRevokedFalse("tok"))
                .thenReturn(Optional.of(linkShare(LocalDateTime.now().plusDays(1))));
        when(s3Service.generatePresignedDownloadUrl(eq(file.getS3Key()), any(Duration.class), eq("report.pdf")))
                .thenReturn("https://example.invalid/presigned");

        Map<String, Object> result = service.resolveShareLink("tok");

        assertEquals("https://example.invalid/presigned", result.get("downloadUrl"));
        assertEquals("report.pdf", result.get("fileName"));
        // The raw S3 URL must only live for a few minutes (10 min in the current design).
        assertEquals(600L, result.get("expiresInSeconds"));
    }

    @Test
    void createShareLink_invalidExpiryMinutes_throwsInvalidRequest() {
        org.junit.jupiter.api.Assertions.assertThrows(com.filesphere.exception.InvalidRequestException.class,
                () -> service.createShareLink(10L, 1L, 0));
        org.junit.jupiter.api.Assertions.assertThrows(com.filesphere.exception.InvalidRequestException.class,
                () -> service.createShareLink(10L, 1L, -5));
        org.junit.jupiter.api.Assertions.assertThrows(com.filesphere.exception.InvalidRequestException.class,
                () -> service.createShareLink(10L, 1L, 43201));
    }

    @Test
    void shareWithUser_invalidEmailFormat_throwsInvalidRequest() {
        org.junit.jupiter.api.Assertions.assertThrows(com.filesphere.exception.InvalidRequestException.class,
                () -> service.shareWithUser(10L, 1L, "not-an-email", com.filesphere.entity.SharePermission.VIEWER));
    }
}