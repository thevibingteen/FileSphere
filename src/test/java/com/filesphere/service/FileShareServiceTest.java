package com.filesphere.service;

import com.filesphere.entity.File;
import com.filesphere.entity.FileShare;
import com.filesphere.entity.SharePermission;
import com.filesphere.entity.ShareType;
import com.filesphere.entity.User;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ShareLinkExpiredException;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileShareRepository;
import com.filesphere.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Tests the rules for direct sharing and public share links: unknown, revoked, expired, deleted, local/S3, and valid. */
@ExtendWith(MockitoExtension.class)
class FileShareServiceTest {

    @Mock private FileShareRepository fileShareRepository;
    @Mock private FileRepository fileRepository;
    @Mock private UserRepository userRepository;
    @Mock private S3Service s3Service;
    @Mock private ActivityLogService activityLogService;

    private FileShareService service;
    private User owner;
    private User collaborator;
    private File file;

    @BeforeEach
    void setUp() {
        service = new FileShareService(fileShareRepository, fileRepository, userRepository,
                s3Service, activityLogService);

        owner = new User();
        owner.setId(1L);
        owner.setName("Owner");
        owner.setEmail("owner@filesphere.dev");

        collaborator = new User();
        collaborator.setId(2L);
        collaborator.setName("Collaborator");
        collaborator.setEmail("collab@filesphere.dev");

        file = new File();
        file.setId(10L);
        file.setOwner(owner);
        file.setOriginalName("report.pdf");
        file.setContentType("application/pdf");
        file.setSize(128L);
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
    void openShareLinkStream_returnsDecryptedLocalStream_andEnforcesExpiry() throws Exception {
        byte[] bytes = "local-link-payload".getBytes(StandardCharsets.UTF_8);
        when(fileShareRepository.findByShareTokenAndRevokedFalse("tok"))
                .thenReturn(Optional.of(linkShare(LocalDateTime.now().plusDays(1))));
        when(s3Service.getObjectStream(file.getS3Key())).thenReturn(new ByteArrayInputStream(bytes));

        FileShareService.ResolvedShareStream resolved = service.openShareLinkStream("tok");
        assertEquals("report.pdf", resolved.fileName());
        assertEquals("application/pdf", resolved.contentType());
        assertEquals(128L, resolved.sizeBytes());
        assertArrayEquals(bytes, resolved.stream().readAllBytes());

        when(fileShareRepository.findByShareTokenAndRevokedFalse("expired-tok"))
                .thenReturn(Optional.of(linkShare(LocalDateTime.now().minusSeconds(1))));
        assertThrows(ShareLinkExpiredException.class, () -> service.openShareLinkStream("expired-tok"));
    }

    @Test
    void shareWithUser_updatesExistingPermissionAndRejectsSelfShare() {
        FileShare existing = new FileShare();
        existing.setId(55L);
        existing.setFile(file);
        existing.setSharedBy(owner);
        existing.setSharedWith(collaborator);
        existing.setShareType(ShareType.USER);
        existing.setPermission(SharePermission.VIEWER);

        when(fileRepository.findByIdAndOwnerId(10L, 1L)).thenReturn(Optional.of(file));
        when(userRepository.findByEmail("collab@filesphere.dev")).thenReturn(Optional.of(collaborator));
        when(fileShareRepository.findByFileIdAndRevokedFalse(10L)).thenReturn(List.of(existing));
        when(fileShareRepository.save(any(FileShare.class))).thenAnswer(inv -> inv.getArgument(0));

        var updated = service.shareWithUser(10L, 1L, "COLLAB@FileSphere.dev ", SharePermission.EDITOR);
        assertEquals(55L, updated.getId());
        assertEquals("EDITOR", updated.getPermission());
        assertEquals("owner@filesphere.dev", updated.getSharedByEmail());
        assertEquals("ACTIVE", updated.getStatus());

        when(userRepository.findByEmail("owner@filesphere.dev")).thenReturn(Optional.of(owner));
        assertThrows(InvalidRequestException.class,
                () -> service.shareWithUser(10L, 1L, "owner@filesphere.dev", SharePermission.VIEWER));
    }

    @Test
    void createShareLink_invalidExpiryMinutes_throwsInvalidRequest() {
        assertThrows(InvalidRequestException.class, () -> service.createShareLink(10L, 1L, 0));
        assertThrows(InvalidRequestException.class, () -> service.createShareLink(10L, 1L, -5));
        assertThrows(InvalidRequestException.class, () -> service.createShareLink(10L, 1L, 43201));
    }

    @Test
    void shareWithUser_invalidEmailFormat_throwsInvalidRequest() {
        assertThrows(InvalidRequestException.class,
                () -> service.shareWithUser(10L, 1L, "not-an-email", SharePermission.VIEWER));
    }
}
