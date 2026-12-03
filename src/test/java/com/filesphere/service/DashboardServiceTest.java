package com.filesphere.service;

import com.filesphere.dto.DashboardResponse;
import com.filesphere.entity.ActivityAction;
import com.filesphere.entity.ActivityLog;
import com.filesphere.entity.File;
import com.filesphere.entity.User;
import com.filesphere.repository.ActivityLogRepository;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileShareRepository;
import com.filesphere.repository.FolderRepository;
import com.filesphere.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DashboardServiceTest {

    @Mock private UserRepository userRepository;
    @Mock private FileRepository fileRepository;
    @Mock private FolderRepository folderRepository;
    @Mock private FileShareRepository fileShareRepository;
    @Mock private ActivityLogRepository activityLogRepository;

    private DashboardService dashboardService;

    @BeforeEach
    void setUp() {
        dashboardService = new DashboardService(
                userRepository, fileRepository, folderRepository, fileShareRepository, activityLogRepository);
    }

    @Test
    void getDashboard_usesAggregateAndTop5Queries_insteadOfLoadingAllFiles() {
        User user = new User();
        user.setId(5L);
        user.setStorageQuotaBytes(10_000L);

        File recent = new File();
        recent.setId(99L);
        recent.setOriginalName("latest.pdf");
        recent.setSize(250L);

        ActivityLog logEntry = new ActivityLog();
        logEntry.setId(1L);
        logEntry.setUser(user);
        logEntry.setAction(ActivityAction.UPLOAD);
        logEntry.setDescription("Uploaded latest.pdf");

        when(userRepository.findById(5L)).thenReturn(Optional.of(user));
        when(fileRepository.countByOwnerIdAndDeletedFalse(5L)).thenReturn(3L);
        when(fileRepository.sumRetainedBytesByOwner(5L)).thenReturn(1_250L);
        when(fileRepository.findTop5ByOwnerIdAndDeletedFalseOrderByCreatedAtDesc(5L)).thenReturn(List.of(recent));
        when(folderRepository.countByOwnerIdAndDeletedFalse(5L)).thenReturn(2L);
        when(fileShareRepository.countBySharedByIdAndRevokedFalse(5L)).thenReturn(1L);
        when(fileRepository.countByOwnerIdAndDeletedTrue(5L)).thenReturn(4L);
        when(activityLogRepository.findByUserIdOrderByCreatedAtDesc(eq(5L), any(PageRequest.class)))
                .thenReturn(new PageImpl<>(List.of(logEntry)));

        DashboardResponse response = dashboardService.getDashboard(5L);

        assertEquals(3L, response.getTotalFiles());
        assertEquals(2L, response.getTotalFolders());
        assertEquals(1_250L, response.getStorageUsedBytes());
        assertEquals(10_000L, response.getStorageQuotaBytes());
        assertEquals(1L, response.getSharedCount());
        assertEquals(4L, response.getTrashCount());
        assertEquals(1, response.getRecentFiles().size());
        assertEquals("latest.pdf", response.getRecentFiles().get(0).getOriginalName());
        assertEquals(1, response.getRecentActivity().size());

        verify(fileRepository, never()).findByOwnerIdAndDeletedFalse(5L);
        verify(fileRepository).sumRetainedBytesByOwner(5L);
        verify(fileRepository).findTop5ByOwnerIdAndDeletedFalseOrderByCreatedAtDesc(5L);
    }
}
