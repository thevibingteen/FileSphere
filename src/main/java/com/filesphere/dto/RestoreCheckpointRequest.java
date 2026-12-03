package com.filesphere.dto;

import jakarta.validation.constraints.Size;

/**
 * Optional caller options when restoring a verified recovery checkpoint.
 */
public class RestoreCheckpointRequest {

    @Size(max = 255, message = "targetFilename must not exceed 255 characters")
    private String targetFilename;

    private Long targetFolderId;

    @Size(max = 500, message = "reason must not exceed 500 characters")
    private String reason;

    public String getTargetFilename() {
        return targetFilename;
    }

    public void setTargetFilename(String targetFilename) {
        this.targetFilename = targetFilename;
    }

    public Long getTargetFolderId() {
        return targetFolderId;
    }

    public void setTargetFolderId(Long targetFolderId) {
        this.targetFolderId = targetFolderId;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }
}
