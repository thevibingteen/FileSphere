package com.filesphere.entity;

/**
 * Auditable actions recorded in the centralized recovery and verification trail.
 */
public enum RecoveryAuditAction {
    CHECKPOINT_CREATED,
    CHECKPOINT_SKIPPED_UNTRUSTED_STATE,
    VERIFICATION_PASSED,
    VERIFICATION_FAILED,
    CORRUPTION_DETECTED,
    INCIDENT_RESOLVED,
    RESTORE_SUCCEEDED,
    RESTORE_ABORTED_INTEGRITY,
    BASELINE_ACCEPTED,
    CHECKPOINT_PURGED
}
