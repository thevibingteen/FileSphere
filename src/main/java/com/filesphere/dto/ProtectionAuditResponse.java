package com.filesphere.dto;

import com.filesphere.entity.ProtectedOperation;
import com.filesphere.entity.ProtectionAuditEventType;

import java.time.Instant;

public class ProtectionAuditResponse {

    private Long id;
    private Long accountId;
    private Long actorId;
    private String actorEmail;
    private Long protectionStateId;
    private ProtectionAuditEventType eventType;
    private ProtectedOperation restrictedOperation;
    private Long targetResourceId;
    private Long relatedAlertId;
    private Integer riskScore;
    private String releaseReason;
    private String details;
    private Instant occurredAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getAccountId() {
        return accountId;
    }

    public void setAccountId(Long accountId) {
        this.accountId = accountId;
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

    public Long getProtectionStateId() {
        return protectionStateId;
    }

    public void setProtectionStateId(Long protectionStateId) {
        this.protectionStateId = protectionStateId;
    }

    public ProtectionAuditEventType getEventType() {
        return eventType;
    }

    public void setEventType(ProtectionAuditEventType eventType) {
        this.eventType = eventType;
    }

    public ProtectedOperation getRestrictedOperation() {
        return restrictedOperation;
    }

    public void setRestrictedOperation(ProtectedOperation restrictedOperation) {
        this.restrictedOperation = restrictedOperation;
    }

    public Long getTargetResourceId() {
        return targetResourceId;
    }

    public void setTargetResourceId(Long targetResourceId) {
        this.targetResourceId = targetResourceId;
    }

    public Long getRelatedAlertId() {
        return relatedAlertId;
    }

    public void setRelatedAlertId(Long relatedAlertId) {
        this.relatedAlertId = relatedAlertId;
    }

    public Integer getRiskScore() {
        return riskScore;
    }

    public void setRiskScore(Integer riskScore) {
        this.riskScore = riskScore;
    }

    public String getReleaseReason() {
        return releaseReason;
    }

    public void setReleaseReason(String releaseReason) {
        this.releaseReason = releaseReason;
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
