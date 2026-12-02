package com.filesphere.config;

import com.filesphere.entity.AlertSeverity;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configurable parameters for the deterministic behaviour-based ransomware detection engine.
 * Bound under the {@code app.security.ransomware.*} prefix with sensible defaults.
 */
@ConfigurationProperties(prefix = "app.security.ransomware")
public class RansomwareDetectionProperties {

    private boolean enabled = true;
    private int monitoringWindowSeconds = 300;
    private int deduplicationWindowSeconds = 300;

    private int massDeletionThreshold = 8;
    private int rapidModificationThreshold = 10;
    private int uploadCountThreshold = 20;
    private long uploadAggregateSizeBytes = 512L * 1024 * 1024;
    private int uploadHighVolumeCountThreshold = 35;

    private int massDeletionScore = 55;
    private int rapidModificationScore = 45;
    private int uploadBurstScore = 25;
    private int combinedBonusScore = 20;
    private int alertThreshold = 25;

    private int mediumSeverityThreshold = 25;
    private int highSeverityThreshold = 50;
    private int criticalSeverityThreshold = 75;

    public AlertSeverity resolveSeverity(int score) {
        int clamped = Math.max(0, Math.min(100, score));
        if (clamped >= criticalSeverityThreshold) {
            return AlertSeverity.CRITICAL;
        }
        if (clamped >= highSeverityThreshold) {
            return AlertSeverity.HIGH;
        }
        if (clamped >= mediumSeverityThreshold) {
            return AlertSeverity.MEDIUM;
        }
        return AlertSeverity.LOW;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMonitoringWindowSeconds() {
        return monitoringWindowSeconds;
    }

    public void setMonitoringWindowSeconds(int monitoringWindowSeconds) {
        this.monitoringWindowSeconds = Math.max(1, monitoringWindowSeconds);
    }

    public int getDeduplicationWindowSeconds() {
        return deduplicationWindowSeconds;
    }

    public void setDeduplicationWindowSeconds(int deduplicationWindowSeconds) {
        this.deduplicationWindowSeconds = Math.max(1, deduplicationWindowSeconds);
    }

    public int getMassDeletionThreshold() {
        return massDeletionThreshold;
    }

    public void setMassDeletionThreshold(int massDeletionThreshold) {
        this.massDeletionThreshold = Math.max(1, massDeletionThreshold);
    }

    public int getRapidModificationThreshold() {
        return rapidModificationThreshold;
    }

    public void setRapidModificationThreshold(int rapidModificationThreshold) {
        this.rapidModificationThreshold = Math.max(1, rapidModificationThreshold);
    }

    public int getUploadCountThreshold() {
        return uploadCountThreshold;
    }

    public void setUploadCountThreshold(int uploadCountThreshold) {
        this.uploadCountThreshold = Math.max(1, uploadCountThreshold);
    }

    public long getUploadAggregateSizeBytes() {
        return uploadAggregateSizeBytes;
    }

    public void setUploadAggregateSizeBytes(long uploadAggregateSizeBytes) {
        this.uploadAggregateSizeBytes = Math.max(1L, uploadAggregateSizeBytes);
    }

    public int getUploadHighVolumeCountThreshold() {
        return uploadHighVolumeCountThreshold;
    }

    public void setUploadHighVolumeCountThreshold(int uploadHighVolumeCountThreshold) {
        this.uploadHighVolumeCountThreshold = Math.max(1, uploadHighVolumeCountThreshold);
    }

    public int getMassDeletionScore() {
        return massDeletionScore;
    }

    public void setMassDeletionScore(int massDeletionScore) {
        this.massDeletionScore = Math.max(0, massDeletionScore);
    }

    public int getRapidModificationScore() {
        return rapidModificationScore;
    }

    public void setRapidModificationScore(int rapidModificationScore) {
        this.rapidModificationScore = Math.max(0, rapidModificationScore);
    }

    public int getUploadBurstScore() {
        return uploadBurstScore;
    }

    public void setUploadBurstScore(int uploadBurstScore) {
        this.uploadBurstScore = Math.max(0, uploadBurstScore);
    }

    public int getCombinedBonusScore() {
        return combinedBonusScore;
    }

    public void setCombinedBonusScore(int combinedBonusScore) {
        this.combinedBonusScore = Math.max(0, combinedBonusScore);
    }

    public int getAlertThreshold() {
        return alertThreshold;
    }

    public void setAlertThreshold(int alertThreshold) {
        this.alertThreshold = Math.max(0, Math.min(100, alertThreshold));
    }

    public int getMediumSeverityThreshold() {
        return mediumSeverityThreshold;
    }

    public void setMediumSeverityThreshold(int mediumSeverityThreshold) {
        this.mediumSeverityThreshold = Math.max(0, Math.min(100, mediumSeverityThreshold));
    }

    public int getHighSeverityThreshold() {
        return highSeverityThreshold;
    }

    public void setHighSeverityThreshold(int highSeverityThreshold) {
        this.highSeverityThreshold = Math.max(0, Math.min(100, highSeverityThreshold));
    }

    public int getCriticalSeverityThreshold() {
        return criticalSeverityThreshold;
    }

    public void setCriticalSeverityThreshold(int criticalSeverityThreshold) {
        this.criticalSeverityThreshold = Math.max(0, Math.min(100, criticalSeverityThreshold));
    }
}
