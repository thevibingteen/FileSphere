package com.filesphere.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configurable automatic protective mode thresholds, restricted operations,
 * review/release policy, and audit/notification toggles.
 */
@ConfigurationProperties(prefix = "app.security.protection")
public class ProtectionProperties {

    private boolean enabled = true;
    private int activationRiskThreshold = 50;

    private boolean restrictTrash = true;
    private boolean restrictPermanentDelete = true;
    private boolean restrictFolderDelete = true;
    private boolean restrictBulkFolderDelete = true;
    private boolean restrictNewVersion = true;
    private boolean restrictNewFileUpload = false;

    private boolean requireAlertReviewBeforeRelease = true;
    private boolean allowSelfRelease = true;
    private boolean allowAdminRelease = true;
    private boolean auditEnabled = true;
    private boolean notificationsEnabled = true;

    public boolean isOperationRestricted(com.filesphere.entity.ProtectedOperation op) {
        if (!enabled || op == null) {
            return false;
        }
        return switch (op) {
            case MOVE_TO_TRASH -> restrictTrash;
            case PERMANENT_DELETE -> restrictPermanentDelete;
            case DELETE_FOLDER -> restrictFolderDelete;
            case BULK_DESTRUCTIVE_FOLDER_OP -> restrictBulkFolderDelete;
            case UPLOAD_NEW_VERSION -> restrictNewVersion;
            case NEW_FILE_UPLOAD -> restrictNewFileUpload;
        };
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getActivationRiskThreshold() {
        return activationRiskThreshold;
    }

    public void setActivationRiskThreshold(int activationRiskThreshold) {
        this.activationRiskThreshold = Math.max(1, Math.min(100, activationRiskThreshold));
    }

    public boolean isRestrictTrash() {
        return restrictTrash;
    }

    public void setRestrictTrash(boolean restrictTrash) {
        this.restrictTrash = restrictTrash;
    }

    public boolean isRestrictPermanentDelete() {
        return restrictPermanentDelete;
    }

    public void setRestrictPermanentDelete(boolean restrictPermanentDelete) {
        this.restrictPermanentDelete = restrictPermanentDelete;
    }

    public boolean isRestrictFolderDelete() {
        return restrictFolderDelete;
    }

    public void setRestrictFolderDelete(boolean restrictFolderDelete) {
        this.restrictFolderDelete = restrictFolderDelete;
    }

    public boolean isRestrictBulkFolderDelete() {
        return restrictBulkFolderDelete;
    }

    public void setRestrictBulkFolderDelete(boolean restrictBulkFolderDelete) {
        this.restrictBulkFolderDelete = restrictBulkFolderDelete;
    }

    public boolean isRestrictNewVersion() {
        return restrictNewVersion;
    }

    public void setRestrictNewVersion(boolean restrictNewVersion) {
        this.restrictNewVersion = restrictNewVersion;
    }

    public boolean isRestrictNewFileUpload() {
        return restrictNewFileUpload;
    }

    public void setRestrictNewFileUpload(boolean restrictNewFileUpload) {
        this.restrictNewFileUpload = restrictNewFileUpload;
    }

    public boolean isRequireAlertReviewBeforeRelease() {
        return requireAlertReviewBeforeRelease;
    }

    public void setRequireAlertReviewBeforeRelease(boolean requireAlertReviewBeforeRelease) {
        this.requireAlertReviewBeforeRelease = requireAlertReviewBeforeRelease;
    }

    public boolean isAllowSelfRelease() {
        return allowSelfRelease;
    }

    public void setAllowSelfRelease(boolean allowSelfRelease) {
        this.allowSelfRelease = allowSelfRelease;
    }

    public boolean isAllowAdminRelease() {
        return allowAdminRelease;
    }

    public void setAllowAdminRelease(boolean allowAdminRelease) {
        this.allowAdminRelease = allowAdminRelease;
    }

    public boolean isAuditEnabled() {
        return auditEnabled;
    }

    public void setAuditEnabled(boolean auditEnabled) {
        this.auditEnabled = auditEnabled;
    }

    public boolean isNotificationsEnabled() {
        return notificationsEnabled;
    }

    public void setNotificationsEnabled(boolean notificationsEnabled) {
        this.notificationsEnabled = notificationsEnabled;
    }
}
