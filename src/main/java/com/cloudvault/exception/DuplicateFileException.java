package com.cloudvault.exception;

/**
 * Thrown when a user uploads a file whose SHA-256 checksum exactly
 * matches a file they already have. Mapped to 409 Conflict.
 * We deliberately do NOT auto-delete or overwrite the existing file --
 * we just tell the user it already exists.
 */
public class DuplicateFileException extends RuntimeException {
    public DuplicateFileException(String message) {
        super(message);
    }
}
