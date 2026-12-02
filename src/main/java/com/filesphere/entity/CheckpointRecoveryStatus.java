package com.filesphere.entity;

/**
 * Lifecycle state of a persisted recovery checkpoint.
 */
public enum CheckpointRecoveryStatus {
    ACTIVE,
    RESTORED,
    EXPIRED
}
