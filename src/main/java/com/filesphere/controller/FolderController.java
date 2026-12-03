package com.filesphere.controller;

import com.filesphere.dto.CreateFolderRequest;
import com.filesphere.dto.FolderResponse;
import com.filesphere.dto.NameUpdateRequest;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.FolderService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/folders")
public class FolderController {

    private final FolderService folderService;

    public FolderController(FolderService folderService) {
        this.folderService = folderService;
    }

    // GET /api/folders?parentId=5   (omit parentId to list root-level folders)
    // Auth required: Yes
    @GetMapping
    public ResponseEntity<List<FolderResponse>> list(@RequestParam(required = false) Long parentId,
                                                       @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(folderService.listFolders(principal.getId(), parentId));
    }

    // GET /api/folders/all   -- every folder the caller owns (for the Move dialog)
    @GetMapping("/all")
    public ResponseEntity<List<FolderResponse>> listAll(@AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(folderService.listAllFolders(principal.getId()));
    }

    // GET /api/folders/{id}
    @GetMapping("/{id}")
    public ResponseEntity<FolderResponse> getOne(@PathVariable Long id,
                                                   @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(folderService.getFolder(id, principal.getId()));
    }

    // POST /api/folders   Body: { "name": "...", "parentFolderId": null }
    @PostMapping
    public ResponseEntity<FolderResponse> create(@Valid @RequestBody CreateFolderRequest request,
                                                   @AuthenticationPrincipal CustomUserDetails principal) {
        FolderResponse response = folderService.createFolder(principal.getId(), request.getName(), request.getParentFolderId());
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // PUT /api/folders/{id}   Body: { "name": "New Name" }
    @PutMapping("/{id}")
    public ResponseEntity<FolderResponse> rename(@PathVariable Long id,
                                                   @Valid @RequestBody NameUpdateRequest request,
                                                   @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(folderService.renameFolder(id, principal.getId(), request.getName()));
    }

    // DELETE /api/folders/{id}   (only succeeds if the folder is empty)
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, String>> delete(@PathVariable Long id,
                                                         @AuthenticationPrincipal CustomUserDetails principal) {
        folderService.deleteFolder(id, principal.getId());
        return ResponseEntity.ok(Map.of("message", "Folder deleted successfully."));
    }
}
