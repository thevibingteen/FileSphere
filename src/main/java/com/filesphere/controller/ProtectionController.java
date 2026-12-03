package com.filesphere.controller;

import com.filesphere.dto.ProtectionAuditPageResponse;
import com.filesphere.dto.ProtectionReleaseRequest;
import com.filesphere.dto.ProtectionStatusResponse;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.ProtectiveModeService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * Authenticated endpoints exposing Automatic Protective Mode status,
 * auditable protection event history, and explicit manual release controls.
 */
@RestController
@RequestMapping("/api/security/protection")
@Validated
public class ProtectionController {

    private final ProtectiveModeService protectiveModeService;

    public ProtectionController(ProtectiveModeService protectiveModeService) {
        this.protectiveModeService = protectiveModeService;
    }

    @GetMapping("/status")
    public ResponseEntity<ProtectionStatusResponse> getProtectionStatus(
            @RequestParam(required = false) Long accountId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(protectiveModeService.getProtectionStatus(principal, accountId));
    }

    @GetMapping("/history")
    public ResponseEntity<ProtectionAuditPageResponse> getProtectionHistory(
            @RequestParam(required = false) Long accountId,
            @RequestParam(defaultValue = "0") @Min(value = 0, message = "page must be >= 0") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size must be between 1 and 100") @Max(value = 100, message = "size must be between 1 and 100") int size,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(protectiveModeService.listAuditHistory(principal, accountId, page, size));
    }

    @PostMapping("/release")
    public ResponseEntity<ProtectionStatusResponse> releaseProtection(
            @Valid @RequestBody ProtectionReleaseRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(protectiveModeService.releaseProtection(principal, request));
    }
}
