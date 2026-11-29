package com.filesphere.dto;

import java.util.List;

public class UploadConfigResponse {

    private String storageProvider;
    private String uploadMode;
    private long maxProxyUploadBytes;
    private long maxMultipartFileSizeBytes;
    private long partSizeBytes;
    private List<String> allowedExtensions;

    public UploadConfigResponse(String storageProvider,
                                String uploadMode,
                                long maxProxyUploadBytes,
                                long maxMultipartFileSizeBytes,
                                long partSizeBytes,
                                List<String> allowedExtensions) {
        this.storageProvider = storageProvider;
        this.uploadMode = uploadMode;
        this.maxProxyUploadBytes = maxProxyUploadBytes;
        this.maxMultipartFileSizeBytes = maxMultipartFileSizeBytes;
        this.partSizeBytes = partSizeBytes;
        this.allowedExtensions = allowedExtensions;
    }

    public String getStorageProvider() {
        return storageProvider;
    }

    public String getUploadMode() {
        return uploadMode;
    }

    public long getMaxProxyUploadBytes() {
        return maxProxyUploadBytes;
    }

    public long getMaxMultipartFileSizeBytes() {
        return maxMultipartFileSizeBytes;
    }

    public long getPartSizeBytes() {
        return partSizeBytes;
    }

    public List<String> getAllowedExtensions() {
        return allowedExtensions;
    }
}
