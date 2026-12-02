package com.filesphere.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configurable policies for SHA-256 verification, trusted recovery checkpoint
 * eligibility, checkpoint retention across destructive operations, and fail-closed
 * protection against corrupted objects.
 */
@ConfigurationProperties(prefix = "app.recovery")
public class IntegrityProperties {

    private boolean enabled = true;

    /**
     * Account risk score must be strictly below this threshold (and automatic
     * protective mode must NOT be active) for new uploads/versions to automatically
     * receive a VERIFIED RECOVERY POINT checkpoint.
     */
    private int trustedCheckpointMaxRiskScore = 25;

    /**
     * When true, permanently deleting a file record from Trash preserves backing
     * storage objects referenced by any non-expired recovery checkpoint.
     */
    private boolean retainCheckpointsOnPermanentDelete = true;

    /**
     * Default retention window for recovery checkpoints (days).
     */
    private int defaultRetentionDays = 90;

    /**
     * Newly committed uploads and versions whose bytes match computed SHA-256
     * are marked VERIFIED immediately upon durable persistence.
     */
    private boolean verifyOnUploadCommit = true;

    /**
     * When true, downloads and restores refuse any file or checkpoint marked CORRUPTED.
     */
    private boolean enforceFailClosedOnCorrupted = true;

    /**
     * When true, objects without a confirmed matching AWS S3 FULL_OBJECT SHA-256
     * checksum are verified before HTTP 200 download bytes are served.
     */
    private boolean verifyBeforeDownloadServe = true;

    /**
     * Maximum object size (bytes) eligible for verified temporary-file staging
     * before delivery; larger objects without native FULL_OBJECT SHA-256 use
     * O(1)-memory preflight streaming verification.
     */
    private long downloadStagingMaxBytes = 268435456L;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getTrustedCheckpointMaxRiskScore() {
        return trustedCheckpointMaxRiskScore;
    }

    public void setTrustedCheckpointMaxRiskScore(int trustedCheckpointMaxRiskScore) {
        this.trustedCheckpointMaxRiskScore = Math.max(1, Math.min(100, trustedCheckpointMaxRiskScore));
    }

    public boolean isRetainCheckpointsOnPermanentDelete() {
        return retainCheckpointsOnPermanentDelete;
    }

    public void setRetainCheckpointsOnPermanentDelete(boolean retainCheckpointsOnPermanentDelete) {
        this.retainCheckpointsOnPermanentDelete = retainCheckpointsOnPermanentDelete;
    }

    public int getDefaultRetentionDays() {
        return defaultRetentionDays;
    }

    public void setDefaultRetentionDays(int defaultRetentionDays) {
        this.defaultRetentionDays = Math.max(1, defaultRetentionDays);
    }

    public boolean isVerifyOnUploadCommit() {
        return verifyOnUploadCommit;
    }

    public void setVerifyOnUploadCommit(boolean verifyOnUploadCommit) {
        this.verifyOnUploadCommit = verifyOnUploadCommit;
    }

    public boolean isEnforceFailClosedOnCorrupted() {
        return enforceFailClosedOnCorrupted;
    }

    public void setEnforceFailClosedOnCorrupted(boolean enforceFailClosedOnCorrupted) {
        this.enforceFailClosedOnCorrupted = enforceFailClosedOnCorrupted;
    }

    public boolean isVerifyBeforeDownloadServe() {
        return verifyBeforeDownloadServe;
    }

    public void setVerifyBeforeDownloadServe(boolean verifyBeforeDownloadServe) {
        this.verifyBeforeDownloadServe = verifyBeforeDownloadServe;
    }

    public long getDownloadStagingMaxBytes() {
        return downloadStagingMaxBytes;
    }

    public void setDownloadStagingMaxBytes(long downloadStagingMaxBytes) {
        this.downloadStagingMaxBytes = Math.max(0L, downloadStagingMaxBytes);
    }
}
