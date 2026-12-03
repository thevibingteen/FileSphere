package com.filesphere.controller;

import com.filesphere.dto.SecurityAlertPageResponse;
import com.filesphere.dto.SecurityAlertResponse;
import com.filesphere.dto.SecurityStatusResponse;
import com.filesphere.entity.AlertStatus;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.RansomwareDetectionService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * Authenticated endpoints exposing the caller's ransomware security posture,
 * persisted security alerts, and alert acknowledge/resolve workflow.
 */
@RestController
@RequestMapping("/api/security")
@Validated
public class SecurityAlertController {

    private final RansomwareDetectionService detectionService;

    public SecurityAlertController(RansomwareDetectionService detectionService) {
        this.detectionService = detectionService;
    }

    @GetMapping("/status")
    public ResponseEntity<SecurityStatusResponse> getSecurityStatus(
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(detectionService.getSecurityStatus(principal.getId()));
    }

    @GetMapping("/alerts")
    public ResponseEntity<SecurityAlertPageResponse> listAlerts(
            @RequestParam(defaultValue = "0") @Min(value = 0, message = "page must be >= 0") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size must be between 1 and 100") @Max(value = 100, message = "size must be between 1 and 100") int size,
            @RequestParam(required = false) AlertStatus status,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(detectionService.listAlerts(principal.getId(), page, size, status));
    }

    @GetMapping("/alerts/{id}")
    public ResponseEntity<SecurityAlertResponse> getAlert(
            @PathVariable Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(detectionService.getAlert(id, principal.getId()));
    }

    @PostMapping("/alerts/{id}/acknowledge")
    public ResponseEntity<SecurityAlertResponse> acknowledgeAlert(
            @PathVariable Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(detectionService.acknowledgeAlert(id, principal.getId()));
    }

    @PostMapping("/alerts/{id}/resolve")
    public ResponseEntity<SecurityAlertResponse> resolveAlert(
            @PathVariable Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(detectionService.resolveAlert(id, principal.getId()));
    }
}
