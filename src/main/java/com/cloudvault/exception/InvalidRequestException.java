package com.cloudvault.exception;

/** Thrown for bad input: disallowed file type, oversized file, invalid request fields (400). */
public class InvalidRequestException extends RuntimeException {
    public InvalidRequestException(String message) {
        super(message);
    }
}
