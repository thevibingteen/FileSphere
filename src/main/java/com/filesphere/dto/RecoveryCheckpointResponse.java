package com.filesphere.dto;

import com.filesphere.entity.CheckpointRecoveryStatus;
import com.filesphere.entity.IntegrityFailureReason;
import com.filesphere.entity.IntegrityStatus;
import com.filesphere.entity.RecoveryCheckpoint;

import java.time.Instant;

/**
 * Authenticated API representation of a protected SHA-256 recovery checkpoint.
 */
public class RecoveryCheckpointResponse {

    private Long id;
    private Long sourceFileId;
    private Long sourceFileVersionId;
    private Long sourceFolderId;
    private String originalName;
    private String contentType;
    private Long sizeBytes;
    private String expectedChecksum;
    private String checksumAlgorithm;
    private int versionNumber;
    private IntegrityStatus integrityStatus;
    private CheckpointRecoveryStatus recoveryStatus;
    private boolean sourceFileDeleted;
    private Instant sourceFileDeletedAt;
    private String trustLabel;
    private int creationRiskScore;
    private String provenance;
    private IntegrityFailureReason lastFailureReason;
    private String lastErrorMessage;
    private Instant lastVerifiedAt;
    private int restoredCount;
    private Instant lastRestoredAt;
    private Long lastRestoredFileId;
    private Instant expiresAt;
    private Instant createdAt;
    private Instant updatedAt;

    public static RecoveryCheckpointResponse from(RecoveryCheckpoint cp) {
        RecoveryCheckpointResponse dto = new RecoveryCheckpointResponse();
        dto.id = cp.getId();
        dto.sourceFileId = cp.getSourceFileId();
        dto.sourceFileVersionId = cp.getSourceFileVersionId();
        dto.sourceFolderId = cp.getSourceFolderId();
        dto.originalName = cp.getOriginalName();
        dto.contentType = cp.getContentType();
        dto.sizeBytes = cp.getSizeBytes();
        dto.expectedChecksum = cp.getExpectedChecksum();
        dto.checksumAlgorithm = cp.getChecksumAlgorithm();
        dto.versionNumber = cp.getVersionNumber();
        dto.integrityStatus = cp.getIntegrityStatus();
        dto.recoveryStatus = cp.getRecoveryStatus();
        dto.sourceFileDeleted = cp.isSourceFileDeleted();
        dto.sourceFileDeletedAt = cp.getSourceFileDeletedAt();
        dto.trustLabel = cp.getTrustLabel();
        dto.creationRiskScore = cp.getCreationRiskScore();
        dto.provenance = cp.getProvenance();
        dto.lastFailureReason = cp.getLastFailureReason();
        dto.lastErrorMessage = cp.getLastErrorMessage();
        dto.lastVerifiedAt = cp.getLastVerifiedAt();
        dto.restoredCount = cp.getRestoredCount();
        dto.lastRestoredAt = cp.getLastRestoredAt();
        dto.lastRestoredFileId = cp.getLastRestoredFileId();
        dto.expiresAt = cp.getExpiresAt();
        dto.createdAt = cp.getCreatedAt();
        dto.updatedAt = cp.getUpdatedAt();
        return dto;
    }

    public Long getId() {
        return id;
    }

    public Long getSourceFileId() {
        return sourceFileId;
    }

    public Long getSourceFileVersionId() {
        return sourceFileVersionId;
    }

    public Long getSourceFolderId() {
        return sourceFolderId;
    }

    public String getOriginalName() {
        return originalName;
    }

    public String getContentType() {
        return contentType;
    }

    public Long getSizeBytes() {
        return sizeBytes;
    }

    public String getExpectedChecksum() {
        return expectedChecksum;
    }

    public String getChecksumAlgorithm() {
        return checksumAlgorithm;
    }

    public int getVersionNumber() {
        return versionNumber;
    }

    public IntegrityStatus getIntegrityStatus() {
        return integrityStatus;
    }

    public CheckpointRecoveryStatus getRecoveryStatus() {
        return recoveryStatus;
    }

    public boolean isSourceFileDeleted() {
        return sourceFileDeleted;
    }

    public Instant getSourceFileDeletedAt() {
        return sourceFileDeletedAt;
    }

    public String getTrustLabel() {
        return trustLabel;
    }

    public int getCreationRiskScore() {
        return creationRiskScore;
    }

    public String getProvenance() {
        return provenance;
    }

    public IntegrityFailureReason getLastFailureReason() {
        return lastFailureReason;
    }

    public String getLastErrorMessage() {
        return lastErrorMessage;
    }

    public Instant getLastVerifiedAt() {
        return lastVerifiedAt;
    }

    public int getRestoredCount() {
        return restoredCount;
    }

    public Instant getLastRestoredAt() {
        return lastRestoredAt;
    }

    public Long getLastRestoredFileId() {
        return lastRestoredFileId;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
