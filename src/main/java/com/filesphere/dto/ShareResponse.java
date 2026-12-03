package com.filesphere.dto;

import com.filesphere.entity.File;
import com.filesphere.entity.FileShare;
import com.filesphere.entity.ShareType;

import java.time.LocalDateTime;

public class ShareResponse {

    private Long id;
    private Long fileId;
    private String fileName;
    private String contentType;
    private Long fileSize;
    private int currentVersion;
    private String sharedByName;
    private String sharedByEmail;
    private String sharedWithEmail; // null for LINK shares
    private String shareType;       // "USER" or "LINK"
    private String permission;      // "VIEWER" or "EDITOR"
    private String shareToken;      // only present for LINK shares, owner-facing only
    private String status;          // "ACTIVE", "EXPIRED", or "REVOKED"
    private LocalDateTime expiresAt;
    private LocalDateTime createdAt;

    public static ShareResponse from(FileShare share) {
        ShareResponse dto = new ShareResponse();
        File file = share.getFile();
        dto.id = share.getId();
        dto.fileId = file.getId();
        dto.fileName = file.getOriginalName();
        dto.contentType = file.getContentType();
        dto.fileSize = file.getSize();
        dto.currentVersion = file.getCurrentVersion();
        dto.sharedByName = share.getSharedBy().getName();
        dto.sharedByEmail = share.getSharedBy().getEmail();
        dto.sharedWithEmail = share.getSharedWith() != null ? share.getSharedWith().getEmail() : null;
        dto.shareType = share.getShareType().name();
        dto.permission = share.getPermission().name();
        dto.shareToken = (share.getShareType() == ShareType.LINK) ? share.getShareToken() : null;
        if (share.isRevoked()) {
            dto.status = "REVOKED";
        } else if (share.getExpiresAt() != null && share.getExpiresAt().isBefore(LocalDateTime.now())) {
            dto.status = "EXPIRED";
        } else {
            dto.status = "ACTIVE";
        }
        dto.expiresAt = share.getExpiresAt();
        dto.createdAt = share.getCreatedAt();
        return dto;
    }

    public Long getId() {
        return id;
    }

    public Long getFileId() {
        return fileId;
    }

    public String getFileName() {
        return fileName;
    }

    public String getContentType() {
        return contentType;
    }

    public Long getFileSize() {
        return fileSize;
    }

    public int getCurrentVersion() {
        return currentVersion;
    }

    public String getSharedByName() {
        return sharedByName;
    }

    public String getSharedByEmail() {
        return sharedByEmail;
    }

    public String getSharedWithEmail() {
        return sharedWithEmail;
    }

    public String getShareType() {
        return shareType;
    }

    public String getPermission() {
        return permission;
    }

    public String getShareToken() {
        return shareToken;
    }

    public String getStatus() {
        return status;
    }

    public LocalDateTime getExpiresAt() {
        return expiresAt;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
