package com.filesphere.dto;

import java.util.List;

public record IntegrityIncidentPageResponse(
        List<IntegrityIncidentResponse> content,
        int page,
        int size,
        long totalElements,
        int totalPages,
        boolean hasNext,
        boolean hasPrevious
) {
}
