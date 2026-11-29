package com.filesphere.service;

import com.filesphere.dto.FileResponse;
import com.filesphere.entity.File;
import com.filesphere.entity.FileVersion;
import com.filesphere.entity.User;
import com.filesphere.exception.StorageQuotaExceededException;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileVersionRepository;
import com.filesphere.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FileVersionServiceTest {

    @Mock private FileRepository fileRepository;
    @Mock private FileVersionRepository fileVersionRepository;
    @Mock private UserRepository userRepository;
    @Mock private FileService fileService;
    @Mock private S3Service s3Service;
    @Mock private ActivityLogService activityLogService;

    private FileVersionService service;
    private User owner;
    private File file;

    @BeforeEach
    void setUp() {
        service = new FileVersionService(
                fileRepository, fileVersionRepository, userRepository, fileService, s3Service, activityLogService);

        owner = new User();
        owner.setId(1L);
        owner.setStorageQuotaBytes(100L);

        file = new File();
        file.setId(10L);
        file.setOwner(owner);
        file.setOriginalName("doc.pdf");
        file.setS3Key("users/1/folders/root/v1-doc.pdf");
        file.setContentType("application/pdf");
        file.setChecksum("old-checksum");
        file.setSize(40L);
        file.setCurrentVersion(2);
    }

    @Test
    void uploadNewVersion_whenQuotaExceeded_throwsAndNeverUploads() {
        MockMultipartFile upload = new MockMultipartFile("file", "doc.pdf", "application/pdf", new byte[30]);
        when(fileRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(file));
        when(fileService.getEditableFile(10L, 1L)).thenReturn(file);
        when(fileService.lockOwner(1L)).thenReturn(owner);
        org.mockito.Mockito.doThrow(new StorageQuotaExceededException("Storage quota exceeded."))
                .when(fileService).assertWithinQuota(owner, 30L);

        assertThrows(StorageQuotaExceededException.class, () -> service.uploadNewVersion(10L, 1L, upload));
        verify(s3Service, never()).uploadObject(any(), any(), any());
    }

    @Test
    void uploadNewVersion_whenDbSaveFails_cleansUpNewStorageObject() {
        MockMultipartFile upload = new MockMultipartFile("file", "doc.pdf", "application/pdf", "new-bytes".getBytes());
        when(fileRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(file));
        when(fileService.getEditableFile(10L, 1L)).thenReturn(file);
        when(fileService.lockOwner(1L)).thenReturn(owner);
        doNothing().when(fileService).assertWithinQuota(owner, 9L);
        when(s3Service.uploadObject(anyString(), any(byte[].class), anyString())).thenReturn("v-new");
        when(fileService.registerRollbackDelete(anyString())).thenReturn(false);
        when(fileVersionRepository.saveAndFlush(any(FileVersion.class))).thenThrow(new RuntimeException("DB fail"));

        assertThrows(RuntimeException.class, () -> service.uploadNewVersion(10L, 1L, upload));
        verify(fileService).safeDeleteObject(anyString());
    }

    @Test
    void restoreVersion_restoresHistoricalContentType() {
        file.setContentType("text/plain");
        file.setS3Key("users/1/folders/root/v2-doc.txt");
        file.setChecksum("v2-checksum");
        file.setSize(12L);

        FileVersion v1 = new FileVersion();
        v1.setId(100L);
        v1.setFile(file);
        v1.setVersionNumber(1);
        v1.setS3Key("users/1/folders/root/v1-doc.pdf");
        v1.setS3VersionId("s3-v1");
        v1.setContentType("application/pdf");
        v1.setSize(40L);
        v1.setChecksum("v1-checksum");

        when(fileRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(file));
        when(fileService.getOwnedFile(10L, 1L)).thenReturn(file);
        when(fileVersionRepository.findById(100L)).thenReturn(Optional.of(v1));
        when(fileVersionRepository.saveAndFlush(any(FileVersion.class))).thenAnswer(inv -> inv.getArgument(0));
        when(fileRepository.saveAndFlush(any(File.class))).thenAnswer(inv -> inv.getArgument(0));

        FileResponse response = service.restoreVersion(10L, 1L, 100L);

        assertEquals(3, response.getCurrentVersion());
        assertEquals("application/pdf", response.getContentType());
        assertEquals("v1-checksum", response.getChecksum());
        assertEquals(40L, response.getSize());

        ArgumentCaptor<FileVersion> savedVersion = ArgumentCaptor.forClass(FileVersion.class);
        verify(fileVersionRepository).saveAndFlush(savedVersion.capture());
        assertEquals("application/pdf", savedVersion.getValue().getContentType());
        assertEquals(3, savedVersion.getValue().getVersionNumber());
    }
}
