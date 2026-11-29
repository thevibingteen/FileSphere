package com.filesphere.controller;

import com.filesphere.dto.DashboardResponse;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.DashboardService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {

    private final DashboardService dashboardService;

    public DashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    // GET /api/dashboard
    // Auth required: Yes. Returns ONLY the caller's own statistics.
    @GetMapping
    public ResponseEntity<DashboardResponse> getDashboard(@AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(dashboardService.getDashboard(principal.getId()));
    }
}
