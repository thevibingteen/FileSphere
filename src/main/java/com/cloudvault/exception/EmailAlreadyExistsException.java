package com.cloudvault.exception;

/**
 * Thrown when someone tries to register with an email that's already taken.
 * Caught by GlobalExceptionHandler and turned into a 409 Conflict response.
 */
public class EmailAlreadyExistsException extends RuntimeException {
    public EmailAlreadyExistsException(String message) {
        super(message);
    }
}
