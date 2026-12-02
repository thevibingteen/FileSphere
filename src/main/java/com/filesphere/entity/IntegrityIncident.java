package com.filesphere.entity;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Persistent record of a detected SHA-256 mismatch, size mismatch, missing object,
 * or storage read failure during download, manual verification, or recovery.
 */
@Entity
@Table(name = "integrity_incidents", indexes = {
        @Index(name = "idx_int_inc_owner_status", columnList = "owner_id, status, last_detected_at"),
        @Index(name = "idx_int_inc_file", columnList = "file_id"),
        @Index(name = "idx_int_inc_checkpoint", columnList = "checkpoint_id")
}, uniqueConstraints = {
        @UniqueConstraint(name = "uk_int_inc_dedup_key", columnNames = {"dedup_key"})
})
public class IntegrityIncident {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "owner_id", nullable = false)
    private Long ownerId;

    @Column(name = "dedup_key", length = 180)
    private String dedupKey;

    @Column(name = "file_id")
    private Long fileId;

    @Column(name = "file_version_id")
    private Long fileVersionId;

    @Column(name = "checkpoint_id")
    private Long checkpointId;

    @Column(name = "original_name", nullable = false, length = 255)
    private String originalName;

    @Column(name = "s3_key", nullable = false, length = 512)
    private String s3Key;

    @Column(name = "operation", nullable = false, length = 48)
    private String operation;

    @Enumerated(EnumType.STRING)
    @Column(name = "failure_reason", nullable = false, length = 40)
    private IntegrityFailureReason failureReason;

    @Column(name = "expected_checksum", length = 64)
    private String expectedChecksum;

    @Column(name = "actual_checksum", length = 64)
    private String actualChecksum;

    @Column(name = "expected_size_bytes")
    private Long expectedSizeBytes;

    @Column(name = "actual_size_bytes")
    private Long actualSizeBytes;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    private IntegrityIncidentStatus status = IntegrityIncidentStatus.OPEN;

    @Column(name = "occurrence_count", nullable = false)
    private int occurrenceCount = 1;

    @Column(name = "details", nullable = false, length = 1000)
    private String details;

    @Column(name = "first_detected_at", nullable = false, updatable = false)
    private Instant firstDetectedAt;

    @Column(name = "last_detected_at", nullable = false)
    private Instant lastDetectedAt;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    @Column(name = "resolution_notes", length = 500)
    private String resolutionNotes;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (firstDetectedAt == null) {
            firstDetectedAt = now;
        }
        if (lastDetectedAt == null) {
            lastDetectedAt = now;
        }
        if (status == null) {
            status = IntegrityIncidentStatus.OPEN;
        }
        if (occurrenceCount <= 0) {
            occurrenceCount = 1;
        }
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

    public String getDedupKey() {
        return dedupKey;
    }

    public void setDedupKey(String dedupKey) {
        this.dedupKey = dedupKey;
    }

    public Long getFileId() {
        return fileId;
    }

    public void setFileId(Long fileId) {
        this.fileId = fileId;
    }

    public Long getFileVersionId() {
        return fileVersionId;
    }

    public void setFileVersionId(Long fileVersionId) {
        this.fileVersionId = fileVersionId;
    }

    public Long getCheckpointId() {
        return checkpointId;
    }

    public void setCheckpointId(Long checkpointId) {
        this.checkpointId = checkpointId;
    }

    public String getOriginalName() {
        return originalName;
    }

    public void setOriginalName(String originalName) {
        this.originalName = originalName;
    }

    public String getS3Key() {
        return s3Key;
    }

    public void setS3Key(String s3Key) {
        this.s3Key = s3Key;
    }

    public String getOperation() {
        return operation;
    }

    public void setOperation(String operation) {
        this.operation = operation;
    }

    public IntegrityFailureReason getFailureReason() {
        return failureReason;
    }

    public void setFailureReason(IntegrityFailureReason failureReason) {
        this.failureReason = failureReason;
    }

    public String getExpectedChecksum() {
        return expectedChecksum;
    }

    public void setExpectedChecksum(String expectedChecksum) {
        this.expectedChecksum = expectedChecksum;
    }

    public String getActualChecksum() {
        return actualChecksum;
    }

    public void setActualChecksum(String actualChecksum) {
        this.actualChecksum = actualChecksum;
    }

    public Long getExpectedSizeBytes() {
        return expectedSizeBytes;
    }

    public void setExpectedSizeBytes(Long expectedSizeBytes) {
        this.expectedSizeBytes = expectedSizeBytes;
    }

    public Long getActualSizeBytes() {
        return actualSizeBytes;
    }

    public void setActualSizeBytes(Long actualSizeBytes) {
        this.actualSizeBytes = actualSizeBytes;
    }

    public IntegrityIncidentStatus getStatus() {
        return status;
    }

    public void setStatus(IntegrityIncidentStatus status) {
        this.status = status;
    }

    public int getOccurrenceCount() {
        return occurrenceCount;
    }

    public void setOccurrenceCount(int occurrenceCount) {
        this.occurrenceCount = occurrenceCount;
    }

    public String getDetails() {
        return details;
    }

    public void setDetails(String details) {
        this.details = details;
    }

    public Instant getFirstDetectedAt() {
        return firstDetectedAt;
    }

    public void setFirstDetectedAt(Instant firstDetectedAt) {
        this.firstDetectedAt = firstDetectedAt;
    }

    public Instant getLastDetectedAt() {
        return lastDetectedAt;
    }

    public void setLastDetectedAt(Instant lastDetectedAt) {
        this.lastDetectedAt = lastDetectedAt;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(Instant resolvedAt) {
        this.resolvedAt = resolvedAt;
    }

    public String getResolutionNotes() {
        return resolutionNotes;
    }

    public void setResolutionNotes(String resolutionNotes) {
        this.resolutionNotes = resolutionNotes;
    }
}
