package com.filesphere.entity;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Persistent behaviour-based ransomware security alert scoped to one authenticated actor.
 * Uses deduplication keys and optimistic/pessimistic locking to prevent duplicate
 * alerts during rapid operation bursts and concurrent requests.
 */
@Entity
@Table(name = "security_alerts", indexes = {
        @Index(name = "idx_sec_alert_user_detected", columnList = "user_id, detected_at"),
        @Index(name = "idx_sec_alert_user_status_updated", columnList = "user_id, status, updated_at"),
        @Index(name = "idx_sec_alert_user_last_detected", columnList = "user_id, last_detected_at"),
        @Index(name = "idx_sec_alert_dedup_key", columnList = "deduplication_key", unique = true),
        @Index(name = "idx_sec_alert_active_dedup_key", columnList = "active_deduplication_key", unique = true)
})
public class SecurityAlert {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "detected_at", nullable = false)
    private Instant detectedAt;

    @Column(name = "last_detected_at", nullable = false)
    private Instant lastDetectedAt;

    @Column(name = "monitoring_window_seconds", nullable = false)
    private int monitoringWindowSeconds;

    @Column(name = "window_start_at", nullable = false)
    private Instant windowStartAt;

    @Column(name = "window_end_at", nullable = false)
    private Instant windowEndAt;

    @Column(name = "detection_categories", nullable = false, length = 255)
    private String detectionCategories;

    @Column(name = "risk_score", nullable = false)
    private int riskScore;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private AlertSeverity severity;

    @Column(name = "suspicious_operation_count", nullable = false)
    private int suspiciousOperationCount;

    @Column(name = "deleted_files_count", nullable = false)
    private int deletedFilesCount;

    @Column(name = "modified_files_count", nullable = false)
    private int modifiedFilesCount;

    @Column(name = "uploaded_files_count", nullable = false)
    private int uploadedFilesCount;

    @Column(name = "uploaded_total_bytes", nullable = false)
    private long uploadedTotalBytes;

    @Column(nullable = false, length = 1500)
    private String explanation;

    @Column(name = "occurrence_count", nullable = false)
    private int occurrenceCount = 1;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private AlertStatus status = AlertStatus.OPEN;

    @Column(name = "deduplication_key", nullable = false, unique = true, length = 160)
    private String deduplicationKey;

    @Column(name = "active_deduplication_key", unique = true, length = 120)
    private String activeDeduplicationKey;

    @Column(name = "acknowledged_at")
    private Instant acknowledgedAt;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    @Column(name = "resolved_event_watermark")
    private Long resolvedEventWatermark;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "opt_lock_version")
    private Long optLockVersion = 0L;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public User getUser() {
        return user;
    }

    public void setUser(User user) {
        this.user = user;
    }

    public Instant getDetectedAt() {
        return detectedAt;
    }

    public void setDetectedAt(Instant detectedAt) {
        this.detectedAt = detectedAt;
    }

    public Instant getLastDetectedAt() {
        return lastDetectedAt;
    }

    public void setLastDetectedAt(Instant lastDetectedAt) {
        this.lastDetectedAt = lastDetectedAt;
    }

    public int getMonitoringWindowSeconds() {
        return monitoringWindowSeconds;
    }

    public void setMonitoringWindowSeconds(int monitoringWindowSeconds) {
        this.monitoringWindowSeconds = monitoringWindowSeconds;
    }

    public Instant getWindowStartAt() {
        return windowStartAt;
    }

    public void setWindowStartAt(Instant windowStartAt) {
        this.windowStartAt = windowStartAt;
    }

    public Instant getWindowEndAt() {
        return windowEndAt;
    }

    public void setWindowEndAt(Instant windowEndAt) {
        this.windowEndAt = windowEndAt;
    }

    public String getDetectionCategories() {
        return detectionCategories;
    }

    public void setDetectionCategories(String detectionCategories) {
        this.detectionCategories = detectionCategories;
    }

    public int getRiskScore() {
        return riskScore;
    }

    public void setRiskScore(int riskScore) {
        this.riskScore = riskScore;
    }

    public AlertSeverity getSeverity() {
        return severity;
    }

    public void setSeverity(AlertSeverity severity) {
        this.severity = severity;
    }

    public int getSuspiciousOperationCount() {
        return suspiciousOperationCount;
    }

    public void setSuspiciousOperationCount(int suspiciousOperationCount) {
        this.suspiciousOperationCount = suspiciousOperationCount;
    }

    public int getDeletedFilesCount() {
        return deletedFilesCount;
    }

    public void setDeletedFilesCount(int deletedFilesCount) {
        this.deletedFilesCount = deletedFilesCount;
    }

    public int getModifiedFilesCount() {
        return modifiedFilesCount;
    }

    public void setModifiedFilesCount(int modifiedFilesCount) {
        this.modifiedFilesCount = modifiedFilesCount;
    }

    public int getUploadedFilesCount() {
        return uploadedFilesCount;
    }

    public void setUploadedFilesCount(int uploadedFilesCount) {
        this.uploadedFilesCount = uploadedFilesCount;
    }

    public long getUploadedTotalBytes() {
        return uploadedTotalBytes;
    }

    public void setUploadedTotalBytes(long uploadedTotalBytes) {
        this.uploadedTotalBytes = uploadedTotalBytes;
    }

    public String getExplanation() {
        return explanation;
    }

    public void setExplanation(String explanation) {
        this.explanation = explanation;
    }

    public int getOccurrenceCount() {
        return occurrenceCount;
    }

    public void setOccurrenceCount(int occurrenceCount) {
        this.occurrenceCount = occurrenceCount;
    }

    public AlertStatus getStatus() {
        return status;
    }

    public void setStatus(AlertStatus status) {
        this.status = status;
    }

    public String getDeduplicationKey() {
        return deduplicationKey;
    }

    public void setDeduplicationKey(String deduplicationKey) {
        this.deduplicationKey = deduplicationKey;
    }

    public String getActiveDeduplicationKey() {
        return activeDeduplicationKey;
    }

    public void setActiveDeduplicationKey(String activeDeduplicationKey) {
        this.activeDeduplicationKey = activeDeduplicationKey;
    }

    public Instant getAcknowledgedAt() {
        return acknowledgedAt;
    }

    public void setAcknowledgedAt(Instant acknowledgedAt) {
        this.acknowledgedAt = acknowledgedAt;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(Instant resolvedAt) {
        this.resolvedAt = resolvedAt;
    }

    public Long getResolvedEventWatermark() {
        return resolvedEventWatermark;
    }

    public void setResolvedEventWatermark(Long resolvedEventWatermark) {
        this.resolvedEventWatermark = resolvedEventWatermark;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public Long getOptLockVersion() {
        return optLockVersion;
    }
}
