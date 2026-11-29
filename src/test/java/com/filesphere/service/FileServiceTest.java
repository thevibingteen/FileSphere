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
}
