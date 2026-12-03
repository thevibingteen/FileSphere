package com.filesphere.entity;

/**
 * File activity categories tracked by the behaviour-based ransomware detection engine.
 */
public enum SecurityEventCategory {
    FILE_UPLOAD_COMPLETED,
    FILE_DELETED_OR_TRASHED,
    FILE_VERSION_CREATED_OR_MODIFIED
}
