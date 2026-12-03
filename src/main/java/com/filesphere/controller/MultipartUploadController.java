package com.filesphere.controller;

import com.filesphere.dto.*;
import com.filesphere.entity.MultipartUploadStatus;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.MultipartUploadService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/files")
public class MultipartUploadController {

    private final MultipartUploadService multipartUploadService;

    public MultipartUploadController(MultipartUploadService multipartUploadService) {
        this.multipartUploadService = multipartUploadService;
    }

    @GetMapping("/upload-config")
    public ResponseEntity<UploadConfigResponse> getUploadConfig(
            @AuthenticationPrincipal CustomUserDetails principal) {
        Long userId = (principal != null) ? principal.getId() : null;
        return ResponseEntity.ok(multipartUploadService.getUploadConfig(userId));
    }

    @GetMapping("/multipart/active")
    public ResponseEntity<List<MultipartSessionStatusResponse>> listActiveUploads(
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(multipartUploadService.listActiveSessions(principal.getId()));
    }

    @PostMapping("/multipart/init")
    public ResponseEntity<MultipartInitResponse> initNewFileUpload(
            @Valid @RequestBody MultipartInitRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        MultipartInitResponse response = multipartUploadService.initNewFileUpload(principal.getId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/{fileId}/versions/multipart/init")
    public ResponseEntity<MultipartInitResponse> initNewVersionUpload(
            @PathVariable Long fileId,
            @Valid @RequestBody MultipartInitRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        MultipartInitResponse response = multipartUploadService.initNewVersionUpload(fileId, principal.getId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping("/multipart/{sessionId}")
    public ResponseEntity<MultipartSessionStatusResponse> getUploadStatus(
            @PathVariable String sessionId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(multipartUploadService.getSessionStatus(sessionId, principal.getId()));
    }

    @PostMapping("/multipart/{sessionId}/resume")
    public ResponseEntity<MultipartSessionStatusResponse> resumeUpload(
            @PathVariable String sessionId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(multipartUploadService.resumeUpload(sessionId, principal.getId()));
    }

    @PostMapping("/multipart/{sessionId}/pause")
    public ResponseEntity<MultipartSessionStatusResponse> pauseUpload(
            @PathVariable String sessionId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(multipartUploadService.pauseUpload(sessionId, principal.getId()));
    }

    @PostMapping("/multipart/{sessionId}/parts")
    public ResponseEntity<MultipartPartUrlsResponse> getPartUrls(
            @PathVariable String sessionId,
            @Valid @RequestBody MultipartPartUrlsRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(multipartUploadService.generatePartUrls(sessionId, principal.getId(), request));
    }

    @PostMapping("/multipart/{sessionId}/parts/{partNumber}/confirm")
    public ResponseEntity<MultipartSessionStatusResponse> confirmUploadedPart(
            @PathVariable String sessionId,
            @PathVariable int partNumber,
            @Valid @RequestBody MultipartPartConfirmRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(
                multipartUploadService.confirmUploadedPart(sessionId, principal.getId(), partNumber, request));
    }

    @PutMapping("/multipart/{sessionId}/parts/{partNumber}")
    public ResponseEntity<Map<String, Object>> uploadLocalPart(
            @PathVariable String sessionId,
            @PathVariable int partNumber,
            HttpServletRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) throws IOException {
        return ResponseEntity.ok(
                multipartUploadService.uploadLocalPart(sessionId, principal.getId(), partNumber, request.getInputStream()));
    }

    @PostMapping("/multipart/{sessionId}/finalize")
    public ResponseEntity<MultipartSessionStatusResponse> finalizeAsync(
            @PathVariable String sessionId,
            @Valid @RequestBody(required = false) MultipartCompleteRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        MultipartSessionStatusResponse status =
                multipartUploadService.startAsyncFinalization(sessionId, principal.getId(), request);
        HttpStatus code = status.getStatus() == MultipartUploadStatus.COMPLETED
                ? HttpStatus.OK
                : HttpStatus.ACCEPTED;
        return ResponseEntity.status(code).body(status);
    }

    @PostMapping("/multipart/{sessionId}/complete")
    public ResponseEntity<FileResponse> completeUpload(
            @PathVariable String sessionId,
            @Valid @RequestBody(required = false) MultipartCompleteRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        FileResponse response = multipartUploadService.completeUpload(sessionId, principal.getId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @DeleteMapping("/multipart/{sessionId}")
    public ResponseEntity<Map<String, String>> abortUpload(
            @PathVariable String sessionId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        multipartUploadService.abortUpload(sessionId, principal.getId());
        return ResponseEntity.ok(Map.of("message", "Upload aborted."));
    }
}
