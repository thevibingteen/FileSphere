package com.filesphere.dto;

import java.time.LocalDateTime;

public class MultipartInitResponse {

    private String sessionId;
    private String uploadId;
    private String objectKey;
    private String uploadMode;
    private long partSizeBytes;
    private int totalParts;
    private LocalDateTime expiresAt;

    public MultipartInitResponse(String sessionId,
                                 String uploadId,
                                 String objectKey,
                                 String uploadMode,
                                 long partSizeBytes,
                                 int totalParts,
                                 LocalDateTime expiresAt) {
        this.sessionId = sessionId;
        this.uploadId = uploadId;
        this.objectKey = objectKey;
        this.uploadMode = uploadMode;
        this.partSizeBytes = partSizeBytes;
        this.totalParts = totalParts;
        this.expiresAt = expiresAt;
    }

    public String getSessionId() {
        return sessionId;
    }

    public String getUploadId() {
        return uploadId;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public String getUploadMode() {
        return uploadMode;
    }

    public long getPartSizeBytes() {
        return partSizeBytes;
    }

    public int getTotalParts() {
        return totalParts;
    }

    public LocalDateTime getExpiresAt() {
        return expiresAt;
    }
}
