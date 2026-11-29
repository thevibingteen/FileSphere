package com.filesphere.exception;

/**
 * Thrown when an upload or new file version would exceed the owner's
 * configured storage quota (mapped to 413 Payload Too Large).
 */
public class StorageQuotaExceededException extends RuntimeException {
    public StorageQuotaExceededException(String message) {
        super(message);
    }
}
