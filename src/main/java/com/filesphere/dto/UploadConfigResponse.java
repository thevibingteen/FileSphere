package com.filesphere.dto;

import java.util.List;

public class UploadConfigResponse {

    private String storageProvider;
    private String uploadMode;
    private long maxProxyUploadBytes;
    private long maxMultipartFileSizeBytes;
    private long partSizeBytes;
    private List<String> allowedExtensions;
    private long storageQuotaBytes;
    private long storageUsedBytes;
    private long reservedBytes;
    private long remainingQuotaBytes;
    private int maxConcurrentSmallUploads;
    private int maxConcurrentLargeUploads;
    private int multipartPartConcurrency;

    public UploadConfigResponse(String storageProvider,
                                String uploadMode,
                                long maxProxyUploadBytes,
                                long maxMultipartFileSizeBytes,
                                long partSizeBytes,
                                List<String> allowedExtensions) {
        this(storageProvider, uploadMode, maxProxyUploadBytes, maxMultipartFileSizeBytes,
                partSizeBytes, allowedExtensions, 0L, 0L, 0L, 0L, 2, 1, 3);
    }

    public UploadConfigResponse(String storageProvider,
                                String uploadMode,
                                long maxProxyUploadBytes,
                                long maxMultipartFileSizeBytes,
                                long partSizeBytes,
                                List<String> allowedExtensions,
                                long storageQuotaBytes,
                                long storageUsedBytes,
                                long reservedBytes,
                                long remainingQuotaBytes,
                                int maxConcurrentSmallUploads,
                                int maxConcurrentLargeUploads,
                                int multipartPartConcurrency) {
        this.storageProvider = storageProvider;
        this.uploadMode = uploadMode;
        this.maxProxyUploadBytes = maxProxyUploadBytes;
        this.maxMultipartFileSizeBytes = maxMultipartFileSizeBytes;
        this.partSizeBytes = partSizeBytes;
        this.allowedExtensions = allowedExtensions;
        this.storageQuotaBytes = storageQuotaBytes;
        this.storageUsedBytes = storageUsedBytes;
        this.reservedBytes = reservedBytes;
        this.remainingQuotaBytes = remainingQuotaBytes;
        this.maxConcurrentSmallUploads = maxConcurrentSmallUploads;
        this.maxConcurrentLargeUploads = maxConcurrentLargeUploads;
        this.multipartPartConcurrency = multipartPartConcurrency;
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

    public long getStorageQuotaBytes() {
        return storageQuotaBytes;
    }

    public long getStorageUsedBytes() {
        return storageUsedBytes;
    }

    public long getReservedBytes() {
        return reservedBytes;
    }

    public long getRemainingQuotaBytes() {
        return remainingQuotaBytes;
    }

    public int getMaxConcurrentSmallUploads() {
        return maxConcurrentSmallUploads;
    }

    public int getMaxConcurrentLargeUploads() {
        return maxConcurrentLargeUploads;
    }

    public int getMultipartPartConcurrency() {
        return multipartPartConcurrency;
    }
}
