package com.filesphere.exception;

import com.filesphere.entity.ProtectedOperation;

/**
 * Thrown when an authenticated user attempts a restricted destructive or
 * high-risk operation while account-level automatic protective mode is active.
 * Mapped to HTTP 423 Locked with structured error details.
 */
public class ProtectiveModeActiveException extends RuntimeException {

    private final ProtectedOperation restrictedOperation;
    private final Long triggeringAlertId;
    private final Integer riskScoreAtActivation;

    public ProtectiveModeActiveException(
            String message,
            ProtectedOperation restrictedOperation,
            Long triggeringAlertId,
            Integer riskScoreAtActivation) {
        super(message);
        this.restrictedOperation = restrictedOperation;
        this.triggeringAlertId = triggeringAlertId;
        this.riskScoreAtActivation = riskScoreAtActivation;
    }

    public ProtectiveModeActiveException(String message, ProtectedOperation restrictedOperation) {
        this(message, restrictedOperation, null, null);
    }

    public ProtectedOperation getRestrictedOperation() {
        return restrictedOperation;
    }

    public Long getTriggeringAlertId() {
        return triggeringAlertId;
    }

    public Integer getRiskScoreAtActivation() {
        return riskScoreAtActivation;
    }
}
