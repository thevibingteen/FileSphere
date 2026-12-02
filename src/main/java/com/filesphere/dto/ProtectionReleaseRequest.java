package com.filesphere.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public class ProtectionReleaseRequest {

    private Long targetAccountId;

    @NotNull(message = "Explicit confirmation is required to release protective mode")
    private Boolean confirmed;

    @NotBlank(message = "A release reason is required")
    @Size(min = 10, max = 500, message = "Release reason must be between 10 and 500 characters")
    private String reason;

    public Long getTargetAccountId() {
        return targetAccountId;
    }

    public void setTargetAccountId(Long targetAccountId) {
        this.targetAccountId = targetAccountId;
    }

    public Boolean getConfirmed() {
        return confirmed;
    }

    public void setConfirmed(Boolean confirmed) {
        this.confirmed = confirmed;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }
}
