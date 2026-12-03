package com.filesphere.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.filesphere.entity.MultipartUploadStatus;

import java.time.LocalDateTime;
import java.util.List;

public class MultipartSessionStatusResponse {

    public record CompletedPartSummary(int partNumber, @JsonProperty("eTag") String eTag, Long sizeBytes) {
    }

    private String sessionId;
    private String uploadId;
    private String objectKey;
    private String uploadMode;
    private String storageProvider;
    private Long targetFileId;
    private Long folderId;
    private String filename;
    private String contentType;
    private long declaredSize;
    private Long fileLastModified;
    private long partSizeBytes;
    private int totalParts;
    private MultipartUploadStatus status;
    private String finalizationPhase;
    private LocalDateTime finalizationStartedAt;
    private int finalizationAttempts;
    private String lastError;
    private Long completedFileId;
    private long uploadedBytes;
    private List<CompletedPartSummary> completedParts;
    private List<Integer> missingPartNumbers;
    private LocalDateTime createdAt;
    private LocalDateTime lastActivityAt;
    private LocalDateTime expiresAt;

    public MultipartSessionStatusResponse(String sessionId,
                                          String uploadId,
                                          String objectKey,
                                          String uploadMode,
                                          String storageProvider,
                                          Long targetFileId,
                                          Long folderId,
                                          String filename,
                                          String contentType,
                                          long declaredSize,
                                          Long fileLastModified,
                                          long partSizeBytes,
                                          int totalParts,
                                          MultipartUploadStatus status,
                                          Long completedFileId,
                                          long uploadedBytes,
                                          List<CompletedPartSummary> completedParts,
                                          List<Integer> missingPartNumbers,
                                          LocalDateTime createdAt,
                                          LocalDateTime lastActivityAt,
                                          LocalDateTime expiresAt) {
        this(sessionId, uploadId, objectKey, uploadMode, storageProvider, targetFileId, folderId,
                filename, contentType, declaredSize, fileLastModified, partSizeBytes, totalParts,
                status, null, null, 0, null, completedFileId, uploadedBytes,
                completedParts, missingPartNumbers, createdAt, lastActivityAt, expiresAt);
    }

    public MultipartSessionStatusResponse(String sessionId,
                                          String uploadId,
                                          String objectKey,
                                          String uploadMode,
                                          String storageProvider,
                                          Long targetFileId,
                                          Long folderId,
                                          String filename,
                                          String contentType,
                                          long declaredSize,
                                          Long fileLastModified,
                                          long partSizeBytes,
                                          int totalParts,
                                          MultipartUploadStatus status,
                                          String finalizationPhase,
                                          LocalDateTime finalizationStartedAt,
                                          int finalizationAttempts,
                                          String lastError,
                                          Long completedFileId,
                                          long uploadedBytes,
                                          List<CompletedPartSummary> completedParts,
                                          List<Integer> missingPartNumbers,
                                          LocalDateTime createdAt,
                                          LocalDateTime lastActivityAt,
                                          LocalDateTime expiresAt) {
        this.sessionId = sessionId;
        this.uploadId = uploadId;
        this.objectKey = objectKey;
        this.uploadMode = uploadMode;
        this.storageProvider = storageProvider;
        this.targetFileId = targetFileId;
        this.folderId = folderId;
        this.filename = filename;
        this.contentType = contentType;
        this.declaredSize = declaredSize;
        this.fileLastModified = fileLastModified;
        this.partSizeBytes = partSizeBytes;
        this.totalParts = totalParts;
        this.status = status;
        this.finalizationPhase = finalizationPhase;
        this.finalizationStartedAt = finalizationStartedAt;
        this.finalizationAttempts = finalizationAttempts;
        this.lastError = lastError;
        this.completedFileId = completedFileId;
        this.uploadedBytes = uploadedBytes;
        this.completedParts = completedParts;
        this.missingPartNumbers = missingPartNumbers;
        this.createdAt = createdAt;
        this.lastActivityAt = lastActivityAt;
        this.expiresAt = expiresAt;
    }

    public String getSessionId() { return sessionId; }
    public String getUploadId() { return uploadId; }
    public String getObjectKey() { return objectKey; }
    public String getUploadMode() { return uploadMode; }
    public String getStorageProvider() { return storageProvider; }
    public Long getTargetFileId() { return targetFileId; }
    public Long getFolderId() { return folderId; }
    public String getFilename() { return filename; }
    public String getContentType() { return contentType; }
    public long getDeclaredSize() { return declaredSize; }
    public Long getFileLastModified() { return fileLastModified; }
    public long getPartSizeBytes() { return partSizeBytes; }
    public int getTotalParts() { return totalParts; }
    public MultipartUploadStatus getStatus() { return status; }
    public String getFinalizationPhase() { return finalizationPhase; }
    public LocalDateTime getFinalizationStartedAt() { return finalizationStartedAt; }
    public int getFinalizationAttempts() { return finalizationAttempts; }
    public String getLastError() { return lastError; }
    public Long getCompletedFileId() { return completedFileId; }
    public long getUploadedBytes() { return uploadedBytes; }
    public List<CompletedPartSummary> getCompletedParts() { return completedParts; }
    public List<Integer> getMissingPartNumbers() { return missingPartNumbers; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public LocalDateTime getLastActivityAt() { return lastActivityAt; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
}
