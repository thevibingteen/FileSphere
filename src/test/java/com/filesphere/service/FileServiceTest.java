package com.filesphere.service;

import com.filesphere.entity.File;
import com.filesphere.entity.User;
import com.filesphere.exception.DuplicateFileException;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileShareRepository;
import com.filesphere.repository.FileVersionRepository;
import com.filesphere.repository.FolderRepository;
import com.filesphere.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit test for FileService. Every collaborator (database repositories, S3)
 * is a Mockito "fake", so we test ONLY FileService's own decisions.
 */
@ExtendWith(MockitoExtension.class)
class FileServiceTest {

    @Mock private FileRepository fileRepository;
    @Mock private FileVersionRepository fileVersionRepository;
    @Mock private FolderRepository folderRepository;
    @Mock private UserRepository userRepository;
    @Mock private FileShareRepository fileShareRepository;
    @Mock private S3Service s3Service;
    @Mock private ActivityLogService activityLogService;

    private FileService fileService;
    private User owner;

    @BeforeEach
    void setUp() {
        fileService = new FileService(fileRepository, fileVersionRepository, folderRepository,
                userRepository, fileShareRepository, s3Service, activityLogService);
        // These two values normally come from application.properties via @Value.
        ReflectionTestUtils.setField(fileService, "maxFileSizeMb", 1L);
        ReflectionTestUtils.setField(fileService, "allowedExtensionsRaw", "pdf,txt,png");

        owner = new User();
        owner.setId(1L);
    }

    @Test
    void upload_duplicateContent_isRejected_andNeverReachesS3() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(eq(1L), anyString()))
                .thenReturn(Optional.of(new File()));

        MockMultipartFile upload = new MockMultipartFile("file", "notes.txt", "text/plain", "hello".getBytes());

        DuplicateFileException ex = assertThrows(DuplicateFileException.class,
                () -> fileService.uploadFile(1L, upload, null));

        assertEquals("This file already exists.", ex.getMessage());
        verify(s3Service, never()).uploadObject(any(), any(), any());
    }

    @Test
    void upload_disallowedExtension_isRejected() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(owner));
        MockMultipartFile upload = new MockMultipartFile("file", "virus.exe", "application/octet-stream", "x".getBytes());

        InvalidRequestException ex = assertThrows(InvalidRequestException.class,
                () -> fileService.uploadFile(1L, upload, null));

        assertTrue(ex.getMessage().contains("not allowed"));
        verify(s3Service, never()).uploadObject(any(), any(), any());
    }

    @Test
    void upload_fileWithNoExtension_isRejected() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(owner));
        MockMultipartFile upload = new MockMultipartFile("file", "README", "text/plain", "x".getBytes());

        assertThrows(InvalidRequestException.class, () -> fileService.uploadFile(1L, upload, null));
    }

    @Test
    void upload_emptyFile_isRejected() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(owner));
        MockMultipartFile upload = new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]);

        assertThrows(InvalidRequestException.class, () -> fileService.uploadFile(1L, upload, null));
    }

    @Test
    void upload_tooLargeFile_isRejected() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(owner));
        byte[] twoMegabytes = new byte[2 * 1024 * 1024]; // limit is 1 MB in this test
        MockMultipartFile upload = new MockMultipartFile("file", "big.txt", "text/plain", twoMegabytes);

        InvalidRequestException ex = assertThrows(InvalidRequestException.class,
                () -> fileService.uploadFile(1L, upload, null));

        assertTrue(ex.getMessage().contains("maximum allowed size"));
        verify(s3Service, never()).uploadObject(any(), any(), any());
    }

    @Test
    void getAccessibleFile_stranger_getsNotFound() {
        User someoneElse = new User();
        someoneElse.setId(2L);
        File file = new File();
        file.setId(10L);
        file.setOwner(owner);

        when(fileRepository.findById(10L)).thenReturn(Optional.of(file));
        when(fileShareRepository.findByFileIdAndRevokedFalse(10L)).thenReturn(List.of());

        assertThrows(ResourceNotFoundException.class, () -> fileService.getAccessibleFile(10L, 2L));
    }

    @Test
    void getAccessibleFile_owner_isAllowed() {
        File file = new File();
        file.setId(10L);
        file.setOwner(owner);
        when(fileRepository.findById(10L)).thenReturn(Optional.of(file));

        assertSame(file, fileService.getAccessibleFile(10L, 1L));
    }

    @Test
    void getAccessibleFile_trashedFile_isNotFoundEvenForOwner() {
        File file = new File();
        file.setId(10L);
        file.setOwner(owner);
        file.setDeleted(true);
        when(fileRepository.findById(10L)).thenReturn(Optional.of(file));

        assertThrows(ResourceNotFoundException.class, () -> fileService.getAccessibleFile(10L, 1L));
    }

    @Test
    void getOwnedFile_belongingToSomeoneElse_getsNotFound() {
        when(fileRepository.findByIdAndOwnerId(10L, 2L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> fileService.getOwnedFile(10L, 2L));
    }

    @Test
    void upload_exceedingStorageQuota_throwsAndNeverUploads() {
        com.filesphere.entity.User owner = new com.filesphere.entity.User();
        owner.setId(1L);
        owner.setStorageQuotaBytes(100L);

        org.springframework.mock.web.MockMultipartFile upload =
                new org.springframework.mock.web.MockMultipartFile("file", "notes.txt", "text/plain", new byte[30]);

        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(
                org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anyString())).thenReturn(Optional.empty());
        when(fileRepository.sumRetainedBytesByOwner(1L)).thenReturn(80L);

        assertThrows(com.filesphere.exception.StorageQuotaExceededException.class,
                () -> fileService.uploadFile(1L, upload, null));
        org.mockito.Mockito.verify(s3Service, org.mockito.Mockito.never())
                .uploadObject(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void upload_whenDbSaveFails_cleansUpStorageObject() {
        com.filesphere.entity.User owner = new com.filesphere.entity.User();
        owner.setId(1L);
        owner.setStorageQuotaBytes(10_000L);

        org.springframework.mock.web.MockMultipartFile upload =
                new org.springframework.mock.web.MockMultipartFile("file", "notes.txt", "text/plain", "hello".getBytes());

        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(
                org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.anyString())).thenReturn(Optional.empty());
        when(fileRepository.sumRetainedBytesByOwner(1L)).thenReturn(0L);
        when(s3Service.uploadObject(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(byte[].class), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn("v1");
        when(fileRepository.save(org.mockito.ArgumentMatchers.any(com.filesphere.entity.File.class)))
                .thenThrow(new RuntimeException("DB write failed"));

        assertThrows(RuntimeException.class, () -> fileService.uploadFile(1L, upload, null));
        org.mockito.Mockito.verify(s3Service).deleteObject(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void restoreFile_whenIdenticalActiveFileExists_throwsDuplicateFileException() {
        com.filesphere.entity.User owner = new com.filesphere.entity.User();
        owner.setId(1L);

        com.filesphere.entity.File trashed = new com.filesphere.entity.File();
        trashed.setId(10L);
        trashed.setOwner(owner);
        trashed.setOriginalName("old.txt");
        trashed.setChecksum("same-sha256");
        trashed.setDeleted(true);

        com.filesphere.entity.File activeCopy = new com.filesphere.entity.File();
        activeCopy.setId(20L);
        activeCopy.setOwner(owner);
        activeCopy.setOriginalName("new.txt");
        activeCopy.setChecksum("same-sha256");
        activeCopy.setDeleted(false);

        when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(owner));
        when(fileRepository.findByIdAndOwnerId(10L, 1L)).thenReturn(Optional.of(trashed));
        when(fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(1L, "same-sha256"))
                .thenReturn(Optional.of(activeCopy));

        assertThrows(com.filesphere.exception.DuplicateFileException.class, () -> fileService.restoreFile(10L, 1L));
    }

    @Test
    void permanentlyDeleteFile_deletesSharesVersionsFileInOrder_thenDeletesStorage() {
        com.filesphere.entity.User owner = new com.filesphere.entity.User();
        owner.setId(1L);

        com.filesphere.entity.File file = new com.filesphere.entity.File();
        file.setId(10L);
        file.setOwner(owner);
        file.setOriginalName("notes.txt");
        file.setS3Key("users/1/v2.txt");
        file.setDeleted(true);

        com.filesphere.entity.FileShare share = new com.filesphere.entity.FileShare();
        share.setId(100L);
        share.setFile(file);

        com.filesphere.entity.FileVersion v1 = new com.filesphere.entity.FileVersion();
        v1.setId(200L);
        v1.setFile(file);
        v1.setVersionNumber(1);
        v1.setS3Key("users/1/v1.txt");

        when(fileRepository.findByIdAndOwnerId(10L, 1L)).thenReturn(Optional.of(file));
        when(fileShareRepository.findByFileId(10L)).thenReturn(java.util.List.of(share));
        when(fileVersionRepository.findByFileIdOrderByVersionNumberDesc(10L)).thenReturn(java.util.List.of(v1));

        fileService.permanentlyDeleteFile(10L, 1L);

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(
                fileShareRepository, fileVersionRepository, fileRepository, s3Service);
        inOrder.verify(fileShareRepository).deleteAll(java.util.List.of(share));
        inOrder.verify(fileVersionRepository).deleteAll(java.util.List.of(v1));
        inOrder.verify(fileRepository).delete(file);
        inOrder.verify(fileRepository).flush();
        inOrder.verify(s3Service, org.mockito.Mockito.times(2)).deleteObject(org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.verify(s3Service).deleteObject("users/1/v2.txt");
        org.mockito.Mockito.verify(s3Service).deleteObject("users/1/v1.txt");
    }

    @Test
    void permanentlyDeleteFile_whenDbFlushFails_doesNotDeleteStorage() {
        com.filesphere.entity.User owner = new com.filesphere.entity.User();
        owner.setId(1L);

        com.filesphere.entity.File file = new com.filesphere.entity.File();
        file.setId(10L);
        file.setOwner(owner);
        file.setOriginalName("notes.txt");
        file.setS3Key("users/1/v1.txt");
        file.setDeleted(true);

        when(fileRepository.findByIdAndOwnerId(10L, 1L)).thenReturn(Optional.of(file));
        when(fileShareRepository.findByFileId(10L)).thenReturn(java.util.List.of());
        when(fileVersionRepository.findByFileIdOrderByVersionNumberDesc(10L)).thenReturn(java.util.List.of());
        org.mockito.Mockito.doThrow(new RuntimeException("FK failure")).when(fileRepository).flush();

        assertThrows(RuntimeException.class, () -> fileService.permanentlyDeleteFile(10L, 1L));
        org.mockito.Mockito.verify(s3Service, org.mockito.Mockito.never()).deleteObject(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void permanentlyDeleteFile_whenStorageDeleteFails_attemptsAllKeysAndThrowsStorageException() {
        com.filesphere.entity.User owner = new com.filesphere.entity.User();
        owner.setId(1L);

        com.filesphere.entity.File file = new com.filesphere.entity.File();
        file.setId(10L);
        file.setOwner(owner);
        file.setOriginalName("notes.txt");
        file.setS3Key("users/1/v2.txt");
        file.setDeleted(true);

        com.filesphere.entity.FileVersion v1 = new com.filesphere.entity.FileVersion();
        v1.setId(200L);
        v1.setFile(file);
        v1.setVersionNumber(1);
        v1.setS3Key("users/1/v1.txt");

        when(fileRepository.findByIdAndOwnerId(10L, 1L)).thenReturn(Optional.of(file));
        when(fileShareRepository.findByFileId(10L)).thenReturn(java.util.List.of());
        when(fileVersionRepository.findByFileIdOrderByVersionNumberDesc(10L)).thenReturn(java.util.List.of(v1));
        org.mockito.Mockito.doThrow(new RuntimeException("S3 down")).when(s3Service).deleteObject("users/1/v2.txt");

        assertThrows(com.filesphere.exception.StorageException.class, () -> fileService.permanentlyDeleteFile(10L, 1L));
        org.mockito.Mockito.verify(s3Service).deleteObject("users/1/v2.txt");
        org.mockito.Mockito.verify(s3Service).deleteObject("users/1/v1.txt");
    }
}