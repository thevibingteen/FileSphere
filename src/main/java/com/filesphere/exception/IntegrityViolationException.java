package com.filesphere.exception;

import com.filesphere.entity.IntegrityFailureReason;
import org.springframework.http.HttpStatus;

/**
 * Raised when SHA-256 verification fails or an operation targets a corrupted,
 * unverified, or missing storage object under fail-closed integrity enforcement.
 */
public class IntegrityViolationException extends RuntimeException {

    private final HttpStatus httpStatus;
    private final String errorCode;
    private final IntegrityFailureReason failureReason;
    private final Long fileId;
    private final Long checkpointId;
    private final String expectedChecksum;
    private final String actualChecksum;

    public IntegrityViolationException(HttpStatus httpStatus,
                                       String errorCode,
                                       IntegrityFailureReason failureReason,
                                       String message,
                                       Long fileId,
                                       Long checkpointId,
                                       String expectedChecksum,
                                       String actualChecksum) {
        super(message);
        this.httpStatus = httpStatus != null ? httpStatus : HttpStatus.CONFLICT;
        this.errorCode = errorCode != null ? errorCode : "INTEGRITY_VERIFICATION_FAILED";
        this.failureReason = failureReason != null ? failureReason : IntegrityFailureReason.CHECKSUM_MISMATCH;
        this.fileId = fileId;
        this.checkpointId = checkpointId;
        this.expectedChecksum = expectedChecksum;
        this.actualChecksum = actualChecksum;
    }

    public static IntegrityViolationException corrupted(String message,
                                                        IntegrityFailureReason reason,
                                                        Long fileId,
                                                        Long checkpointId,
                                                        String expectedChecksum,
                                                        String actualChecksum) {
        return new IntegrityViolationException(
                HttpStatus.CONFLICT,
                "FILE_INTEGRITY_CORRUPTED",
                reason,
                message,
                fileId,
                checkpointId,
                expectedChecksum,
                actualChecksum);
    }

    public static IntegrityViolationException unverifiedBaseline(String message, Long fileId, Long checkpointId) {
        return new IntegrityViolationException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "LEGACY_BASELINE_UNAVAILABLE",
                IntegrityFailureReason.LEGACY_CHECKSUM_UNAVAILABLE,
                message,
                fileId,
                checkpointId,
                null,
                null);
    }

    public static IntegrityViolationException missingObject(String message, Long fileId, Long checkpointId) {
        return new IntegrityViolationException(
                HttpStatus.CONFLICT,
                "MISSING_STORAGE_OBJECT",
                IntegrityFailureReason.MISSING_OBJECT,
                message,
                fileId,
                checkpointId,
                null,
                null);
    }

    public HttpStatus getHttpStatus() {
        return httpStatus;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public IntegrityFailureReason getFailureReason() {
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
