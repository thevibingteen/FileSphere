package com.filesphere.dto;

import java.util.List;

/**
 * Paginated container for the authenticated user's security alerts.
 */
public record SecurityAlertPageResponse(
        List<SecurityAlertResponse> content,
        int page,
        int size,
        long totalElements,
        int totalPages,
        boolean hasNext,
        boolean hasPrevious
) {
}
