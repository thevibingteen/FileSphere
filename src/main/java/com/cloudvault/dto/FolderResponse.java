package com.cloudvault.dto;

import com.cloudvault.entity.Folder;

import java.time.LocalDateTime;

public class FolderResponse {

    private Long id;
    private String name;
    private Long parentFolderId;
    private LocalDateTime createdAt;

    public static FolderResponse from(Folder folder) {
        FolderResponse dto = new FolderResponse();
        dto.id = folder.getId();
        dto.name = folder.getName();
        dto.parentFolderId = folder.getParentFolder() != null ? folder.getParentFolder().getId() : null;
        dto.createdAt = folder.getCreatedAt();
        return dto;
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public Long getParentFolderId() {
        return parentFolderId;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
