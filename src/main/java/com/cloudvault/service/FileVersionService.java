package com.cloudvault.service;

import com.cloudvault.dto.FileResponse;
import com.cloudvault.dto.FileVersionResponse;
import com.cloudvault.entity.ActivityAction;
import com.cloudvault.entity.File;
import com.cloudvault.entity.FileVersion;
import com.cloudvault.entity.User;
import com.cloudvault.exception.DuplicateFileException;
import com.cloudvault.exception.InvalidRequestException;
import com.cloudvault.exception.ResourceNotFoundException;
import com.cloudvault.repository.FileRepository;
import com.cloudvault.repository.FileVersionRepository;
import com.cloudvault.repository.UserRepository;
import com.cloudvault.util.FileUtils;
import org.springframework.stereotype.Service;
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
     * Uploads new content for an EXISTING file. This does NOT overwrite
     * anything: the new content gets its own fresh S3 key and its own
     * FileVersion row. The File's "current" pointer (s3Key/size/checksum)
     * moves forward to the new content, but the old content stays fully
     * intact and downloadable via its own version entry.
     */
    public FileResponse uploadNewVersion(Long fileId, Long actingUserId, MultipartFile multipartFile) {
        File file = fileService.getEditableFile(fileId, actingUserId);
        fileService.validateUploadedFile(multipartFile);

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

        String safeName = FileUtils.sanitizeFilename(multipartFile.getOriginalFilename());
        Long folderId = (file.getFolder() != null) ? file.getFolder().getId() : null;
        // IMPORTANT: the S3 key must live under the FILE OWNER's path, not
        // whoever is currently uploading (an Editor may be a different
        // user than the owner). Otherwise an editor's upload would end up
        // filed under the editor's own S3 namespace instead of the file's.
        String newS3Key = FileUtils.buildS3Key(file.getOwner().getId(), folderId, safeName);

        String s3VersionId = s3Service.uploadObject(newS3Key, content, multipartFile.getContentType());

        int newVersionNumber = file.getCurrentVersion() + 1;

        FileVersion version = new FileVersion();
        version.setFile(file);
        version.setVersionNumber(newVersionNumber);
        version.setS3Key(newS3Key);
        version.setS3VersionId(s3VersionId);
        version.setSize(multipartFile.getSize());
        version.setChecksum(checksum);
        fileVersionRepository.save(version);

        // Move the file's "current" pointer forward to this new content.
        file.setS3Key(newS3Key);
        file.setSize(multipartFile.getSize());
        file.setChecksum(checksum);
        file.setContentType(multipartFile.getContentType());
        file.setCurrentVersion(newVersionNumber);
        File saved = fileRepository.save(file);

        // Log under whoever actually performed the action (owner or
        // editor), not always the owner -- same principle as downloads.
        User actor = userRepository.findById(actingUserId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        activityLogService.log(actor, ActivityAction.UPLOAD,
                "Uploaded a new version of \"" + file.getOriginalName() + "\" (v" + newVersionNumber + ")");

        return FileResponse.from(saved);
    }

    public List<FileVersionResponse> listVersions(Long fileId, Long ownerId) {
        fileService.getOwnedFile(fileId, ownerId); // ownership check
        return fileVersionRepository.findByFileIdOrderByVersionNumberDesc(fileId).stream()
                .map(FileVersionResponse::from)
                .collect(Collectors.toList());
    }

    /**
     * Restoring does NOT delete anything or rewrite history. It creates a
     * BRAND NEW version whose content matches the old one -- the same
     * idea as `git revert`. This means the version list only ever grows
     * forward, and you can always see exactly what happened and when,
     * including every restore.
     */
    public FileResponse restoreVersion(Long fileId, Long ownerId, Long versionId) {
        File file = fileService.getOwnedFile(fileId, ownerId);

        FileVersion target = fileVersionRepository.findById(versionId)
                .orElseThrow(() -> new ResourceNotFoundException("Version not found"));

        if (!target.getFile().getId().equals(file.getId())) {
            // Prevents restoring a version that belongs to a DIFFERENT
            // file just by guessing/incrementing a versionId in the URL.
            throw new ResourceNotFoundException("Version not found");
        }

        int newVersionNumber = file.getCurrentVersion() + 1;

        FileVersion newVersion = new FileVersion();
        newVersion.setFile(file);
        newVersion.setVersionNumber(newVersionNumber);
        newVersion.setS3Key(target.getS3Key());
        newVersion.setS3VersionId(target.getS3VersionId());
        newVersion.setSize(target.getSize());
        newVersion.setChecksum(target.getChecksum());
        fileVersionRepository.save(newVersion);

        file.setS3Key(target.getS3Key());
        file.setSize(target.getSize());
        file.setChecksum(target.getChecksum());
        file.setCurrentVersion(newVersionNumber);
        File saved = fileRepository.save(file);

        activityLogService.log(file.getOwner(), ActivityAction.VERSION_RESTORE,
                "Restored \"" + file.getOriginalName() + "\" to version " + target.getVersionNumber());

        return FileResponse.from(saved);
    }
}
