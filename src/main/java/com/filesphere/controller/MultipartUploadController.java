package com.filesphere.controller;

import com.filesphere.dto.*;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.MultipartUploadService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.Map;

@RestController
@RequestMapping("/api/files")
public class MultipartUploadController {

    private final MultipartUploadService multipartUploadService;

    public MultipartUploadController(MultipartUploadService multipartUploadService) {
        this.multipartUploadService = multipartUploadService;
    }

    @GetMapping("/upload-config")
    public ResponseEntity<UploadConfigResponse> getUploadConfig() {
        return ResponseEntity.ok(multipartUploadService.getUploadConfig());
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

    @PostMapping("/multipart/{sessionId}/parts")
    public ResponseEntity<MultipartPartUrlsResponse> getPartUrls(
            @PathVariable String sessionId,
            @Valid @RequestBody MultipartPartUrlsRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(multipartUploadService.generatePartUrls(sessionId, principal.getId(), request));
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

    @PostMapping("/multipart/{sessionId}/complete")
    public ResponseEntity<FileResponse> completeUpload(
            @PathVariable String sessionId,
            @Valid @RequestBody MultipartCompleteRequest request,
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
