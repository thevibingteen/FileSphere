package com.filesphere.dto;

import com.filesphere.entity.AlertSeverity;

import java.time.Instant;
import java.util.List;

/**
 * Current behavioural ransomware security posture and active alert counts
 * for the authenticated user.
 */
public class SecurityStatusResponse {

    public record WindowMetricsDto(
            int deletedFilesCount,
            int modifiedFilesCount,
            int uploadedFilesCount,
            long uploadedTotalBytes,
            int massDeletionThreshold,
            int rapidModificationThreshold,
            int uploadCountThreshold,
            long uploadAggregateSizeBytes,
            int uploadHighVolumeCountThreshold
    ) {
    }

    private boolean enabled;
    private int riskScore;
    private int windowRiskScore;
    private AlertSeverity riskLevel;
    private int monitoringWindowSeconds;
    private int alertThreshold;
    private long activeAlertsCount;
    private long openAlertsCount;
    private long acknowledgedAlertsCount;
    private long resolvedAlertsCount;
    private List<String> activeCategories;
    private WindowMetricsDto windowMetrics;
    private String summary;
    private Instant evaluatedAt;
    private ProtectionStatusResponse protection;
    private long openIntegrityIncidentsCount;
    private long corruptedCheckpointsCount;
    private long verifiedCheckpointsCount;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getRiskScore() {
        return riskScore;
    }

    public void setRiskScore(int riskScore) {
        this.riskScore = riskScore;
    }

    public int getWindowRiskScore() {
        return windowRiskScore;
    }

    public void setWindowRiskScore(int windowRiskScore) {
        this.windowRiskScore = windowRiskScore;
    }

    public AlertSeverity getRiskLevel() {
        return riskLevel;
    }

    public void setRiskLevel(AlertSeverity riskLevel) {
        this.riskLevel = riskLevel;
    }

    public int getMonitoringWindowSeconds() {
        return monitoringWindowSeconds;
    }

    public void setMonitoringWindowSeconds(int monitoringWindowSeconds) {
        this.monitoringWindowSeconds = monitoringWindowSeconds;
    }

    public int getAlertThreshold() {
        return alertThreshold;
    }

    public void setAlertThreshold(int alertThreshold) {
        this.alertThreshold = alertThreshold;
    }

    public long getActiveAlertsCount() {
        return activeAlertsCount;
    }

    public void setActiveAlertsCount(long activeAlertsCount) {
        this.activeAlertsCount = activeAlertsCount;
    }

    public long getOpenAlertsCount() {
        return openAlertsCount;
    }

    public void setOpenAlertsCount(long openAlertsCount) {
        this.openAlertsCount = openAlertsCount;
    }

    public long getAcknowledgedAlertsCount() {
        return acknowledgedAlertsCount;
    }

    public void setAcknowledgedAlertsCount(long acknowledgedAlertsCount) {
        this.acknowledgedAlertsCount = acknowledgedAlertsCount;
    }

    public long getResolvedAlertsCount() {
        return resolvedAlertsCount;
    }

    public void setResolvedAlertsCount(long resolvedAlertsCount) {
        this.resolvedAlertsCount = resolvedAlertsCount;
    }

    public List<String> getActiveCategories() {
        return activeCategories;
    }

    public void setActiveCategories(List<String> activeCategories) {
        this.activeCategories = activeCategories;
    }

    public WindowMetricsDto getWindowMetrics() {
        return windowMetrics;
    }

    public void setWindowMetrics(WindowMetricsDto windowMetrics) {
        this.windowMetrics = windowMetrics;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public Instant getEvaluatedAt() {
        return evaluatedAt;
    }

    public void setEvaluatedAt(Instant evaluatedAt) {
        this.evaluatedAt = evaluatedAt;
    }

    public ProtectionStatusResponse getProtection() {
        return protection;
    }

    public void setProtection(ProtectionStatusResponse protection) {
        this.protection = protection;
    }

    public long getOpenIntegrityIncidentsCount() {
        return openIntegrityIncidentsCount;
    }

    public void setOpenIntegrityIncidentsCount(long openIntegrityIncidentsCount) {
        this.openIntegrityIncidentsCount = openIntegrityIncidentsCount;
    }

    public long getCorruptedCheckpointsCount() {
        return corruptedCheckpointsCount;
    }

    public void setCorruptedCheckpointsCount(long corruptedCheckpointsCount) {
        this.corruptedCheckpointsCount = corruptedCheckpointsCount;
    }

    public long getVerifiedCheckpointsCount() {
        return verifiedCheckpointsCount;
    }

    public void setVerifiedCheckpointsCount(long verifiedCheckpointsCount) {
        this.verifiedCheckpointsCount = verifiedCheckpointsCount;
    }
}
