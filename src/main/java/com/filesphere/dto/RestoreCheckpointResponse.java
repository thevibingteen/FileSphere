package com.filesphere.dto;

import com.filesphere.entity.IntegrityStatus;

import java.time.Instant;

/**
 * Response returned when a verified recovery checkpoint has been streamed, verified
 * against its expected SHA-256 checksum, and restored cleanly into a non-destructive
 * file record / new version.
 */
public record RestoreCheckpointResponse(
        Long checkpointId,
        Long restoredFileId,
        String restoredFilename,
        int restoredVersionNumber,
        String verifiedChecksum,
        Long sizeBytes,
        IntegrityStatus integrityStatus,
        boolean createdNewFileRecord,
        boolean originalFolderUnavailable,
        boolean protectiveModeRemainedActive,
        Instant restoredAt,
        String message
) {
}
