package com.filesphere.exception;

/**
 * Thrown when an object storage conditional read fails because the underlying
 * object changed (for example AWS S3 HTTP 412 Precondition Failed, version
 * mismatch, ETag mismatch, or local encrypted object identity change) between
 * integrity verification and delivery.
 */
public class StoragePreconditionFailedException extends StorageException {
    public StoragePreconditionFailedException(String message) {
        super(message);
    }

    public StoragePreconditionFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
