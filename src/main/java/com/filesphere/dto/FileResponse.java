package com.filesphere.dto;

import com.filesphere.entity.File;

import java.time.LocalDateTime;

/**
 * We NEVER return our File entity directly from a controller. Reasons:
 *  1. It would expose internal fields (like the raw S3 key) we don't
 *     want a client relying on or seeing.
 *  2. Its "owner" field is a lazy-loaded JPA relationship -- serializing
 *     it directly to JSON can trigger extra queries or errors.
 * Instead, every service method converts File -> FileResponse before it
 * leaves the service layer.
 */
public class FileResponse {

    private Long id;
    private String originalName;
    private String contentType;
    private Long size;
    private String checksum;
    private int currentVersion;
    private boolean deleted;
    private LocalDateTime deletedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public static FileResponse from(File file) {
        FileResponse dto = new FileResponse();
        dto.id = file.getId();
        dto.originalName = file.getOriginalName();
        dto.contentType = file.getContentType();
        dto.size = file.getSize();
        dto.checksum = file.getChecksum();
        dto.currentVersion = file.getCurrentVersion();
        dto.deleted = file.isDeleted();
        dto.deletedAt = file.getDeletedAt();
        dto.createdAt = file.getCreatedAt();
        dto.updatedAt = file.getUpdatedAt();
        return dto;
    }

    public Long getId() {
        return id;
    }

    public String getOriginalName() {
        return originalName;
    }

    public String getContentType() {
        return contentType;
    }

    public Long getSize() {
        return size;
    }

    public String getChecksum() {
        return checksum;
    }

    public int getCurrentVersion() {
        return currentVersion;
    }

    public boolean isDeleted() {
        return deleted;
    }

    public LocalDateTime getDeletedAt() {
        return deletedAt;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
}
