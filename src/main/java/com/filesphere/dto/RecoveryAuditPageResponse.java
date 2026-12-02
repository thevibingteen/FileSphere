package com.filesphere.dto;

import java.util.List;

public record RecoveryAuditPageResponse(
        List<RecoveryAuditResponse> content,
        int page,
        int size,
        long totalElements,
        int totalPages,
        boolean hasNext,
        boolean hasPrevious
) {
}
