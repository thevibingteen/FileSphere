package com.filesphere.dto;

import java.time.Instant;

/**
 * Aggregate verification and recovery posture metrics shown in the Recovery Center
 * and surfaced inside the Security Center banner.
 */
public record RecoverySummaryResponse(
        boolean enabled,
        int trustedCheckpointMaxRiskScore,
        boolean retainCheckpointsOnPermanentDelete,
        long totalCheckpoints,
        long verifiedCheckpoints,
        long unverifiedCheckpoints,
        long corruptedCheckpoints,
        long restoredCheckpoints,
        long recoverableDeletedCheckpoints,
        long openIntegrityIncidents,
        long resolvedIntegrityIncidents,
        Instant evaluatedAt
) {
}
