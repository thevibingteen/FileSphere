package com.filesphere.controller;

import com.filesphere.dto.FileResponse;
import com.filesphere.dto.FileVersionResponse;
import com.filesphere.dto.MoveFileRequest;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.FileService;
import com.filesphere.service.FileVersionService;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/files")
public class FileController {

    private final FileService fileService;
    private final FileVersionService fileVersionService;

    public FileController(FileService fileService, FileVersionService fileVersionService) {
        this.fileService = fileService;
        this.fileVersionService = fileVersionService;
    }

    // POST /api/files/upload  (multipart/form-data, field "file", optional field "folderId")
    // Auth required: Yes
    // Response: 201 Created + FileResponse
    @PostMapping("/upload")
    public ResponseEntity<FileResponse> upload(@RequestParam("file") MultipartFile file,
                                                @RequestParam(value = "folderId", required = false) Long folderId,
                                                @AuthenticationPrincipal CustomUserDetails principal) {
        FileResponse response = fileService.uploadFile(principal.getId(), file, folderId);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // GET /api/files?folderId=&search=&type=&sortBy=&sortDir=
    // All query params are optional. See FileService.listFiles for the exact rules.
    // Auth required: Yes. Response: 200 OK + the CALLER's own files only.
    @GetMapping
    public ResponseEntity<List<FileResponse>> listFiles(
            @RequestParam(required = false) Long folderId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String type,
            @RequestParam(required = false, defaultValue = "date") String sortBy,
            @RequestParam(required = false, defaultValue = "desc") String sortDir,
            @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(fileService.listFiles(principal.getId(), folderId, search, type, sortBy, sortDir));
    }

    // GET /api/files/trash
    // Auth required: Yes. Lists the caller's own soft-deleted files.
    // IMPORTANT: declared before "/{id}" so Spring doesn't try to parse
    // "trash" as a numeric file ID -- Spring's routing handles this
    // correctly by matching the more specific literal path first.
    @GetMapping("/trash")
    public ResponseEntity<List<FileResponse>> listTrash(@AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(fileService.listTrash(principal.getId()));
    }

    // GET /api/files/{id}
    // Auth required: Yes. Authorization: the owner, OR someone the file
    // has been actively shared with.
    @GetMapping("/{id}")
    public ResponseEntity<FileResponse> getMetadata(@PathVariable Long id,
                                                      @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(fileService.getFileMetadata(id, principal.getId()));
    }

    // GET /api/files/{id}/download
    // Auth required: Yes. Authorization: the owner, OR someone the file
    // has been actively shared with (see FileService.getAccessibleFile).
    // Streams the actual file bytes back from S3 -- the browser will
    // show its normal "Save As" dialog because of the Content-Disposition
    // header below.
    @GetMapping("/{id}/download")
    public ResponseEntity<InputStreamResource> download(@PathVariable Long id,
                                                          @AuthenticationPrincipal CustomUserDetails principal) {
        FileResponse metadata = fileService.getFileMetadata(id, principal.getId());
        InputStream stream = fileService.downloadFile(id, principal.getId());

        MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
        if (metadata.getContentType() != null) {
            try {
                mediaType = MediaType.parseMediaType(metadata.getContentType());
            } catch (InvalidMediaTypeException e) {
                // The client-supplied type was malformed; use a safe default.
            }
        }

        // ContentDisposition builds a correctly escaped header value, so a
        // file name containing quotes or odd characters can't break it.
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(metadata.getOriginalName(), StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .contentLength(metadata.getSize())
                .body(new InputStreamResource(stream));
    }

    // PUT /api/files/{id}/move   Body: { "folderId": 5 }  (folderId: null = move to root)
    // Auth required: Yes. Authorization: only the owner may move it.
    @PutMapping("/{id}/move")
    public ResponseEntity<FileResponse> move(@PathVariable Long id,
                                              @RequestBody(required = false) MoveFileRequest request,
                                              @AuthenticationPrincipal CustomUserDetails principal) {
        if (request == null) {
            throw new com.filesphere.exception.InvalidRequestException("Move request body is required.");
        }
        return ResponseEntity.ok(fileService.moveFile(id, principal.getId(), request.getFolderId()));
    }

    // DELETE /api/files/{id}
    // Auth required: Yes. Authorization: only the owner may delete it.
    // Moves the file to Trash (soft delete) -- the S3 object is untouched.
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, String>> delete(@PathVariable Long id,
                                                        @AuthenticationPrincipal CustomUserDetails principal) {
        fileService.trashFile(id, principal.getId());
        return ResponseEntity.ok(Map.of("message", "File moved to Trash."));
    }

    // POST /api/files/{id}/restore
    // Auth required: Yes. Authorization: only the owner. Must currently be in Trash.
    @PostMapping("/{id}/restore")
    public ResponseEntity<FileResponse> restore(@PathVariable Long id,
                                                  @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(fileService.restoreFile(id, principal.getId()));
    }

    // DELETE /api/files/{id}/permanent
    // Auth required: Yes. Authorization: only the owner. Must currently be in Trash.
    // This is the ONLY action that actually removes the S3 object.
    @DeleteMapping("/{id}/permanent")
    public ResponseEntity<Map<String, String>> permanentDelete(@PathVariable Long id,
                                                                  @AuthenticationPrincipal CustomUserDetails principal) {
        fileService.permanentlyDeleteFile(id, principal.getId());
        return ResponseEntity.ok(Map.of("message", "File permanently deleted."));
    }

    // POST /api/files/{id}/versions  (multipart/form-data, field "file")
    // Auth required: Yes. Authorization: only the owner.
    // Uploads new content for this file WITHOUT deleting the old content.
    @PostMapping("/{id}/versions")
    public ResponseEntity<FileResponse> uploadVersion(@PathVariable Long id,
                                                        @RequestParam("file") MultipartFile file,
                                                        @AuthenticationPrincipal CustomUserDetails principal) {
        FileResponse response = fileVersionService.uploadNewVersion(id, principal.getId(), file);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // GET /api/files/{id}/versions
    // Auth required: Yes. Authorization: only the owner. Newest first.
    @GetMapping("/{id}/versions")
    public ResponseEntity<List<FileVersionResponse>> listVersions(@PathVariable Long id,
                                                                    @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(fileVersionService.listVersions(id, principal.getId()));
    }

    // GET /api/files/{id}/versions/{versionId}/download
    // Auth required: Yes. Streams historical version bytes through SHA-256 verification.
    @GetMapping("/{id}/versions/{versionId}/download")
    public ResponseEntity<InputStreamResource> downloadVersion(@PathVariable Long id,
                                                                 @PathVariable Long versionId,
                                                                 @AuthenticationPrincipal CustomUserDetails principal) {
        FileVersionService.VersionDownload download =
                fileVersionService.downloadVersion(id, versionId, principal.getId());

        MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
        if (download.contentType() != null) {
            try {
                mediaType = MediaType.parseMediaType(download.contentType());
            } catch (InvalidMediaTypeException ignored) {
                // Fall back to octet-stream when stored media type cannot be parsed.
            }
        }

        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(download.fileName(), StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .header("X-FileSphere-Version", String.valueOf(download.versionNumber()))
                .contentLength(download.sizeBytes())
                .body(new InputStreamResource(download.stream()));
    }

    // POST /api/files/{id}/versions/{versionId}/restore
    // Auth required: Yes. Authorization: only the owner.
    @PostMapping("/{id}/versions/{versionId}/restore")
    public ResponseEntity<FileResponse> restoreVersion(@PathVariable Long id,
                                                         @PathVariable Long versionId,
                                                         @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(fileVersionService.restoreVersion(id, principal.getId(), versionId));
    }
}
