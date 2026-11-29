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
    FAILED_RETRYABLE,
    ABORTED,
    EXPIRED,
    FAILED
}
