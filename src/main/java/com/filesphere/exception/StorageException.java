package com.filesphere.exception;

/**
 * Thrown when a storage-layer operation (an S3 call or local encrypted store) fails for reasons
 * outside the user's control -- network issues, a transient AWS error,
 * a multipart upload that had to be aborted, etc. Mapped to 502 Bad
 * Gateway: it tells the client "the problem was on our end talking to
 * the storage service", as opposed to a 400 (their request was bad) or
 * a 500 (an unexpected bug in our own code).
 */
public class StorageException extends RuntimeException {
    public StorageException(String message) {
        super(message);
    }

    public StorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
