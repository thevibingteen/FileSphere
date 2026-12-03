package com.filesphere.dto;

import com.filesphere.entity.IntegrityFailureReason;
import com.filesphere.entity.IntegrityStatus;
import com.filesphere.entity.RecoveryAuditAction;
import com.filesphere.entity.RecoveryAuditLog;

import java.time.Instant;

public class RecoveryAuditResponse {

    private Long id;
    private RecoveryAuditAction action;
    private Long checkpointId;
    private Long fileId;
    private Long fileVersionId;
    private Long restoredFileId;
    private Integer restoredVersionNumber;
    private IntegrityStatus integrityStatus;
    private IntegrityFailureReason failureReason;
    private String verifiedChecksum;
    private String details;
    private Instant occurredAt;

    public static RecoveryAuditResponse from(RecoveryAuditLog entry) {
        RecoveryAuditResponse dto = new RecoveryAuditResponse();
        dto.id = entry.getId();
        dto.action = entry.getAction();
        dto.checkpointId = entry.getCheckpointId();
        dto.fileId = entry.getFileId();
        dto.fileVersionId = entry.getFileVersionId();
        dto.restoredFileId = entry.getRestoredFileId();
        dto.restoredVersionNumber = entry.getRestoredVersionNumber();
        dto.integrityStatus = entry.getIntegrityStatus();
        dto.failureReason = entry.getFailureReason();
        dto.verifiedChecksum = entry.getVerifiedChecksum();
        dto.details = entry.getDetails();
        dto.occurredAt = entry.getOccurredAt();
        return dto;
    }

    public Long getId() {
        return id;
    }

    public RecoveryAuditAction getAction() {
        return action;
    }

    public Long getCheckpointId() {
        return checkpointId;
    }

    public Long getFileId() {
        return fileId;
    }

    public Long getFileVersionId() {
        return fileVersionId;
    }

    public Long getRestoredFileId() {
        return restoredFileId;
    }

    public Integer getRestoredVersionNumber() {
        return restoredVersionNumber;
    }

    public IntegrityStatus getIntegrityStatus() {
        return integrityStatus;
    }

    public IntegrityFailureReason getFailureReason() {
        return failureReason;
    }

    public String getVerifiedChecksum() {
        return verifiedChecksum;
    }

    public String getDetails() {
        return details;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }
}
