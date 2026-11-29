package com.filesphere.service;

import com.filesphere.dto.ActivityResponse;
import com.filesphere.dto.DashboardResponse;
import com.filesphere.dto.FileResponse;
import com.filesphere.entity.File;
import com.filesphere.entity.User;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.repository.ActivityLogRepository;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileShareRepository;
import com.filesphere.repository.FolderRepository;
import com.filesphere.repository.UserRepository;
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
