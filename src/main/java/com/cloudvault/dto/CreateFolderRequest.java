package com.cloudvault.dto;

import jakarta.validation.constraints.NotBlank;

public class CreateFolderRequest {

    @NotBlank(message = "Folder name is required")
    private String name;

    // null = create at the root of "My Drive"
    private Long parentFolderId;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Long getParentFolderId() {
        return parentFolderId;
    }

    public void setParentFolderId(Long parentFolderId) {
        this.parentFolderId = parentFolderId;
    }
}
