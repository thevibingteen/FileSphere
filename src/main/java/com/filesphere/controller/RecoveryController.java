package com.filesphere.controller;

import com.filesphere.dto.*;
import com.filesphere.entity.CheckpointRecoveryStatus;
import com.filesphere.entity.IntegrityIncident;
import com.filesphere.entity.IntegrityIncidentStatus;
import com.filesphere.entity.IntegrityStatus;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.IntegrityVerificationService;
import com.filesphere.service.RecoveryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Authenticated centralized Recovery Center endpoints covering SHA-256 verification,
 * protected recovery checkpoints, non-destructive restore, legacy baseline acceptance,
 * corruption incidents, and recovery audit history.
 */
@RestController
@RequestMapping("/api/recovery")
@Validated
public class RecoveryController {

    private final RecoveryService recoveryService;
    private final IntegrityVerificationService verificationService;

    public RecoveryController(RecoveryService recoveryService,
                              IntegrityVerificationService verificationService) {
        this.recoveryService = recoveryService;
        this.verificationService = verificationService;
    }

    @GetMapping("/summary")
    public ResponseEntity<RecoverySummaryResponse> getSummary(
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(recoveryService.getSummary(principal.getId()));
    }

    @GetMapping("/checkpoints")
    public ResponseEntity<RecoveryCheckpointPageResponse> listCheckpoints(
            @RequestParam(defaultValue = "0") @Min(value = 0, message = "page must be >= 0") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size must be between 1 and 100") @Max(value = 100, message = "size must be between 1 and 100") int size,
            @RequestParam(required = false) IntegrityStatus integrityStatus,
            @RequestParam(required = false) CheckpointRecoveryStatus recoveryStatus,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(recoveryService.listCheckpoints(
                principal.getId(), page, size, integrityStatus, recoveryStatus));
    }

    @GetMapping("/checkpoints/{checkpointId}")
    public ResponseEntity<RecoveryCheckpointResponse> getCheckpoint(
            @PathVariable Long checkpointId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(recoveryService.getCheckpoint(checkpointId, principal.getId()));
    }

    @PostMapping("/checkpoints/{checkpointId}/verify")
    public ResponseEntity<IntegrityVerificationReportResponse> verifyCheckpoint(
            @PathVariable Long checkpointId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(verificationService.verifyCheckpoint(checkpointId, principal.getId()));
    }

    @PostMapping("/checkpoints/{checkpointId}/restore")
    public ResponseEntity<RestoreCheckpointResponse> restoreCheckpoint(
            @PathVariable Long checkpointId,
            @Valid @RequestBody(required = false) RestoreCheckpointRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(recoveryService.restoreCheckpoint(checkpointId, principal.getId(), request));
    }

    @DeleteMapping("/checkpoints/{checkpointId}")
    public ResponseEntity<Map<String, String>> purgeCheckpoint(
            @PathVariable Long checkpointId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        recoveryService.purgeCheckpoint(checkpointId, principal.getId());
        return ResponseEntity.ok(Map.of("message", "Recovery checkpoint purged."));
    }

    @PostMapping("/files/{fileId}/verify")
    public ResponseEntity<IntegrityVerificationReportResponse> verifyFile(
            @PathVariable Long fileId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(verificationService.verifyFile(fileId, principal.getId()));
    }

    @PostMapping("/files/{fileId}/versions/{versionId}/verify")
    public ResponseEntity<IntegrityVerificationReportResponse> verifyFileVersion(
            @PathVariable Long fileId,
            @PathVariable Long versionId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(verificationService.verifyFileVersion(fileId, versionId, principal.getId()));
    }

    @PostMapping("/files/{fileId}/baseline")
    public ResponseEntity<IntegrityVerificationReportResponse> acceptFileBaseline(
            @PathVariable Long fileId,
            @Valid @RequestBody BaselineAcceptanceRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(verificationService.acceptFileBaseline(fileId, principal.getId(), request.getReason()));
    }

    @GetMapping("/incidents")
    public ResponseEntity<IntegrityIncidentPageResponse> listIncidents(
            @RequestParam(defaultValue = "0") @Min(value = 0, message = "page must be >= 0") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size must be between 1 and 100") @Max(value = 100, message = "size must be between 1 and 100") int size,
            @RequestParam(required = false) IntegrityIncidentStatus status,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(recoveryService.listIncidents(principal.getId(), page, size, status));
    }

    @PostMapping("/incidents/{incidentId}/resolve")
    public ResponseEntity<IntegrityIncidentResponse> resolveIncident(
            @PathVariable Long incidentId,
            @RequestBody(required = false) Map<String, String> body,
            @AuthenticationPrincipal CustomUserDetails principal) {
        String notes = body != null ? body.get("notes") : null;
        IntegrityIncident resolved = verificationService.resolveIncident(incidentId, principal.getId(), notes);
        return ResponseEntity.ok(IntegrityIncidentResponse.from(resolved));
    }

    @GetMapping("/history")
    public ResponseEntity<RecoveryAuditPageResponse> listHistory(
            @RequestParam(defaultValue = "0") @Min(value = 0, message = "page must be >= 0") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size must be between 1 and 100") @Max(value = 100, message = "size must be between 1 and 100") int size,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(recoveryService.listHistory(principal.getId(), page, size));
    }
}
