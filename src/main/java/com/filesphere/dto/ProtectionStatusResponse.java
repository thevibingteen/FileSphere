package com.filesphere.dto;

import com.filesphere.entity.AlertStatus;
import com.filesphere.entity.ProtectionStatus;

import java.time.Instant;
import java.util.List;

public class ProtectionStatusResponse {

    private Long accountId;
    private ProtectionStatus status;
    private boolean active;
    private int activationRiskThreshold;
    private boolean notificationsEnabled;
    private Long triggeringAlertId;
    private AlertStatus triggeringAlertStatus;
    private Integer riskScoreAtActivation;
    private String triggerSummary;
    private Instant activatedAt;
    private Instant lastStateUpdatedAt;
    private long blockedOperationsCount;
    private Instant releasedAt;
    private Long releasedByUserId;
    private String releasedByEmail;
    private String releaseReason;
    private List<String> restrictedOperations;
    private List<String> permittedOperations;
    private boolean requireAlertReviewBeforeRelease;
    private boolean alertReviewedForRelease;
    private boolean canRelease;
    private String releaseBlockedReason;

    public Long getAccountId() {
        return accountId;
    }

    public void setAccountId(Long accountId) {
        this.accountId = accountId;
    }

    public ProtectionStatus getStatus() {
        return status;
    }

    public void setStatus(ProtectionStatus status) {
        this.status = status;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public int getActivationRiskThreshold() {
        return activationRiskThreshold;
    }

    public void setActivationRiskThreshold(int activationRiskThreshold) {
        this.activationRiskThreshold = activationRiskThreshold;
    }

    public boolean isNotificationsEnabled() {
        return notificationsEnabled;
    }

    public void setNotificationsEnabled(boolean notificationsEnabled) {
        this.notificationsEnabled = notificationsEnabled;
    }

    public Long getTriggeringAlertId() {
        return triggeringAlertId;
    }

    public void setTriggeringAlertId(Long triggeringAlertId) {
        this.triggeringAlertId = triggeringAlertId;
    }

    public AlertStatus getTriggeringAlertStatus() {
        return triggeringAlertStatus;
    }

    public void setTriggeringAlertStatus(AlertStatus triggeringAlertStatus) {
        this.triggeringAlertStatus = triggeringAlertStatus;
    }

    public Integer getRiskScoreAtActivation() {
        return riskScoreAtActivation;
    }

    public void setRiskScoreAtActivation(Integer riskScoreAtActivation) {
        this.riskScoreAtActivation = riskScoreAtActivation;
    }

    public String getTriggerSummary() {
        return triggerSummary;
    }

    public void setTriggerSummary(String triggerSummary) {
        this.triggerSummary = triggerSummary;
    }

    public Instant getActivatedAt() {
        return activatedAt;
    }

    public void setActivatedAt(Instant activatedAt) {
        this.activatedAt = activatedAt;
    }

    public Instant getLastStateUpdatedAt() {
        return lastStateUpdatedAt;
    }

    public void setLastStateUpdatedAt(Instant lastStateUpdatedAt) {
        this.lastStateUpdatedAt = lastStateUpdatedAt;
    }

    public long getBlockedOperationsCount() {
        return blockedOperationsCount;
    }

    public void setBlockedOperationsCount(long blockedOperationsCount) {
        this.blockedOperationsCount = blockedOperationsCount;
    }

    public Instant getReleasedAt() {
        return releasedAt;
    }

    public void setReleasedAt(Instant releasedAt) {
        this.releasedAt = releasedAt;
    }

    public Long getReleasedByUserId() {
        return releasedByUserId;
    }

    public void setReleasedByUserId(Long releasedByUserId) {
        this.releasedByUserId = releasedByUserId;
    }

    public String getReleasedByEmail() {
        return releasedByEmail;
    }

    public void setReleasedByEmail(String releasedByEmail) {
        this.releasedByEmail = releasedByEmail;
    }

    public String getReleaseReason() {
        return releaseReason;
    }

    public void setReleaseReason(String releaseReason) {
        this.releaseReason = releaseReason;
    }

    public List<String> getRestrictedOperations() {
        return restrictedOperations;
    }

    public void setRestrictedOperations(List<String> restrictedOperations) {
        this.restrictedOperations = restrictedOperations;
    }

    public List<String> getPermittedOperations() {
        return permittedOperations;
    }

    public void setPermittedOperations(List<String> permittedOperations) {
        this.permittedOperations = permittedOperations;
    }

    public boolean isRequireAlertReviewBeforeRelease() {
        return requireAlertReviewBeforeRelease;
    }

    public void setRequireAlertReviewBeforeRelease(boolean requireAlertReviewBeforeRelease) {
        this.requireAlertReviewBeforeRelease = requireAlertReviewBeforeRelease;
    }

    public boolean isAlertReviewedForRelease() {
        return alertReviewedForRelease;
    }

    public void setAlertReviewedForRelease(boolean alertReviewedForRelease) {
        this.alertReviewedForRelease = alertReviewedForRelease;
    }

    public boolean isCanRelease() {
        return canRelease;
    }

    public void setCanRelease(boolean canRelease) {
        this.canRelease = canRelease;
    }

    public String getReleaseBlockedReason() {
        return releaseBlockedReason;
    }

    public void setReleaseBlockedReason(String releaseBlockedReason) {
        this.releaseBlockedReason = releaseBlockedReason;
    }
}
