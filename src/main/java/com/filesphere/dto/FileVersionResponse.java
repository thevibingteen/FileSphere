package com.filesphere.dto;

import com.filesphere.entity.FileVersion;
import com.filesphere.entity.IntegrityStatus;

import java.time.Instant;
import java.time.LocalDateTime;

public class FileVersionResponse {

    private Long id;
    private int versionNumber;
    private String contentType;
    private Long size;
    private String checksum;
    private String checksumAlgorithm;
    private IntegrityStatus integrityStatus;
    private Instant lastVerifiedAt;
    private String integrityMessage;
    private LocalDateTime createdAt;

    public static FileVersionResponse from(FileVersion version) {
        FileVersionResponse dto = new FileVersionResponse();
        dto.id = version.getId();
        dto.versionNumber = version.getVersionNumber();
        dto.contentType = version.getContentType();
        dto.size = version.getSize();
        dto.checksum = version.getChecksum();
        dto.checksumAlgorithm = version.getChecksumAlgorithm();
        dto.integrityStatus = version.getIntegrityStatus();
        dto.lastVerifiedAt = version.getLastVerifiedAt();
        dto.integrityMessage = version.getIntegrityMessage();
        dto.createdAt = version.getCreatedAt();
        return dto;
    }

    public Long getId() {
        return id;
    }

    public int getVersionNumber() {
        return versionNumber;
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

    public String getChecksumAlgorithm() {
        return checksumAlgorithm;
    }

    public IntegrityStatus getIntegrityStatus() {
        return integrityStatus;
    }

    public Instant getLastVerifiedAt() {
        return lastVerifiedAt;
    }

    public String getIntegrityMessage() {
        return integrityMessage;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
