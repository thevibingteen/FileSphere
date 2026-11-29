package com.cloudvault.dto;

import java.util.List;

public class DashboardResponse {

    private long totalFiles;
    private long totalFolders;
    private long storageUsedBytes;
    private long storageQuotaBytes;
    private long sharedCount;
    private long trashCount;
    private List<FileResponse> recentFiles;
    private List<ActivityResponse> recentActivity;

    public long getTotalFiles() {
        return totalFiles;
    }

    public void setTotalFiles(long totalFiles) {
        this.totalFiles = totalFiles;
    }

    public long getTotalFolders() {
        return totalFolders;
    }

    public void setTotalFolders(long totalFolders) {
        this.totalFolders = totalFolders;
    }

    public long getStorageUsedBytes() {
        return storageUsedBytes;
    }

    public void setStorageUsedBytes(long storageUsedBytes) {
        this.storageUsedBytes = storageUsedBytes;
    }

    public long getStorageQuotaBytes() {
        return storageQuotaBytes;
    }

    public void setStorageQuotaBytes(long storageQuotaBytes) {
        this.storageQuotaBytes = storageQuotaBytes;
    }

    public long getSharedCount() {
        return sharedCount;
    }

    public void setSharedCount(long sharedCount) {
        this.sharedCount = sharedCount;
    }

    public long getTrashCount() {
        return trashCount;
    }

    public void setTrashCount(long trashCount) {
        this.trashCount = trashCount;
    }

    public List<FileResponse> getRecentFiles() {
        return recentFiles;
    }

    public void setRecentFiles(List<FileResponse> recentFiles) {
        this.recentFiles = recentFiles;
    }

    public List<ActivityResponse> getRecentActivity() {
        return recentActivity;
    }

    public void setRecentActivity(List<ActivityResponse> recentActivity) {
        this.recentActivity = recentActivity;
    }
}
