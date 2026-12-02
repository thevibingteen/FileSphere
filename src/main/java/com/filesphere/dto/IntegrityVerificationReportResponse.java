package com.filesphere.dto;

import com.filesphere.entity.IntegrityFailureReason;
import com.filesphere.entity.IntegrityStatus;

import java.time.Instant;

/**
 * Detailed outcome of a streaming SHA-256 verification check on a checkpoint,
 * file version, or active file.
 */
public record IntegrityVerificationReportResponse(
        Long checkpointId,
        Long fileId,
        Long fileVersionId,
        String originalName,
        boolean verified,
        IntegrityStatus integrityStatus,
        IntegrityFailureReason failureReason,
        String algorithm,
        String expectedChecksum,
        String computedChecksum,
        Long expectedSizeBytes,
        Long actualSizeBytes,
        boolean storageObjectExists,
        String nativeS3ChecksumSha256,
        String nativeS3ChecksumType,
        String s3ETag,
        boolean baselineRequired,
        Long incidentId,
        Instant verifiedAt,
        String message
) {
}
