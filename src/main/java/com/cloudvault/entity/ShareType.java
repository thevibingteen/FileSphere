package com.cloudvault.entity;

/**
 * A file can be shared in two different ways:
 * USER -> shared directly with another registered CloudVault user
 *         (they see it under "Shared with me" after logging in).
 * LINK -> shared via a time-limited public link (backed by an S3
 *         presigned URL) that anyone with the link can use until it expires.
 */
public enum ShareType {
    USER,
    LINK
}
