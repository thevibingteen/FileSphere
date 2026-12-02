package com.filesphere.entity;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Persistent audit trail for automatic protective mode lifecycle transitions
 * and blocked operation attempts.
 */
@Entity
@Table(name = "protection_audit_logs", indexes = {
        @Index(name = "idx_prot_audit_account_occurred", columnList = "account_id, occurred_at"),
        @Index(name = "idx_prot_audit_event_type", columnList = "event_type, occurred_at")
})
public class ProtectionAuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "account_id", nullable = false)
    private Long accountId;

    @Column(name = "actor_id", nullable = false)
    private Long actorId;

    @Column(name = "actor_email", length = 150)
    private String actorEmail;

    @Column(name = "protection_state_id")
    private Long protectionStateId;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_type", nullable = false, length = 40)
    private ProtectionAuditEventType eventType;

    @Enumerated(EnumType.STRING)
    @Column(name = "restricted_operation", length = 48)
    private ProtectedOperation restrictedOperation;

    @Column(name = "target_resource_id")
    private Long targetResourceId;

    @Column(name = "related_alert_id")
    private Long relatedAlertId;

    @Column(name = "risk_score")
    private Integer riskScore;

    @Column(name = "release_reason", length = 500)
    private String releaseReason;

    @Column(nullable = false, length = 1000)
    private String details;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (occurredAt == null) {
            occurredAt = now;
        }
        if (createdAt == null) {
            createdAt = now;
        }
    }

    public Long getId() {
        return id;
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

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
