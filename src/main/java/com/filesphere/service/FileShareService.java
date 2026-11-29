package com.filesphere.service;

import com.filesphere.dto.ShareResponse;
import com.filesphere.entity.*;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.exception.ShareLinkExpiredException;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileShareRepository;
import com.filesphere.repository.UserRepository;
import com.filesphere.util.FileUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class FileShareService {

    public record ResolvedShareStream(InputStream stream, String fileName, String contentType, long sizeBytes) {
    }

    // Default link lifetime if the caller doesn't specify one: 7 days.
    private static final int DEFAULT_LINK_EXPIRY_MINUTES = 7 * 24 * 60;

    // Links can never be created with a lifetime longer than 30 days.
    private static final int MAX_LINK_EXPIRY_MINUTES = 30 * 24 * 60;

    // How long the actual raw S3 URL stays valid once someone opens a
    // share link. Deliberately short -- the LONG-lived, revocable part is
    // our own token in the database, not the raw AWS URL.
    private static final Duration PRESIGNED_DOWNLOAD_VALIDITY = Duration.ofMinutes(10);
    private static final Pattern SIMPLE_EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private final FileShareRepository fileShareRepository;
    private final FileRepository fileRepository;
    private final UserRepository userRepository;
    private final S3Service s3Service;
    private final ActivityLogService activityLogService;

    public FileShareService(FileShareRepository fileShareRepository,
                             FileRepository fileRepository,
                             UserRepository userRepository,
                             S3Service s3Service,
                             ActivityLogService activityLogService) {
        this.fileShareRepository = fileShareRepository;
        this.fileRepository = fileRepository;
        this.userRepository = userRepository;
        this.s3Service = s3Service;
        this.activityLogService = activityLogService;
    }

    @Transactional
    public ShareResponse shareWithUser(Long fileId, Long ownerId, String targetEmail, SharePermission permission) {
        if (targetEmail == null || targetEmail.isBlank()) {
            throw new InvalidRequestException("targetEmail is required for a USER share.");
        }
        String normalizedEmail = targetEmail.trim().toLowerCase();
        if (!SIMPLE_EMAIL.matcher(normalizedEmail).matches()) {
            throw new InvalidRequestException("targetEmail must be a valid email address.");
        }

        File file = getOwnedActiveFile(fileId, ownerId);
        User target = userRepository.findByEmail(normalizedEmail)
                .orElseThrow(() -> new ResourceNotFoundException("No FileSphere user found with that email."));

        if (target.getId().equals(ownerId)) {
            throw new InvalidRequestException("You cannot share a file with yourself.");
        }

        // If an active share to this exact user already exists, just
        // update its permission instead of creating a duplicate row.
        Optional<FileShare> existing = fileShareRepository.findByFileIdAndRevokedFalse(fileId).stream()
                .filter(s -> s.getShareType() == ShareType.USER
                        && s.getSharedWith() != null
                        && s.getSharedWith().getId().equals(target.getId()))
                .findFirst();

        FileShare share = existing.orElseGet(FileShare::new);
        share.setFile(file);
        share.setSharedBy(file.getOwner());
        share.setSharedWith(target);
        share.setShareType(ShareType.USER);
        share.setPermission(permission);

        FileShare saved = fileShareRepository.save(share);
        activityLogService.log(file.getOwner(), ActivityAction.SHARE,
                "Shared \"" + file.getOriginalName() + "\" with " + normalizedEmail);

        return ShareResponse.from(saved);
    }

    @Transactional
    public ShareResponse createShareLink(Long fileId, Long ownerId, Integer expiryMinutes) {
        if (expiryMinutes != null && (expiryMinutes < 1 || expiryMinutes > MAX_LINK_EXPIRY_MINUTES)) {
            throw new InvalidRequestException("expiryMinutes must be between 1 and " + MAX_LINK_EXPIRY_MINUTES + ".");
        }

        File file = getOwnedActiveFile(fileId, ownerId);

        int minutes = (expiryMinutes != null) ? expiryMinutes : DEFAULT_LINK_EXPIRY_MINUTES;

        FileShare share = new FileShare();
        share.setFile(file);
        share.setSharedBy(file.getOwner());
        share.setSharedWith(null);
        share.setShareType(ShareType.LINK);
        share.setPermission(SharePermission.VIEWER);
        share.setShareToken(FileUtils.generateShareToken());
        share.setExpiresAt(LocalDateTime.now().plusMinutes(minutes));

        FileShare saved = fileShareRepository.save(share);
        activityLogService.log(file.getOwner(), ActivityAction.SHARE,
                "Created a share link for \"" + file.getOriginalName() + "\"");

        return ShareResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public List<ShareResponse> listSharedWithMe(Long userId) {
        LocalDateTime now = LocalDateTime.now();
        return fileShareRepository.findBySharedWithIdAndRevokedFalse(userId).stream()
                .filter(share -> share.getExpiresAt() == null || share.getExpiresAt().isAfter(now))
                .filter(share -> !share.getFile().isDeleted())
                .map(ShareResponse::from)
                .collect(Collectors.toList());
    }

    /** Owner-only: lists everyone/every link a specific file has been shared with, for management. */
    @Transactional(readOnly = true)
    public List<ShareResponse> listSharesForFile(Long fileId, Long ownerId) {
        getOwnedActiveFile(fileId, ownerId); // just for the ownership check
        return fileShareRepository.findByFileIdAndRevokedFalse(fileId).stream()
                .map(ShareResponse::from)
                .collect(Collectors.toList());
    }

    @Transactional
    public void revokeShare(Long shareId, Long ownerId) {
        FileShare share = fileShareRepository.findById(shareId)
                .orElseThrow(() -> new ResourceNotFoundException("Share not found"));

        if (!share.getSharedBy().getId().equals(ownerId)) {
            throw new ResourceNotFoundException("Share not found");
        }

        share.setRevoked(true);
        fileShareRepository.save(share);

        activityLogService.log(share.getSharedBy(), ActivityAction.UNSHARE,
                "Revoked sharing for \"" + share.getFile().getOriginalName() + "\"");
    }

    /**
     * PUBLIC path (no login required) -- reached by anyone who has the
     * token, e.g. from a pasted link. Security here comes from the token
     * being long, random, and unguessable, PLUS being checked against
     * revoked/expiry every single time it's opened.
     *
     * We only generate the actual S3 presigned URL right now, at the
     * moment of opening -- not when the link was created -- and it's only
     * valid for a few minutes. This means even if someone bookmarks or
     * forwards the raw AWS URL, it stops working almost immediately,
     * while the share link itself keeps working until it expires or the
     * owner revokes it.
     */
    @Transactional
    public Map<String, Object> resolveShareLink(String token) {
        FileShare share = validateActiveShareLink(token);
        File file = share.getFile();

        String url = s3Service.generatePresignedDownloadUrl(file.getS3Key(), PRESIGNED_DOWNLOAD_VALIDITY, file.getOriginalName());
        activityLogService.log(share.getSharedBy(), ActivityAction.DOWNLOAD,
                "Shared link opened for \"" + file.getOriginalName() + "\"");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("downloadUrl", url);
        result.put("fileName", file.getOriginalName());
        result.put("expiresInSeconds", PRESIGNED_DOWNLOAD_VALIDITY.getSeconds());
        return result;
    }

    @Transactional
    public ResolvedShareStream openShareLinkStream(String token) {
        FileShare share = validateActiveShareLink(token);
        File file = share.getFile();

        InputStream stream = s3Service.getObjectStream(file.getS3Key());
        activityLogService.log(share.getSharedBy(), ActivityAction.DOWNLOAD,
                "Shared link downloaded for \"" + file.getOriginalName() + "\"");
        return new ResolvedShareStream(stream, file.getOriginalName(), file.getContentType(), file.getSize());
    }

    private FileShare validateActiveShareLink(String token) {
        FileShare share = fileShareRepository.findByShareTokenAndRevokedFalse(token)
                .orElseThrow(() -> new ShareLinkExpiredException("This link is invalid or has been revoked."));

        if (share.getExpiresAt() != null && share.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new ShareLinkExpiredException("This share link has expired.");
        }

        File file = share.getFile();
        if (file.isDeleted()) {
            throw new ShareLinkExpiredException("This file is no longer available.");
        }
        return share;
    }

    private File getOwnedActiveFile(Long fileId, Long ownerId) {
        File file = fileRepository.findByIdAndOwnerId(fileId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
        if (file.isDeleted()) {
            throw new ResourceNotFoundException("File not found");
        }
        return file;
    }
}
