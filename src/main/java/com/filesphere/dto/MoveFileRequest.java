package com.filesphere.dto;

public class MoveFileRequest {

    // null = move to the root of "My Drive"
    private Long folderId;

    public Long getFolderId() {
        return folderId;
    }

    public void setFolderId(Long folderId) {
        this.folderId = folderId;
    }
}
