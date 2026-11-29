package com.cloudvault.service;

import com.cloudvault.dto.ActivityResponse;
import com.cloudvault.dto.DashboardResponse;
import com.cloudvault.dto.FileResponse;
import com.cloudvault.entity.File;
import com.cloudvault.entity.User;
import com.cloudvault.exception.ResourceNotFoundException;
import com.cloudvault.repository.ActivityLogRepository;
import com.cloudvault.repository.FileRepository;
import com.cloudvault.repository.FileShareRepository;
import com.cloudvault.repository.FolderRepository;
import com.cloudvault.repository.UserRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

@Service
public class DashboardService {

    private final UserRepository userRepository;
    private final FileRepository fileRepository;
    private final FolderRepository folderRepository;
    private final FileShareRepository fileShareRepository;
    private final ActivityLogRepository activityLogRepository;

    public DashboardService(UserRepository userRepository,
                             FileRepository fileRepository,
                             FolderRepository folderRepository,
                             FileShareRepository fileShareRepository,
                             ActivityLogRepository activityLogRepository) {
        this.userRepository = userRepository;
        this.fileRepository = fileRepository;
        this.folderRepository = folderRepository;
        this.fileShareRepository = fileShareRepository;
        this.activityLogRepository = activityLogRepository;
    }

    public DashboardResponse getDashboard(Long ownerId) {
        User user = userRepository.findById(ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        List<File> activeFiles = fileRepository.findByOwnerIdAndDeletedFalse(ownerId);

        // Storage used is summed in Java for simplicity. At large scale
        // this would become a database SUM() query instead.
        long storageUsed = activeFiles.stream().mapToLong(File::getSize).sum();

        List<FileResponse> recentFiles = activeFiles.stream()
                .sorted(Comparator.comparing(File::getCreatedAt).reversed())
                .limit(5)
                .map(FileResponse::from)
                .collect(Collectors.toList());

        List<ActivityResponse> recentActivity = activityLogRepository
                .findByUserIdOrderByCreatedAtDesc(ownerId, PageRequest.of(0, 5))
                .getContent().stream()
                .map(ActivityResponse::from)
                .collect(Collectors.toList());

        DashboardResponse response = new DashboardResponse();
        response.setTotalFiles(activeFiles.size());
        response.setTotalFolders(folderRepository.countByOwnerIdAndDeletedFalse(ownerId));
        response.setStorageUsedBytes(storageUsed);
        response.setStorageQuotaBytes(user.getStorageQuotaBytes());
        response.setSharedCount(fileShareRepository.countBySharedByIdAndRevokedFalse(ownerId));
        response.setTrashCount(fileRepository.countByOwnerIdAndDeletedTrue(ownerId));
        response.setRecentFiles(recentFiles);
        response.setRecentActivity(recentActivity);
        return response;
    }
}
