package com.filesphere.controller;

import com.filesphere.dto.ShareFileRequest;
import com.filesphere.dto.ShareResponse;
import com.filesphere.entity.SharePermission;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.FileShareService;
import jakarta.validation.Valid;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
public class ShareController {

    private final FileShareService fileShareService;

    public ShareController(FileShareService fileShareService) {
        this.fileShareService = fileShareService;
    }

    // POST /api/files/{id}/share
    // Body (USER share):  { "shareType": "USER", "targetEmail": "friend@x.com", "permission": "VIEWER" }
    // Body (LINK share):  { "shareType": "LINK", "expiryMinutes": 1440 }
    // Auth required: Yes. Authorization: only the owner may share their own file.
    @PostMapping("/api/files/{id}/share")
    public ResponseEntity<ShareResponse> share(@PathVariable Long id,
                                                 @Valid @RequestBody ShareFileRequest request,
                                                 @AuthenticationPrincipal CustomUserDetails principal) {
        ShareResponse response;

        if ("LINK".equalsIgnoreCase(request.getShareType())) {
            if (request.getPermission() != null && !request.getPermission().isBlank()
                    && !"VIEWER".equalsIgnoreCase(request.getPermission().trim())) {
                throw new InvalidRequestException("Public share links only support VIEWER permission.");
            }
            response = fileShareService.createShareLink(id, principal.getId(), request.getExpiryMinutes());

        } else if ("USER".equalsIgnoreCase(request.getShareType())) {
            if (request.getTargetEmail() == null || request.getTargetEmail().isBlank()) {
                throw new InvalidRequestException("targetEmail is required for a USER share.");
            }
            SharePermission permission = SharePermission.VIEWER;
            if (request.getPermission() != null) {
                try {
                    permission = SharePermission.valueOf(request.getPermission().trim().toUpperCase());
                } catch (IllegalArgumentException e) {
                    throw new InvalidRequestException("permission must be VIEWER or EDITOR.");
                }
            }
            response = fileShareService.shareWithUser(id, principal.getId(), request.getTargetEmail(), permission);

        } else {
            throw new InvalidRequestException("shareType must be \"USER\" or \"LINK\".");
        }

        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // GET /api/files/{id}/shares
    // Auth required: Yes. Authorization: only the owner can view who a file is shared with.
    @GetMapping("/api/files/{id}/shares")
    public ResponseEntity<List<ShareResponse>> listForFile(@PathVariable Long id,
                                                             @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(fileShareService.listSharesForFile(id, principal.getId()));
    }

    // GET /api/shared
    // Auth required: Yes. Lists files OTHER people have shared with the caller.
    @GetMapping("/api/shared")
    public ResponseEntity<List<ShareResponse>> sharedWithMe(@AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(fileShareService.listSharedWithMe(principal.getId()));
    }

    // DELETE /api/shares/{id}
    // Auth required: Yes. Authorization: only whoever created the share may revoke it.
    @DeleteMapping("/api/shares/{id}")
    public ResponseEntity<Map<String, String>> revoke(@PathVariable Long id,
                                                         @AuthenticationPrincipal CustomUserDetails principal) {
        fileShareService.revokeShare(id, principal.getId());
        return ResponseEntity.ok(Map.of("message", "Sharing revoked."));
    }

    // GET /api/shared/links/{token}
    // Auth required: NO -- validates unrevoked, unexpired, non-deleted target file every time.
    // In S3 mode redirects (302) to a short-lived S3 presigned URL; in local dev mode streams
    // the decrypted attachment directly so public share links work seamlessly in both modes.
    @GetMapping("/api/shared/links/{token}")
    public ResponseEntity<?> openShareLink(@PathVariable String token) {
        try {
            Map<String, Object> result = fileShareService.resolveShareLink(token);
            String downloadUrl = (String) result.get("downloadUrl");
            return ResponseEntity.status(HttpStatus.FOUND)
                    .location(URI.create(downloadUrl))
                    .build();
        } catch (UnsupportedOperationException localModeFallback) {
            FileShareService.ResolvedShareStream localStream = fileShareService.openShareLinkStream(token);
            MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
            if (localStream.contentType() != null) {
                try {
                    mediaType = MediaType.parseMediaType(localStream.contentType());
                } catch (InvalidMediaTypeException ignored) {
                    // Use default binary stream media type.
                }
            }
            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename(localStream.fileName(), StandardCharsets.UTF_8).build().toString())
                    .header("X-Content-Type-Options", "nosniff")
                    .contentLength(localStream.sizeBytes())
                    .body(new InputStreamResource(localStream.stream()));
        }
    }
}
