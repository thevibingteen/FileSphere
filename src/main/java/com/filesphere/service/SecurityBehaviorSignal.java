package com.filesphere.service;

import com.filesphere.entity.SecurityEventCategory;

/**
 * Domain event published inside file/version/multipart service transactions
 * and processed by the ransomware detection engine only after commit.
 */
public record SecurityBehaviorSignal(
        String eventKey,
        Long actorUserId,
        Long fileOwnerUserId,
        SecurityEventCategory category,
        Long resourceId,
        long sizeBytes,
        boolean backgroundJob
) {
}
