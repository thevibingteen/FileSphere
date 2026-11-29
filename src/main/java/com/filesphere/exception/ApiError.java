package com.filesphere.exception;

import java.time.LocalDateTime;

/**
 * A consistent JSON shape for every error our API returns, e.g.:
 * {
 *   "timestamp": "2026-09-25T10:30:00",
 *   "status": 409,
 *   "message": "An account with this email already exists.",
 *   "path": "/api/auth/register"
 * }
 * A consistent shape makes the frontend's error handling much simpler.
 */
public class ApiError {

    private LocalDateTime timestamp;
    private int status;
    private String message;
    private String path;

    public ApiError(LocalDateTime timestamp, int status, String message, String path) {
        this.timestamp = timestamp;
        this.status = status;
        this.message = message;
        this.path = path;
    }

    public LocalDateTime getTimestamp() {
        return timestamp;
    }

    public int getStatus() {
        return status;
    }

    public String getMessage() {
        return message;
    }

    public String getPath() {
        return path;
    }
}
