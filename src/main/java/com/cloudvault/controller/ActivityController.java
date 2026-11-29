package com.cloudvault.controller;

import com.cloudvault.dto.ActivityResponse;
import com.cloudvault.repository.ActivityLogRepository;
import com.cloudvault.security.CustomUserDetails;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.stream.Collectors;

@RestController
public class ActivityController {

    private final ActivityLogRepository activityLogRepository;

    public ActivityController(ActivityLogRepository activityLogRepository) {
        this.activityLogRepository = activityLogRepository;
    }

    // GET /api/activity?page=0&size=20
    // Auth required: Yes. Returns ONLY the caller's own activity, newest first.
    @GetMapping("/api/activity")
    public ResponseEntity<List<ActivityResponse>> listActivity(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @AuthenticationPrincipal CustomUserDetails principal) {

        // Cap page size so a client can't request an unreasonably large page.
        int safeSize = Math.min(size, 100);

        Page<com.cloudvault.entity.ActivityLog> result = activityLogRepository
                .findByUserIdOrderByCreatedAtDesc(principal.getId(), PageRequest.of(page, safeSize));

        List<ActivityResponse> body = result.getContent().stream()
                .map(ActivityResponse::from)
                .collect(Collectors.toList());

        return ResponseEntity.ok(body);
    }
}
