package com.filesphere.entity;

/** Lifecycle states for a multipart upload session. */
public enum MultipartUploadStatus {
    INITIATED,
    IN_PROGRESS,
    COMPLETING,
    COMPLETED,
    ABORTED,
    EXPIRED,
    FAILED
}
