package com.filesphere.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public class MultipartInitRequest {

    @NotBlank(message = "Filename is required")
    @Size(max = 255, message = "Filename must be at most 255 characters")
    private String filename;

    @Size(max = 150, message = "Content type must be at most 150 characters")
    private String contentType;

    @NotNull(message = "File size is required")
    @Min(value = 1, message = "File size must be greater than zero")
    private Long size;

    private Long folderId;

    @Size(max = 64, message = "Expected checksum must be a valid SHA-256 hex digest")
    private String expectedChecksum;

    @Min(value = 0, message = "fileLastModified must be non-negative")
    private Long fileLastModified;

    @Size(max = 100, message = "clientUploadId must be at most 100 characters")
    private String clientUploadId;

    public String getFilename() {
        return filename;
    }

    public void setFilename(String filename) {
        this.filename = filename;
    }

    public String getContentType() {
        return contentType;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    public Long getSize() {
        return size;
    }

    public void setSize(Long size) {
        this.size = size;
    }

    public Long getFolderId() {
        return folderId;
    }

    public void setFolderId(Long folderId) {
        this.folderId = folderId;
    }

    public String getExpectedChecksum() {
        return expectedChecksum;
    }

    public void setExpectedChecksum(String expectedChecksum) {
        this.expectedChecksum = expectedChecksum;
    }

    public Long getFileLastModified() {
        return fileLastModified;
    }

    public void setFileLastModified(Long fileLastModified) {
        this.fileLastModified = fileLastModified;
    }

    public String getClientUploadId() {
        return clientUploadId;
    }

    public void setClientUploadId(String clientUploadId) {
        this.clientUploadId = clientUploadId;
    }
}
