package com.filesphere.dto;

import com.filesphere.entity.IntegrityFailureReason;
import com.filesphere.entity.IntegrityIncident;
import com.filesphere.entity.IntegrityIncidentStatus;

import java.time.Instant;

public class IntegrityIncidentResponse {

    private Long id;
    private Long fileId;
    private Long fileVersionId;
    private Long checkpointId;
    private String originalName;
    private String operation;
    private IntegrityFailureReason failureReason;
    private String expectedChecksum;
    private String actualChecksum;
    private Long expectedSizeBytes;
    private Long actualSizeBytes;
    private IntegrityIncidentStatus status;
    private int occurrenceCount;
    private String details;
    private Instant firstDetectedAt;
    private Instant lastDetectedAt;
    private Instant resolvedAt;
    private String resolutionNotes;

    public static IntegrityIncidentResponse from(IntegrityIncident incident) {
        IntegrityIncidentResponse dto = new IntegrityIncidentResponse();
        dto.id = incident.getId();
        dto.fileId = incident.getFileId();
        dto.fileVersionId = incident.getFileVersionId();
        dto.checkpointId = incident.getCheckpointId();
        dto.originalName = incident.getOriginalName();
        dto.operation = incident.getOperation();
        dto.failureReason = incident.getFailureReason();
        dto.expectedChecksum = incident.getExpectedChecksum();
        dto.actualChecksum = incident.getActualChecksum();
        dto.expectedSizeBytes = incident.getExpectedSizeBytes();
        dto.actualSizeBytes = incident.getActualSizeBytes();
        dto.status = incident.getStatus();
        dto.occurrenceCount = incident.getOccurrenceCount();
        dto.details = incident.getDetails();
        dto.firstDetectedAt = incident.getFirstDetectedAt();
        dto.lastDetectedAt = incident.getLastDetectedAt();
        dto.resolvedAt = incident.getResolvedAt();
        dto.resolutionNotes = incident.getResolutionNotes();
        return dto;
    }

    public Long getId() {
        return id;
    }

    public Long getFileId() {
        return fileId;
    }

    public Long getFileVersionId() {
        return fileVersionId;
    }

    public Long getCheckpointId() {
        return checkpointId;
    }

    public String getOriginalName() {
        return originalName;
    }

    public String getOperation() {
        return operation;
    }

    public IntegrityFailureReason getFailureReason() {
        return failureReason;
    }

    public String getExpectedChecksum() {
        return expectedChecksum;
    }

    public String getActualChecksum() {
        return actualChecksum;
    }

    public Long getExpectedSizeBytes() {
        return expectedSizeBytes;
    }

    public Long getActualSizeBytes() {
        return actualSizeBytes;
    }

    public IntegrityIncidentStatus getStatus() {
        return status;
    }

    public int getOccurrenceCount() {
        return occurrenceCount;
    }

    public String getDetails() {
        return details;
    }

    public Instant getFirstDetectedAt() {
        return firstDetectedAt;
    }

    public Instant getLastDetectedAt() {
        return lastDetectedAt;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public String getResolutionNotes() {
        return resolutionNotes;
    }
}
