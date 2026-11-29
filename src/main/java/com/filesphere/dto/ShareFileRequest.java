package com.filesphere.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Body for POST /api/files/{id}/share.
 *
 * shareType = "USER": requires targetEmail; permission defaults to VIEWER.
 * shareType = "LINK": targetEmail is ignored; expiryMinutes controls how
 *   long the share stays valid (default: 7 days if not provided).
 */
public class ShareFileRequest {

    @NotBlank(message = "shareType is required (\"USER\" or \"LINK\")")
    private String shareType;

    private String targetEmail;

    private String permission; // "VIEWER" or "EDITOR" -- only used for USER shares

    private Integer expiryMinutes; // only used for LINK shares

    public String getShareType() {
        return shareType;
    }

    public void setShareType(String shareType) {
        this.shareType = shareType;
    }

    public String getTargetEmail() {
        return targetEmail;
    }

    public void setTargetEmail(String targetEmail) {
        this.targetEmail = targetEmail;
    }

    public String getPermission() {
        return permission;
    }

    public void setPermission(String permission) {
        this.permission = permission;
    }

    public Integer getExpiryMinutes() {
        return expiryMinutes;
    }

    public void setExpiryMinutes(Integer expiryMinutes) {
        this.expiryMinutes = expiryMinutes;
    }
}
