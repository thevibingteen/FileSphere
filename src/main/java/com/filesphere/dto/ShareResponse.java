package com.filesphere.dto;

import com.filesphere.entity.FileShare;
import com.filesphere.entity.ShareType;

import java.time.LocalDateTime;

public class ShareResponse {

    private Long id;
    private Long fileId;
    private String fileName;
    private String sharedByName;
    private String sharedWithEmail; // null for LINK shares
    private String shareType;       // "USER" or "LINK"
    private String permission;      // "VIEWER" or "EDITOR"
    private String shareToken;      // only present for LINK shares, owner-facing only
    private LocalDateTime expiresAt;
    private LocalDateTime createdAt;

    public static ShareResponse from(FileShare share) {
        ShareResponse dto = new ShareResponse();
        dto.id = share.getId();
        dto.fileId = share.getFile().getId();
        dto.fileName = share.getFile().getOriginalName();
        dto.sharedByName = share.getSharedBy().getName();
        dto.sharedWithEmail = share.getSharedWith() != null ? share.getSharedWith().getEmail() : null;
        dto.shareType = share.getShareType().name();
        dto.permission = share.getPermission().name();
        dto.shareToken = (share.getShareType() == ShareType.LINK) ? share.getShareToken() : null;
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

    public String getSharedByName() {
        return sharedByName;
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

    public LocalDateTime getExpiresAt() {
        return expiresAt;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
