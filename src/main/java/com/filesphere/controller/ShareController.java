package com.filesphere.controller;

import com.filesphere.dto.ShareFileRequest;
import com.filesphere.dto.ShareResponse;
import com.filesphere.entity.SharePermission;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.FileShareService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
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
    // Auth required: NO -- this is intentionally public. Security comes
    // from the token itself being long/random/unguessable and checked
    // for expiry/revocation every time (see SecurityConfig permitAll list).
    // Redirects (302) straight to a freshly-generated, short-lived S3
    // presigned URL, so pasting this link in a browser just downloads
    // the file, like a real share link should.
    @GetMapping("/api/shared/links/{token}")
    public ResponseEntity<Void> openShareLink(@PathVariable String token) {
        Map<String, Object> result = fileShareService.resolveShareLink(token);
        String downloadUrl = (String) result.get("downloadUrl");
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(downloadUrl))
                .build();
    }
}
