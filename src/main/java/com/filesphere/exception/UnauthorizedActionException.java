package com.filesphere.exception;

/**
 * Thrown when a logged-in user tries to act on a file/folder/share they
 * don't own and haven't been granted access to (403 Forbidden).
 * This is our main defense against "change the ID in the URL" attacks.
 */
public class UnauthorizedActionException extends RuntimeException {
    public UnauthorizedActionException(String message) {
        super(message);
    }
}
