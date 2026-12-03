package com.filesphere.exception;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;

/**
 * A consistent JSON shape for every error our API returns.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ApiError {

    private LocalDateTime timestamp;
    private int status;
    private String message;
    private String path;
    private String errorCode;
    private String restrictedOperation;
    private Long triggeringAlertId;
    private Integer riskScoreAtActivation;
    private String failureReason;
    private Long fileId;
    private Long checkpointId;
    private String expectedChecksum;
    private String actualChecksum;

    public ApiError(LocalDateTime timestamp, int status, String message, String path) {
        this.timestamp = timestamp;
        this.status = status;
        this.message = message;
        this.path = path;
    }

    public ApiError(LocalDateTime timestamp,
                    int status,
                    String message,
                    String path,
                    String errorCode,
                    String restrictedOperation,
                    Long triggeringAlertId,
                    Integer riskScoreAtActivation) {
        this(timestamp, status, message, path);
        this.errorCode = errorCode;
        this.restrictedOperation = restrictedOperation;
        this.triggeringAlertId = triggeringAlertId;
        this.riskScoreAtActivation = riskScoreAtActivation;
    }

    public ApiError withIntegrityContext(String failureReason,
                                         Long fileId,
                                         Long checkpointId,
                                         String expectedChecksum,
                                         String actualChecksum) {
        this.failureReason = failureReason;
        this.fileId = fileId;
        this.checkpointId = checkpointId;
        this.expectedChecksum = expectedChecksum;
        this.actualChecksum = actualChecksum;
        return this;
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

    public String getErrorCode() {
        return errorCode;
    }

    public String getRestrictedOperation() {
        return restrictedOperation;
    }

    public Long getTriggeringAlertId() {
        return triggeringAlertId;
    }

    public Integer getRiskScoreAtActivation() {
        return riskScoreAtActivation;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Long getFileId() {
        return fileId;
    }

    public Long getCheckpointId() {
        return checkpointId;
    }

    public String getExpectedChecksum() {
        return expectedChecksum;
    }

    public String getActualChecksum() {
        return actualChecksum;
    }
}
