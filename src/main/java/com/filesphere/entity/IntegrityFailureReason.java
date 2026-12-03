package com.filesphere.entity;

/**
 * Specific failure mode observed during SHA-256 verification or stream completion.
 */
public enum IntegrityFailureReason {
    NONE,
    MISSING_OBJECT,
    CHECKSUM_MISMATCH,
    SIZE_MISMATCH,
    STORAGE_READ_FAILURE,
    INCOMPLETE_STREAM,
    LEGACY_CHECKSUM_UNAVAILABLE
}
