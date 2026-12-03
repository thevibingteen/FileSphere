package com.filesphere.exception;

/** Thrown when someone opens a public share link that has expired or been revoked (410 Gone). */
public class ShareLinkExpiredException extends RuntimeException {
    public ShareLinkExpiredException(String message) {
        super(message);
    }
}
