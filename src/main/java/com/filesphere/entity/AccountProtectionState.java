package com.filesphere.entity;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Persistent account-level automatic protective mode episode.
 * Uses activeSlotKey ("USER_<id>" while ACTIVE, null once RELEASED) so database uniqueness
 * enforces at most one ACTIVE state per user while keeping historical episodes intact.
 */
@Entity
@Table(name = "account_protection_states", indexes = {
        @Index(name = "idx_prot_state_user_status", columnList = "user_id, status"),
        @Index(name = "idx_prot_state_user_updated", columnList = "user_id, last_state_updated_at"),
        @Index(name = "idx_prot_state_active_slot", columnList = "active_slot_key", unique = true)
})
public class AccountProtectionState {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ProtectionStatus status = ProtectionStatus.ACTIVE;

    @Column(name = "active_slot_key", unique = true, length = 80)
    private String activeSlotKey;

    @Column(name = "triggering_alert_id")
    private Long triggeringAlertId;

    @Column(name = "risk_score_at_activation", nullable = false)
    private int riskScoreAtActivation;

    @Column(name = "trigger_summary", nullable = false, length = 1000)
    private String triggerSummary;

    @Column(name = "activated_at", nullable = false)
    private Instant activatedAt;

    @Column(name = "last_state_updated_at", nullable = false)
    private Instant lastStateUpdatedAt;

    @Column(name = "blocked_operations_count", nullable = false)
    private long blockedOperationsCount = 0L;

    @Column(name = "released_at")
    private Instant releasedAt;

    @Column(name = "released_by_user_id")
    private Long releasedByUserId;

    @Column(name = "released_by_email", length = 150)
    private String releasedByEmail;

    @Column(name = "release_reason", length = 500)
    private String releaseReason;

    @Column(name = "released_event_watermark")
    private Long releasedEventWatermark;

    @Version
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public static String activeSlotKeyForUser(Long userId) {
        return "USER_" + userId;
    }

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
        if (lastStateUpdatedAt == null) {
            lastStateUpdatedAt = now;
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public User getUser() {
        return user;
    }

    public void setUser(User user) {
        this.user = user;
    }

    public ProtectionStatus getStatus() {
        return status;
    }

    public void setStatus(ProtectionStatus status) {
        this.status = status;
    }

    public String getActiveSlotKey() {
        return activeSlotKey;
    }

    public void setActiveSlotKey(String activeSlotKey) {
        this.activeSlotKey = activeSlotKey;
    }

    public Long getTriggeringAlertId() {
        return triggeringAlertId;
    }

    public void setTriggeringAlertId(Long triggeringAlertId) {
        this.triggeringAlertId = triggeringAlertId;
    }

    public int getRiskScoreAtActivation() {
        return riskScoreAtActivation;
    }

    public void setRiskScoreAtActivation(int riskScoreAtActivation) {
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

    public Long getReleasedEventWatermark() {
        return releasedEventWatermark;
    }

    public void setReleasedEventWatermark(Long releasedEventWatermark) {
        this.releasedEventWatermark = releasedEventWatermark;
    }

    public Long getVersion() {
        return version;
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
}
