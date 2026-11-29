package com.filesphere.controller;

import com.filesphere.dto.ActivityResponse;
import com.filesphere.repository.ActivityLogRepository;
import com.filesphere.security.CustomUserDetails;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.stream.Collectors;

@RestController
@Validated
public class ActivityController {

    private final ActivityLogRepository activityLogRepository;

    public ActivityController(ActivityLogRepository activityLogRepository) {
        this.activityLogRepository = activityLogRepository;
    }

    // GET /api/activity?page=0&size=20
    // Auth required: Yes. Returns ONLY the caller's own activity, newest first.
    @GetMapping("/api/activity")
    public ResponseEntity<List<ActivityResponse>> listActivity(
            @RequestParam(defaultValue = "0") @Min(value = 0, message = "page must be >= 0") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size must be between 1 and 100") @Max(value = 100, message = "size must be between 1 and 100") int size,
            @AuthenticationPrincipal CustomUserDetails principal) {

        Page<com.filesphere.entity.ActivityLog> result = activityLogRepository
                .findByUserIdOrderByCreatedAtDesc(principal.getId(), PageRequest.of(page, size));

        List<ActivityResponse> body = result.getContent().stream()
                .map(ActivityResponse::from)
                .collect(Collectors.toList());

        return ResponseEntity.ok(body);
    }
}
