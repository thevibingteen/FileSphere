package com.cloudvault.exception;

/** Thrown when a requested File/Folder/User/Share doesn't exist (404). */
public class ResourceNotFoundException extends RuntimeException {
    public ResourceNotFoundException(String message) {
        super(message);
    }
}
