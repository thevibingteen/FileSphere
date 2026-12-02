package com.filesphere.entity;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Immutable telemetry record representing one committed user file operation
 * evaluated by the behaviour-based ransomware detection engine.
 */
@Entity
@Table(name = "security_behavior_events", indexes = {
        @Index(name = "idx_sec_evt_key", columnList = "event_key", unique = true),
        @Index(name = "idx_sec_evt_actor_time", columnList = "actor_user_id, occurred_at"),
        @Index(name = "idx_sec_evt_actor_cat_time", columnList = "actor_user_id, category, occurred_at")
})
public class SecurityBehaviorEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_key", nullable = false, unique = true, length = 180)
    private String eventKey;

    @Column(name = "actor_user_id", nullable = false)
    private Long actorUserId;

    @Column(name = "file_owner_user_id", nullable = false)
    private Long fileOwnerUserId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 48)
    private SecurityEventCategory category;

    @Column(name = "resource_id", nullable = false)
    private Long resourceId;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    public Long getId() {
        return id;
    }

    public String getEventKey() {
        return eventKey;
    }

    public void setEventKey(String eventKey) {
        this.eventKey = eventKey;
    }

    public Long getActorUserId() {
        return actorUserId;
    }

    public void setActorUserId(Long actorUserId) {
        this.actorUserId = actorUserId;
    }

    public Long getFileOwnerUserId() {
        return fileOwnerUserId;
    }

    public void setFileOwnerUserId(Long fileOwnerUserId) {
        this.fileOwnerUserId = fileOwnerUserId;
    }

    public SecurityEventCategory getCategory() {
        return category;
    }

    public void setCategory(SecurityEventCategory category) {
        this.category = category;
    }

    public Long getResourceId() {
        return resourceId;
    }

    public void setResourceId(Long resourceId) {
        this.resourceId = resourceId;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(long sizeBytes) {
        this.sizeBytes = sizeBytes;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }

    public void setOccurredAt(Instant occurredAt) {
        this.occurredAt = occurredAt;
    }
}
