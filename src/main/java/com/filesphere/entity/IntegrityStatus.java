package com.filesphere.entity;

/**
 * Cryptographic integrity posture of a stored file, file version, or recovery checkpoint.
 */
public enum IntegrityStatus {
    UNVERIFIED,
    VERIFIED,
    CORRUPTED
}
