package com.filesphere.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Explicit user confirmation to establish a new SHA-256 baseline on a legacy
 * UNVERIFIED file or checkpoint whose historical checksum is missing or unavailable.
 */
public class BaselineAcceptanceRequest {

    @NotBlank(message = "Confirmation reason is required when accepting a new SHA-256 baseline")
    @Size(max = 500, message = "reason must not exceed 500 characters")
    private String reason;

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }
}
