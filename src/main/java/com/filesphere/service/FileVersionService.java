package com.filesphere.service;

import com.filesphere.dto.FileResponse;
import com.filesphere.dto.FileVersionResponse;
import com.filesphere.entity.ActivityAction;
import com.filesphere.entity.File;
import com.filesphere.entity.FileVersion;
import com.filesphere.entity.User;
import com.filesphere.exception.DuplicateFileException;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileVersionRepository;
import com.filesphere.repository.UserRepository;
import com.filesphere.util.FileUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;

@Service
public class FileVersionService {

    private final FileRepository fileRepository;
    private final FileVersionRepository fileVersionRepository;
    private final UserRepository userRepository;
    private final FileService fileService;
    private final S3Service s3Service;
    private final ActivityLogService activityLogService;

    public FileVersionService(FileRepository fileRepository,
                               FileVersionRepository fileVersionRepository,
                               UserRepository userRepository,
                               FileService fileService,
                               S3Service s3Service,
                               ActivityLogService activityLogService) {
        this.fileRepository = fileRepository;
        this.fileVersionRepository = fileVersionRepository;
        this.userRepository = userRepository;
        this.fileService = fileService;
        this.s3Service = s3Service;
        this.activityLogService = activityLogService;
    }

    /**
     * Uploads new content for an EXISTING file using a pessimistic lock on the
     * File row (acquired before reading version state) and optimistic locking +
     * DB unique constraints to prevent duplicate version numbers under concurrency.
     */
    @Transactional
    public FileResponse uploadNewVersion(Long fileId, Long actingUserId, MultipartFile multipartFile) {
        fileService.validateUploadedFile(multipartFile);
        lockFile(fileId);

        File file = fileService.getEditableFile(fileId, actingUserId);
        User owner = fileService.lockOwner(file.getOwner().getId());

        byte[] content;
        try {
            content = multipartFile.getBytes();
        } catch (IOException e) {
            throw new InvalidRequestException("Could not read the uploaded file. Please try again.");
        }

        String checksum = FileUtils.sha256Hex(content);

        if (checksum.equals(file.getChecksum())) {
            throw new DuplicateFileException("This file already exists as the current version.");
        }

        fileService.assertWithinQuota(owner, multipartFile.getSize());

        String safeName = FileUtils.sanitizeFilename(multipartFile.getOriginalFilename());
        Long folderId = (file.getFolder() != null) ? file.getFolder().getId() : null;
        String newS3Key = FileUtils.buildS3Key(owner.getId(), folderId, safeName);
        String normalizedContentType = FileUtils.resolveSafeContentType(multipartFile.getOriginalFilename(), multipartFile.getContentType());

        String s3VersionId = s3Service.uploadObject(newS3Key, content, normalizedContentType);
        boolean syncRegistered = fileService.registerRollbackDelete(newS3Key);

        try {
            int newVersionNumber = file.getCurrentVersion() + 1;

            FileVersion version = new FileVersion();
            version.setFile(file);
            version.setVersionNumber(newVersionNumber);
            version.setS3Key(newS3Key);
            version.setS3VersionId(s3VersionId);
            version.setContentType(normalizedContentType);
            version.setSize(multipartFile.getSize());
            version.setChecksum(checksum);
            fileVersionRepository.saveAndFlush(version);

            // Move the file's "current" pointer forward to this new content.
            file.setS3Key(newS3Key);
            file.setSize(multipartFile.getSize());
            file.setChecksum(checksum);
            file.setContentType(normalizedContentType);
            file.setCurrentVersion(newVersionNumber);
            File saved = fileRepository.saveAndFlush(file);

            // Log under whoever actually performed the action (owner or editor).
            User actor = userRepository.findById(actingUserId)
                    .orElseThrow(() -> new ResourceNotFoundException("User not found"));
            activityLogService.log(actor, ActivityAction.UPLOAD,
                    "Uploaded a new version of \"" + file.getOriginalName() + "\" (v" + newVersionNumber + ")");

            return FileResponse.from(saved);
        } catch (RuntimeException ex) {
            if (!syncRegistered) {
                fileService.safeDeleteObject(newS3Key);
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public List<FileVersionResponse> listVersions(Long fileId, Long ownerId) {
        fileService.getOwnedFile(fileId, ownerId); // ownership check
        return fileVersionRepository.findByFileIdOrderByVersionNumberDesc(fileId).stream()
                .map(FileVersionResponse::from)
                .collect(Collectors.toList());
    }

    /**
     * Restoring creates a BRAND NEW version whose content and contentType match
     * the target historical version.
     */
    @Transactional
    public FileResponse restoreVersion(Long fileId, Long ownerId, Long versionId) {
        lockFile(fileId);
        File file = fileService.getOwnedFile(fileId, ownerId);

        FileVersion target = fileVersionRepository.findById(versionId)
                .orElseThrow(() -> new ResourceNotFoundException("Version not found"));

        if (!target.getFile().getId().equals(file.getId())) {
            throw new ResourceNotFoundException("Version not found");
        }

        int newVersionNumber = file.getCurrentVersion() + 1;
        String restoredContentType = target.getContentType() != null
                ? target.getContentType()
                : file.getContentType();

        FileVersion newVersion = new FileVersion();
        newVersion.setFile(file);
        newVersion.setVersionNumber(newVersionNumber);
        newVersion.setS3Key(target.getS3Key());
        newVersion.setS3VersionId(target.getS3VersionId());
        newVersion.setContentType(restoredContentType);
        newVersion.setSize(target.getSize());
        newVersion.setChecksum(target.getChecksum());
        fileVersionRepository.saveAndFlush(newVersion);

        file.setS3Key(target.getS3Key());
        file.setSize(target.getSize());
        file.setChecksum(target.getChecksum());
        file.setContentType(restoredContentType);
        file.setCurrentVersion(newVersionNumber);
        File saved = fileRepository.saveAndFlush(file);

        activityLogService.log(file.getOwner(), ActivityAction.VERSION_RESTORE,
                "Restored \"" + file.getOriginalName() + "\" to version " + target.getVersionNumber());

        return FileResponse.from(saved);
    }

    private File lockFile(Long fileId) {
        return fileRepository.findByIdForUpdate(fileId)
                .or(() -> fileRepository.findById(fileId))
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
    }
}
