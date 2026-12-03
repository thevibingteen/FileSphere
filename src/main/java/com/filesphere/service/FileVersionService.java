package com.filesphere.service;

import com.filesphere.dto.FileResponse;
import com.filesphere.dto.FileVersionResponse;
import com.filesphere.entity.ActivityAction;
import com.filesphere.entity.File;
import com.filesphere.entity.FileVersion;
import com.filesphere.entity.ProtectedOperation;
import com.filesphere.entity.SecurityEventCategory;
import com.filesphere.entity.User;
import com.filesphere.exception.DuplicateFileException;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ProtectiveModeActiveException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileVersionRepository;
import com.filesphere.repository.UserRepository;
import com.filesphere.util.FileUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Service
public class FileVersionService {

    private final FileRepository fileRepository;
    private final FileVersionRepository fileVersionRepository;
    private final UserRepository userRepository;
    private final FileService fileService;
    private final S3Service s3Service;
    private final ActivityLogService activityLogService;
    private final SecurityBehaviorEventPublisher behaviorEventPublisher;
    private final TransactionTemplate txTemplate;
    private final ProtectiveModeService protectiveModeService;
    private final IntegrityVerificationService verificationService;
    private final RecoveryService recoveryService;

    public FileVersionService(FileRepository fileRepository,
                               FileVersionRepository fileVersionRepository,
                               UserRepository userRepository,
                               FileService fileService,
                               S3Service s3Service,
                               ActivityLogService activityLogService) {
        this(fileRepository, fileVersionRepository, userRepository, fileService, s3Service,
                activityLogService, null, null, null, null, null);
    }

    public FileVersionService(FileRepository fileRepository,
                               FileVersionRepository fileVersionRepository,
                               UserRepository userRepository,
                               FileService fileService,
                               S3Service s3Service,
                               ActivityLogService activityLogService,
                               SecurityBehaviorEventPublisher behaviorEventPublisher,
                               PlatformTransactionManager transactionManager) {
        this(fileRepository, fileVersionRepository, userRepository, fileService, s3Service,
                activityLogService, behaviorEventPublisher, transactionManager, null, null, null);
    }

    public FileVersionService(FileRepository fileRepository,
                               FileVersionRepository fileVersionRepository,
                               UserRepository userRepository,
                               FileService fileService,
                               S3Service s3Service,
                               ActivityLogService activityLogService,
                               SecurityBehaviorEventPublisher behaviorEventPublisher,
                               PlatformTransactionManager transactionManager,
                               ProtectiveModeService protectiveModeService) {
        this(fileRepository, fileVersionRepository, userRepository, fileService, s3Service,
                activityLogService, behaviorEventPublisher, transactionManager, protectiveModeService, null, null);
    }

    @Autowired
    public FileVersionService(FileRepository fileRepository,
                               FileVersionRepository fileVersionRepository,
                               UserRepository userRepository,
                               FileService fileService,
                               S3Service s3Service,
                               ActivityLogService activityLogService,
                               SecurityBehaviorEventPublisher behaviorEventPublisher,
                               PlatformTransactionManager transactionManager,
                               ProtectiveModeService protectiveModeService,
                               IntegrityVerificationService verificationService,
                               RecoveryService recoveryService) {
        this.fileRepository = fileRepository;
        this.fileVersionRepository = fileVersionRepository;
        this.userRepository = userRepository;
        this.fileService = fileService;
        this.s3Service = s3Service;
        this.activityLogService = activityLogService;
        this.behaviorEventPublisher = behaviorEventPublisher;
        this.txTemplate = transactionManager != null ? new TransactionTemplate(transactionManager) : null;
        this.protectiveModeService = protectiveModeService;
        this.verificationService = verificationService;
        this.recoveryService = recoveryService;
    }

    public record VersionDownload(java.io.InputStream stream,
                                  String fileName,
                                  String contentType,
                                  long sizeBytes,
                                  int versionNumber) {
    }

    /**
     * Uploads new content for an EXISTING file using a pessimistic lock on the
     * File row (acquired before reading version state) and optimistic locking +
     * DB unique constraints to prevent duplicate version numbers under concurrency.
     */
    public FileResponse uploadNewVersion(Long fileId, Long actingUserId, MultipartFile multipartFile) {
        boolean outerTx = TransactionSynchronizationManager.isActualTransactionActive();
        fileService.validateUploadedFile(multipartFile);

        AtomicReference<SecurityBehaviorSignal> pendingSignal = new AtomicReference<>();
        AtomicReference<ProtectiveModeActiveException> blockedRef = new AtomicReference<>();
        AtomicReference<Long> blockedAccountRef = new AtomicReference<>();
        AtomicReference<Long> ownerIdRef = new AtomicReference<>();
        AtomicReference<Long> versionIdRef = new AtomicReference<>();

        FileResponse response = executeInTx(() -> {
            fileService.validateUploadedFile(multipartFile);
            lockFile(fileId);

            File file = fileService.getEditableFile(fileId, actingUserId);
            User owner = fileService.lockOwner(file.getOwner().getId());
            ownerIdRef.set(owner.getId());

            if (protectiveModeService != null) {
                var actorBlocked = protectiveModeService.checkInCurrentTxForUpdate(
                        actingUserId, ProtectedOperation.UPLOAD_NEW_VERSION, true);
                if (actorBlocked.isPresent()) {
                    blockedAccountRef.set(actingUserId);
                    blockedRef.set(actorBlocked.get());
                    return null;
                }
                if (!owner.getId().equals(actingUserId)) {
                    var ownerBlocked = protectiveModeService.checkInCurrentTxForUpdate(
                            owner.getId(), ProtectedOperation.UPLOAD_NEW_VERSION, false);
                    if (ownerBlocked.isPresent()) {
                        blockedAccountRef.set(owner.getId());
                        blockedRef.set(ownerBlocked.get());
                        return null;
                    }
                }
            }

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
            java.time.Instant now = java.time.Instant.now();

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
                version.setChecksumAlgorithm("SHA-256");
                version.setIntegrityStatus(com.filesphere.entity.IntegrityStatus.VERIFIED);
                version.setLastVerifiedAt(now);
                version.setIntegrityMessage("SHA-256 verified on version upload commit.");
                FileVersion savedVersion = fileVersionRepository.saveAndFlush(version);
                versionIdRef.set(savedVersion.getId());

                // Move the file's "current" pointer forward to this new content.
                file.setS3Key(newS3Key);
                file.setSize(multipartFile.getSize());
                file.setChecksum(checksum);
                file.setChecksumAlgorithm("SHA-256");
                file.setIntegrityStatus(com.filesphere.entity.IntegrityStatus.VERIFIED);
                file.setLastVerifiedAt(now);
                file.setIntegrityMessage("SHA-256 verified on version upload commit.");
                file.setContentType(normalizedContentType);
                file.setCurrentVersion(newVersionNumber);
                File saved = fileRepository.saveAndFlush(file);

                // Log under whoever actually performed the action (owner or editor).
                User actor = userRepository.findById(actingUserId)
                        .orElseThrow(() -> new ResourceNotFoundException("User not found"));
                activityLogService.log(actor, ActivityAction.UPLOAD,
                        "Uploaded a new version of \"" + file.getOriginalName() + "\" (v" + newVersionNumber + ")");
                if (behaviorEventPublisher != null) {
                    SecurityBehaviorSignal signal = behaviorEventPublisher.buildValidatedSignal(
                            "VERSION:FILE:" + saved.getId() + ":V" + newVersionNumber,
                            actor.getId(),
                            file.getOwner().getId(),
                            SecurityEventCategory.FILE_VERSION_CREATED_OR_MODIFIED,
                            saved.getId(),
                            saved.getSize() != null ? saved.getSize() : 0L,
                            false);
                    if (outerTx) {
                        behaviorEventPublisher.publishPreparedSignal(signal);
                    } else {
                        pendingSignal.set(signal);
                    }
                }

                return FileResponse.from(saved);
            } catch (RuntimeException ex) {
                if (!syncRegistered) {
                    fileService.safeDeleteObject(newS3Key);
                }
                throw ex;
            }
        });

        if (blockedRef.get() != null) {
            if (!outerTx && protectiveModeService != null) {
                protectiveModeService.recordBlockedOperationAttempt(
                        blockedAccountRef.get(), actingUserId, ProtectedOperation.UPLOAD_NEW_VERSION, fileId);
            }
            throw blockedRef.get();
        }

        if (!outerTx && pendingSignal.get() != null && behaviorEventPublisher != null) {
            behaviorEventPublisher.publishPreparedSignal(pendingSignal.get());
        }
        if (recoveryService != null && response != null && ownerIdRef.get() != null) {
            fileService.scheduleCheckpointEvaluation(
                    outerTx, ownerIdRef.get(), response.getId(), versionIdRef.get(), "VERSION_UPLOAD");
        }
        return response;
    }

    private <T> T executeInTx(java.util.function.Supplier<T> work) {
        if (txTemplate == null) {
            return work.get();
        }
        return txTemplate.execute(tx -> work.get());
    }

    @Transactional(readOnly = true)
    public List<FileVersionResponse> listVersions(Long fileId, Long ownerId) {
        fileService.getOwnedFile(fileId, ownerId); // ownership check
        return fileVersionRepository.findByFileIdOrderByVersionNumberDesc(fileId).stream()
                .map(FileVersionResponse::from)
                .collect(Collectors.toList());
    }

    public VersionDownload downloadVersion(Long fileId, Long versionId, Long actingUserId) {
        record PrepDownload(File file, FileVersion version) {}
        PrepDownload prep = executeInTx(() -> {
            File accessible = fileService.getAccessibleFile(fileId, actingUserId);
            FileVersion target = fileVersionRepository.findById(versionId)
                    .orElseThrow(() -> new ResourceNotFoundException("Version not found"));
            if (!target.getFile().getId().equals(accessible.getId())) {
                throw new ResourceNotFoundException("Version not found");
            }
            if (verificationService != null) {
                verificationService.assertReadableForDownload(accessible, target);
            }
            userRepository.findById(actingUserId)
                    .orElseThrow(() -> new ResourceNotFoundException("User not found"));
            return new PrepDownload(accessible, target);
        });

        java.io.InputStream stream = (verificationService != null)
                ? verificationService.openVerifyingDownloadStream(prep.file(), prep.version(), actingUserId, "VERSION_DOWNLOAD")
                : s3Service.getObjectStream(prep.version().getS3Key());

        try {
            executeInTx(() -> {
                User actor = userRepository.findById(actingUserId)
                        .orElseThrow(() -> new ResourceNotFoundException("User not found"));
                activityLogService.log(actor, ActivityAction.DOWNLOAD,
                        "Downloaded \"" + prep.file().getOriginalName() + "\" (v" + prep.version().getVersionNumber() + ")");
                return null;
            });
            long size = prep.version().getSize() != null ? prep.version().getSize() : 0L;
            String ct = prep.version().getContentType() != null ? prep.version().getContentType() : prep.file().getContentType();
            return new VersionDownload(stream, prep.file().getOriginalName(), ct, size, prep.version().getVersionNumber());
        } catch (RuntimeException ex) {
            try { stream.close(); } catch (Exception ignored) {}
            throw ex;
        }
    }

    /**
     * Restoring creates a BRAND NEW version whose content and contentType match
     * the target historical version, after streaming SHA-256 verification.
     */
    public FileResponse restoreVersion(Long fileId, Long ownerId, Long versionId) {
        record RestoreTargetSnapshot(File file, FileVersion version) {}
        RestoreTargetSnapshot snapshot = executeInTx(() -> {
            File file = fileService.getOwnedFile(fileId, ownerId);
            FileVersion target = fileVersionRepository.findById(versionId)
                    .orElseThrow(() -> new ResourceNotFoundException("Version not found"));
            if (!target.getFile().getId().equals(file.getId())) {
                throw new ResourceNotFoundException("Version not found");
            }
            if (target.getIntegrityStatus() == com.filesphere.entity.IntegrityStatus.CORRUPTED) {
                throw com.filesphere.exception.IntegrityViolationException.corrupted(
                        "Version v" + target.getVersionNumber() + " of \"" + file.getOriginalName()
                                + "\" is marked CORRUPTED and cannot be restored.",
                        com.filesphere.entity.IntegrityFailureReason.CHECKSUM_MISMATCH,
                        file.getId(), null, target.getChecksum(), null);
            }
            return new RestoreTargetSnapshot(file, target);
        });

        if (verificationService != null) {
            verificationService.verifyVersionBeforeRestore(snapshot.file(), snapshot.version(), ownerId);
        }

        return executeInTx(() -> {
            lockFile(fileId);
            File file = fileService.getOwnedFile(fileId, ownerId);
            FileVersion target = fileVersionRepository.findById(versionId)
                    .orElseThrow(() -> new ResourceNotFoundException("Version not found"));
            if (!target.getFile().getId().equals(file.getId())) {
                throw new ResourceNotFoundException("Version not found");
            }

            java.time.Instant now = java.time.Instant.now();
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
            newVersion.setChecksumAlgorithm("SHA-256");
            newVersion.setIntegrityStatus(com.filesphere.entity.IntegrityStatus.VERIFIED);
            newVersion.setLastVerifiedAt(now);
            newVersion.setIntegrityMessage("Restored cleanly from verified v" + target.getVersionNumber());
            fileVersionRepository.saveAndFlush(newVersion);

            file.setS3Key(target.getS3Key());
            file.setSize(target.getSize());
            file.setChecksum(target.getChecksum());
            file.setChecksumAlgorithm("SHA-256");
            file.setIntegrityStatus(com.filesphere.entity.IntegrityStatus.VERIFIED);
            file.setLastVerifiedAt(now);
            file.setIntegrityMessage("Restored cleanly from verified v" + target.getVersionNumber());
            file.setContentType(restoredContentType);
            file.setCurrentVersion(newVersionNumber);
            File saved = fileRepository.saveAndFlush(file);

            activityLogService.log(file.getOwner(), ActivityAction.VERSION_RESTORE,
                    "Restored \"" + file.getOriginalName() + "\" to version " + target.getVersionNumber());

            return FileResponse.from(saved);
        });
    }

    private File lockFile(Long fileId) {
        return fileRepository.findByIdForUpdate(fileId)
                .or(() -> fileRepository.findById(fileId))
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
    }
}
