package com.filesphere.entity;

/**
 * Lifecycle states of a persisted multipart upload session.
 */
public enum MultipartUploadStatus {
    INITIATED,
    IN_PROGRESS,
    PAUSED,
    COMPLETING,
    COMPLETED,
    ABORTED,
    EXPIRED,
    FAILED
}
