package com.filesphere.entity;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Immutable audit trail of recovery checkpoint creation, integrity verification,
 * corruption incidents, legacy baseline acceptance, and disaster recovery restores.
 */
@Entity
@Table(name = "recovery_audit_logs", indexes = {
        @Index(name = "idx_rec_audit_owner_occurred", columnList = "owner_id, occurred_at"),
        @Index(name = "idx_rec_audit_checkpoint", columnList = "checkpoint_id, occurred_at")
})
public class RecoveryAuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "owner_id", nullable = false)
    private Long ownerId;

    @Column(name = "actor_id", nullable = false)
    private Long actorId;

    @Column(name = "actor_email", length = 150)
    private String actorEmail;

    @Enumerated(EnumType.STRING)
    @Column(name = "action", nullable = false, length = 40)
    private RecoveryAuditAction action;

    @Column(name = "checkpoint_id")
    private Long checkpointId;

    @Column(name = "file_id")
    private Long fileId;

    @Column(name = "file_version_id")
    private Long fileVersionId;

    @Column(name = "restored_file_id")
    private Long restoredFileId;

    @Column(name = "restored_version_number")
    private Integer restoredVersionNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "integrity_status", length = 24)
    private IntegrityStatus integrityStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "failure_reason", length = 40)
    private IntegrityFailureReason failureReason;

    @Column(name = "verified_checksum", length = 64)
    private String verifiedChecksum;

    @Column(name = "details", nullable = false, length = 1000)
    private String details;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    @PrePersist
    void onCreate() {
        if (occurredAt == null) {
            occurredAt = Instant.now();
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

    public Long getActorId() {
        return actorId;
    }

    public void setActorId(Long actorId) {
        this.actorId = actorId;
    }

    public String getActorEmail() {
        return actorEmail;
    }

    public void setActorEmail(String actorEmail) {
        this.actorEmail = actorEmail;
    }

    public RecoveryAuditAction getAction() {
        return action;
    }

    public void setAction(RecoveryAuditAction action) {
        this.action = action;
    }

    public Long getCheckpointId() {
        return checkpointId;
    }

    public void setCheckpointId(Long checkpointId) {
        this.checkpointId = checkpointId;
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

    public Long getRestoredFileId() {
        return restoredFileId;
    }

    public void setRestoredFileId(Long restoredFileId) {
        this.restoredFileId = restoredFileId;
    }

    public Integer getRestoredVersionNumber() {
        return restoredVersionNumber;
    }

    public void setRestoredVersionNumber(Integer restoredVersionNumber) {
        this.restoredVersionNumber = restoredVersionNumber;
    }

    public IntegrityStatus getIntegrityStatus() {
        return integrityStatus;
    }

    public void setIntegrityStatus(IntegrityStatus integrityStatus) {
        this.integrityStatus = integrityStatus;
    }

    public IntegrityFailureReason getFailureReason() {
        return failureReason;
    }

    public void setFailureReason(IntegrityFailureReason failureReason) {
        this.failureReason = failureReason;
    }

    public String getVerifiedChecksum() {
        return verifiedChecksum;
    }

    public void setVerifiedChecksum(String verifiedChecksum) {
        this.verifiedChecksum = verifiedChecksum;
    }

    public String getDetails() {
        return details;
    }

    public void setDetails(String details) {
        this.details = details;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }

    public void setOccurredAt(Instant occurredAt) {
        this.occurredAt = occurredAt;
    }
}
