package com.filesphere.entity;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Durable cryptographic recovery checkpoint referencing an immutable backing
 * storage object, its expected SHA-256 baseline, version provenance, and
 * verification/recovery lifecycle state. Preserves recovery capability even when
 * the user deletes or permanently purges the active File row.
 */
@Entity
@Table(name = "recovery_checkpoints", indexes = {
        @Index(name = "idx_rec_cp_owner_created", columnList = "owner_id, created_at"),
        @Index(name = "idx_rec_cp_owner_status", columnList = "owner_id, recovery_status, integrity_status"),
        @Index(name = "idx_rec_cp_source_file", columnList = "source_file_id, version_number"),
        @Index(name = "idx_rec_cp_s3_key", columnList = "s3_key")
})
public class RecoveryCheckpoint {

    public static final String TRUST_LABEL_VERIFIED_RECOVERY_POINT = "VERIFIED RECOVERY POINT";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "owner_id", nullable = false)
    private Long ownerId;

    @Column(name = "source_file_id")
    private Long sourceFileId;

    @Column(name = "source_file_version_id")
    private Long sourceFileVersionId;

    @Column(name = "source_folder_id")
    private Long sourceFolderId;

    @Column(name = "original_name", nullable = false, length = 255)
    private String originalName;

    @Column(name = "content_type", nullable = false, length = 150)
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private Long sizeBytes;

    @Column(name = "s3_key", nullable = false, length = 512)
    private String s3Key;

    @Column(name = "s3_version_id", length = 255)
    private String s3VersionId;

    @Column(name = "expected_checksum", nullable = false, length = 64)
    private String expectedChecksum;

    @Column(name = "checksum_algorithm", nullable = false, length = 24)
    private String checksumAlgorithm = "SHA-256";

    @Column(name = "version_number", nullable = false)
    private int versionNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "integrity_status", nullable = false, length = 24)
    private IntegrityStatus integrityStatus = IntegrityStatus.VERIFIED;

    @Enumerated(EnumType.STRING)
    @Column(name = "recovery_status", nullable = false, length = 24)
    private CheckpointRecoveryStatus recoveryStatus = CheckpointRecoveryStatus.ACTIVE;

    @Column(name = "source_file_deleted", nullable = false)
    private boolean sourceFileDeleted = false;

    @Column(name = "source_file_deleted_at")
    private Instant sourceFileDeletedAt;

    @Column(name = "trust_label", nullable = false, length = 48)
    private String trustLabel = TRUST_LABEL_VERIFIED_RECOVERY_POINT;

    @Column(name = "creation_risk_score", nullable = false)
    private int creationRiskScore;

    @Column(name = "provenance", nullable = false, length = 64)
    private String provenance;

    @Enumerated(EnumType.STRING)
    @Column(name = "last_failure_reason", length = 40)
    private IntegrityFailureReason lastFailureReason = IntegrityFailureReason.NONE;

    @Column(name = "last_error_message", length = 500)
    private String lastErrorMessage;

    @Column(name = "last_verified_at")
    private Instant lastVerifiedAt;

    @Column(name = "restored_count", nullable = false)
    private int restoredCount = 0;

    @Column(name = "last_restored_at")
    private Instant lastRestoredAt;

    @Column(name = "last_restored_file_id")
    private Long lastRestoredFileId;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
        if (checksumAlgorithm == null || checksumAlgorithm.isBlank()) {
            checksumAlgorithm = "SHA-256";
        }
        if (integrityStatus == null) {
            integrityStatus = IntegrityStatus.VERIFIED;
        }
        if (recoveryStatus == null) {
            recoveryStatus = CheckpointRecoveryStatus.ACTIVE;
        }
        if (trustLabel == null || trustLabel.isBlank()) {
            trustLabel = TRUST_LABEL_VERIFIED_RECOVERY_POINT;
        }
        if (lastFailureReason == null) {
            lastFailureReason = IntegrityFailureReason.NONE;
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public Long getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(Long ownerId) {
        this.ownerId = ownerId;
    }

    public Long getSourceFileId() {
        return sourceFileId;
    }

    public void setSourceFileId(Long sourceFileId) {
        this.sourceFileId = sourceFileId;
    }

    public Long getSourceFileVersionId() {
        return sourceFileVersionId;
    }

    public void setSourceFileVersionId(Long sourceFileVersionId) {
        this.sourceFileVersionId = sourceFileVersionId;
    }

    public Long getSourceFolderId() {
        return sourceFolderId;
    }

    public void setSourceFolderId(Long sourceFolderId) {
        this.sourceFolderId = sourceFolderId;
    }

    public String getOriginalName() {
        return originalName;
    }

    public void setOriginalName(String originalName) {
        this.originalName = originalName;
    }

    public String getContentType() {
        return contentType;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    public Long getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(Long sizeBytes) {
        this.sizeBytes = sizeBytes;
    }

    public String getS3Key() {
        return s3Key;
    }

    public void setS3Key(String s3Key) {
        this.s3Key = s3Key;
    }

    public String getS3VersionId() {
        return s3VersionId;
    }

    public void setS3VersionId(String s3VersionId) {
        this.s3VersionId = s3VersionId;
    }

    public String getExpectedChecksum() {
        return expectedChecksum;
    }

    public void setExpectedChecksum(String expectedChecksum) {
        this.expectedChecksum = expectedChecksum;
    }

    public String getChecksumAlgorithm() {
        return checksumAlgorithm;
    }

    public void setChecksumAlgorithm(String checksumAlgorithm) {
        this.checksumAlgorithm = checksumAlgorithm;
    }

    public int getVersionNumber() {
        return versionNumber;
    }

    public void setVersionNumber(int versionNumber) {
        this.versionNumber = versionNumber;
    }

    public IntegrityStatus getIntegrityStatus() {
        return integrityStatus;
    }

    public void setIntegrityStatus(IntegrityStatus integrityStatus) {
        this.integrityStatus = integrityStatus;
    }

    public CheckpointRecoveryStatus getRecoveryStatus() {
        return recoveryStatus;
    }

    public void setRecoveryStatus(CheckpointRecoveryStatus recoveryStatus) {
        this.recoveryStatus = recoveryStatus;
    }

    public boolean isSourceFileDeleted() {
        return sourceFileDeleted;
    }

    public void setSourceFileDeleted(boolean sourceFileDeleted) {
        this.sourceFileDeleted = sourceFileDeleted;
    }

    public Instant getSourceFileDeletedAt() {
        return sourceFileDeletedAt;
    }

    public void setSourceFileDeletedAt(Instant sourceFileDeletedAt) {
        this.sourceFileDeletedAt = sourceFileDeletedAt;
    }

    public String getTrustLabel() {
        return trustLabel;
    }

    public void setTrustLabel(String trustLabel) {
        this.trustLabel = trustLabel;
    }

    public int getCreationRiskScore() {
        return creationRiskScore;
    }

    public void setCreationRiskScore(int creationRiskScore) {
        this.creationRiskScore = creationRiskScore;
    }

    public String getProvenance() {
        return provenance;
    }

    public void setProvenance(String provenance) {
        this.provenance = provenance;
    }

    public IntegrityFailureReason getLastFailureReason() {
        return lastFailureReason;
    }

    public void setLastFailureReason(IntegrityFailureReason lastFailureReason) {
        this.lastFailureReason = lastFailureReason;
    }

    public String getLastErrorMessage() {
        return lastErrorMessage;
    }

    public void setLastErrorMessage(String lastErrorMessage) {
        this.lastErrorMessage = lastErrorMessage;
    }

    public Instant getLastVerifiedAt() {
        return lastVerifiedAt;
    }

    public void setLastVerifiedAt(Instant lastVerifiedAt) {
        this.lastVerifiedAt = lastVerifiedAt;
    }

    public int getRestoredCount() {
        return restoredCount;
    }

    public void setRestoredCount(int restoredCount) {
        this.restoredCount = restoredCount;
    }

    public Instant getLastRestoredAt() {
        return lastRestoredAt;
    }

    public void setLastRestoredAt(Instant lastRestoredAt) {
        this.lastRestoredAt = lastRestoredAt;
    }

    public Long getLastRestoredFileId() {
        return lastRestoredFileId;
    }

    public void setLastRestoredFileId(Long lastRestoredFileId) {
        this.lastRestoredFileId = lastRestoredFileId;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
