package com.filesphere.dto;

import com.filesphere.entity.AlertSeverity;
import com.filesphere.entity.AlertStatus;
import com.filesphere.entity.SecurityAlert;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/**
 * Sanitized API representation of a persistent ransomware security alert.
 * Never exposes internal storage keys, passwords, or raw file contents.
 */
public class SecurityAlertResponse {

    private Long id;
    private Instant detectedAt;
    private Instant lastDetectedAt;
    private int monitoringWindowSeconds;
    private Instant windowStartAt;
    private Instant windowEndAt;
    private List<String> detectionCategories;
    private String primaryCategory;
    private int riskScore;
    private AlertSeverity severity;
    private int suspiciousOperationCount;
    private int deletedFilesCount;
    private int modifiedFilesCount;
    private int uploadedFilesCount;
    private long uploadedTotalBytes;
    private String explanation;
    private int occurrenceCount;
    private AlertStatus status;
    private String deduplicationKey;
    private Instant acknowledgedAt;
    private Instant resolvedAt;
    private Instant updatedAt;

    public static SecurityAlertResponse from(SecurityAlert alert) {
        SecurityAlertResponse dto = new SecurityAlertResponse();
        dto.id = alert.getId();
        dto.detectedAt = alert.getDetectedAt();
        dto.lastDetectedAt = alert.getLastDetectedAt();
        dto.monitoringWindowSeconds = alert.getMonitoringWindowSeconds();
        dto.windowStartAt = alert.getWindowStartAt();
        dto.windowEndAt = alert.getWindowEndAt();
        dto.detectionCategories = parseCategories(alert.getDetectionCategories());
        dto.primaryCategory = dto.detectionCategories.isEmpty() ? null : dto.detectionCategories.get(0);
        dto.riskScore = alert.getRiskScore();
        dto.severity = alert.getSeverity();
        dto.suspiciousOperationCount = alert.getSuspiciousOperationCount();
        dto.deletedFilesCount = alert.getDeletedFilesCount();
        dto.modifiedFilesCount = alert.getModifiedFilesCount();
        dto.uploadedFilesCount = alert.getUploadedFilesCount();
        dto.uploadedTotalBytes = alert.getUploadedTotalBytes();
        dto.explanation = alert.getExplanation();
        dto.occurrenceCount = alert.getOccurrenceCount();
        dto.status = alert.getStatus();
        dto.deduplicationKey = alert.getDeduplicationKey();
        dto.acknowledgedAt = alert.getAcknowledgedAt();
        dto.resolvedAt = alert.getResolvedAt();
        dto.updatedAt = alert.getUpdatedAt();
        return dto;
    }

    private static List<String> parseCategories(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    public Long getId() {
        return id;
    }

    public Instant getDetectedAt() {
        return detectedAt;
    }

    public Instant getLastDetectedAt() {
        return lastDetectedAt;
    }

    public int getMonitoringWindowSeconds() {
        return monitoringWindowSeconds;
    }

    public Instant getWindowStartAt() {
        return windowStartAt;
    }

    public Instant getWindowEndAt() {
        return windowEndAt;
    }

    public List<String> getDetectionCategories() {
        return detectionCategories;
    }

    public String getPrimaryCategory() {
        return primaryCategory;
    }

    public int getRiskScore() {
        return riskScore;
    }

    public AlertSeverity getSeverity() {
        return severity;
    }

    public int getSuspiciousOperationCount() {
        return suspiciousOperationCount;
    }

    public int getDeletedFilesCount() {
        return deletedFilesCount;
    }

    public int getModifiedFilesCount() {
        return modifiedFilesCount;
    }

    public int getUploadedFilesCount() {
        return uploadedFilesCount;
    }

    public long getUploadedTotalBytes() {
        return uploadedTotalBytes;
    }

    public String getExplanation() {
        return explanation;
    }

    public int getOccurrenceCount() {
        return occurrenceCount;
    }

    public AlertStatus getStatus() {
        return status;
    }

    public String getDeduplicationKey() {
        return deduplicationKey;
    }

    public Instant getAcknowledgedAt() {
        return acknowledgedAt;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
