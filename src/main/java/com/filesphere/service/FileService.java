package com.filesphere.service;

import com.filesphere.dto.FileResponse;
import com.filesphere.entity.ActivityAction;
import com.filesphere.entity.FileShare;
import com.filesphere.entity.FileVersion;
import com.filesphere.entity.Folder;
import com.filesphere.entity.MultipartUploadSession;
import com.filesphere.entity.MultipartUploadStatus;
import com.filesphere.entity.ProtectedOperation;
import com.filesphere.entity.SecurityEventCategory;
import com.filesphere.entity.SharePermission;
import com.filesphere.entity.ShareType;
import com.filesphere.entity.User;
import com.filesphere.exception.DuplicateFileException;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ProtectiveModeActiveException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.exception.StorageException;
import com.filesphere.exception.StorageQuotaExceededException;
import com.filesphere.exception.UnauthorizedActionException;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileShareRepository;
import com.filesphere.repository.FileVersionRepository;
import com.filesphere.repository.FolderRepository;
import com.filesphere.repository.MultipartUploadPartRepository;
import com.filesphere.repository.MultipartUploadSessionRepository;
import com.filesphere.repository.UserRepository;
import com.filesphere.util.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Service
public class FileService {

    private static final Logger log = LoggerFactory.getLogger(FileService.class);

    private final FileRepository fileRepository;
    private final FileVersionRepository fileVersionRepository;
    private final FolderRepository folderRepository;
    private final UserRepository userRepository;
    private final FileShareRepository fileShareRepository;
    private final S3Service s3Service;
    private final ActivityLogService activityLogService;
    private final MultipartUploadSessionRepository multipartUploadSessionRepository;
    private final MultipartUploadPartRepository multipartUploadPartRepository;
    private final SecurityBehaviorEventPublisher behaviorEventPublisher;
    private final TransactionTemplate txTemplate;
    private final ProtectiveModeService protectiveModeService;
    private final IntegrityVerificationService verificationService;
    private final RecoveryService recoveryService;

    @Value("${app.upload.max-file-size-mb:25}")
    private long maxFileSizeMb = 25L;

    @Value("${app.upload.multipart-max-file-size-bytes:5368709120}")
    private long maxMultipartFileSizeBytes = 5L * 1024 * 1024 * 1024;

    @Value("${app.upload.allowed-extensions:pdf,doc,docx,txt,jpg,jpeg,png,zip,mkv,mp4,mov,avi,webm}")
    private String allowedExtensionsRaw = "pdf,doc,docx,txt,jpg,jpeg,png,zip,mkv,mp4,mov,avi,webm";

    public FileService(FileRepository fileRepository,
                        FileVersionRepository fileVersionRepository,
                        FolderRepository folderRepository,
                        UserRepository userRepository,
                        FileShareRepository fileShareRepository,
                        S3Service s3Service,
                        ActivityLogService activityLogService) {
        this(fileRepository, fileVersionRepository, folderRepository, userRepository,
                fileShareRepository, s3Service, activityLogService, null, null, null, null, null, null, null);
    }

    public FileService(FileRepository fileRepository,
                        FileVersionRepository fileVersionRepository,
                        FolderRepository folderRepository,
                        UserRepository userRepository,
                        FileShareRepository fileShareRepository,
                        S3Service s3Service,
                        ActivityLogService activityLogService,
                        MultipartUploadSessionRepository multipartUploadSessionRepository,
                        MultipartUploadPartRepository multipartUploadPartRepository) {
        this(fileRepository, fileVersionRepository, folderRepository, userRepository,
                fileShareRepository, s3Service, activityLogService,
                multipartUploadSessionRepository, multipartUploadPartRepository, null, null, null, null, null);
    }

    public FileService(FileRepository fileRepository,
                        FileVersionRepository fileVersionRepository,
                        FolderRepository folderRepository,
                        UserRepository userRepository,
                        FileShareRepository fileShareRepository,
                        S3Service s3Service,
                        ActivityLogService activityLogService,
                        MultipartUploadSessionRepository multipartUploadSessionRepository,
                        MultipartUploadPartRepository multipartUploadPartRepository,
                        SecurityBehaviorEventPublisher behaviorEventPublisher,
                        PlatformTransactionManager transactionManager) {
        this(fileRepository, fileVersionRepository, folderRepository, userRepository,
                fileShareRepository, s3Service, activityLogService,
                multipartUploadSessionRepository, multipartUploadPartRepository,
                behaviorEventPublisher, transactionManager, null, null, null);
    }

    public FileService(FileRepository fileRepository,
                        FileVersionRepository fileVersionRepository,
                        FolderRepository folderRepository,
                        UserRepository userRepository,
                        FileShareRepository fileShareRepository,
                        S3Service s3Service,
                        ActivityLogService activityLogService,
                        MultipartUploadSessionRepository multipartUploadSessionRepository,
                        MultipartUploadPartRepository multipartUploadPartRepository,
                        SecurityBehaviorEventPublisher behaviorEventPublisher,
                        PlatformTransactionManager transactionManager,
                        ProtectiveModeService protectiveModeService) {
        this(fileRepository, fileVersionRepository, folderRepository, userRepository,
                fileShareRepository, s3Service, activityLogService,
                multipartUploadSessionRepository, multipartUploadPartRepository,
                behaviorEventPublisher, transactionManager, protectiveModeService, null, null);
    }

    @Autowired
    public FileService(FileRepository fileRepository,
                        FileVersionRepository fileVersionRepository,
                        FolderRepository folderRepository,
                        UserRepository userRepository,
                        FileShareRepository fileShareRepository,
                        S3Service s3Service,
                        ActivityLogService activityLogService,
                        MultipartUploadSessionRepository multipartUploadSessionRepository,
                        MultipartUploadPartRepository multipartUploadPartRepository,
                        SecurityBehaviorEventPublisher behaviorEventPublisher,
                        PlatformTransactionManager transactionManager,
                        ProtectiveModeService protectiveModeService,
                        IntegrityVerificationService verificationService,
                        RecoveryService recoveryService) {
        this.fileRepository = fileRepository;
        this.fileVersionRepository = fileVersionRepository;
        this.folderRepository = folderRepository;
        this.userRepository = userRepository;
        this.fileShareRepository = fileShareRepository;
        this.s3Service = s3Service;
        this.activityLogService = activityLogService;
        this.multipartUploadSessionRepository = multipartUploadSessionRepository;
        this.multipartUploadPartRepository = multipartUploadPartRepository;
        this.behaviorEventPublisher = behaviorEventPublisher;
        this.txTemplate = transactionManager != null ? new TransactionTemplate(transactionManager) : null;
        this.protectiveModeService = protectiveModeService;
        this.verificationService = verificationService;
        this.recoveryService = recoveryService;
    }

    public FileResponse uploadFile(Long ownerId, MultipartFile multipartFile, Long folderId) {
        boolean outerTx = TransactionSynchronizationManager.isActualTransactionActive();

        AtomicReference<SecurityBehaviorSignal> pendingSignal = new AtomicReference<>();
        AtomicReference<ProtectiveModeActiveException> blockedRef = new AtomicReference<>();
        AtomicReference<Long> versionIdRef = new AtomicReference<>();

        FileResponse response = executeInTx(() -> {
            User owner = lockOwner(ownerId);

            if (protectiveModeService != null) {
                var blocked = protectiveModeService.checkInCurrentTxForUpdate(
                        ownerId, ProtectedOperation.NEW_FILE_UPLOAD, true);
                if (blocked.isPresent()) {
                    blockedRef.set(blocked.get());
                    return null;
                }
            }

            Folder folder = null;
            if (folderId != null) {
                // Ownership-checked active folder lookup -- a user can't upload into
                // someone else's folder or a deleted folder.
                folder = folderRepository.findByIdAndOwnerIdAndDeletedFalse(folderId, ownerId)
                        .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
            }

            validateUploadedFile(multipartFile);

            byte[] content;
            try {
                content = multipartFile.getBytes();
            } catch (IOException e) {
                throw new InvalidRequestException("Could not read the uploaded file. Please try again.");
            }

            String checksum = FileUtils.sha256Hex(content);

            // DUPLICATE DETECTION: compare the SHA-256 hash against this
            // user's other active files before uploading to storage.
            fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(ownerId, checksum)
                    .ifPresent(existing -> {
                        throw new DuplicateFileException("This file already exists.");
                    });

            assertWithinQuota(owner, multipartFile.getSize());

            String safeName = FileUtils.sanitizeFilename(multipartFile.getOriginalFilename());
            String s3Key = FileUtils.buildS3Key(ownerId, folderId, safeName);
            String normalizedContentType = FileUtils.resolveSafeContentType(
                    multipartFile.getOriginalFilename(), multipartFile.getContentType());

            String s3VersionId = s3Service.uploadObject(s3Key, content, normalizedContentType);
            boolean syncRegistered = registerRollbackDelete(s3Key);
            java.time.Instant now = java.time.Instant.now();

            try {
                com.filesphere.entity.File file = new com.filesphere.entity.File();
                file.setOriginalName(FileUtils.cleanDisplayName(multipartFile.getOriginalFilename()));
                file.setS3Key(s3Key);
                file.setContentType(normalizedContentType);
                file.setSize(multipartFile.getSize());
                file.setChecksum(checksum);
                file.setChecksumAlgorithm("SHA-256");
                file.setIntegrityStatus(com.filesphere.entity.IntegrityStatus.VERIFIED);
                file.setLastVerifiedAt(now);
                file.setIntegrityMessage("SHA-256 verified on upload commit.");
                file.setOwner(owner);
                file.setFolder(folder);
                file.setCurrentVersion(1);

                com.filesphere.entity.File saved = fileRepository.save(file);

                // Every file's history starts with a version 1 row.
                FileVersion firstVersion = new FileVersion();
                firstVersion.setFile(saved);
                firstVersion.setVersionNumber(1);
                firstVersion.setS3Key(s3Key);
                firstVersion.setS3VersionId(s3VersionId);
                firstVersion.setContentType(normalizedContentType);
                firstVersion.setSize(saved.getSize());
                firstVersion.setChecksum(checksum);
                firstVersion.setChecksumAlgorithm("SHA-256");
                firstVersion.setIntegrityStatus(com.filesphere.entity.IntegrityStatus.VERIFIED);
                firstVersion.setLastVerifiedAt(now);
                firstVersion.setIntegrityMessage("SHA-256 verified on upload commit.");
                FileVersion savedVersion = fileVersionRepository.saveAndFlush(firstVersion);
                versionIdRef.set(savedVersion.getId());

                activityLogService.log(owner, ActivityAction.UPLOAD, "Uploaded " + saved.getOriginalName());
                recordSignalForDispatch(
                        outerTx,
                        pendingSignal,
                        "UPLOAD:FILE:" + saved.getId(),
                        owner.getId(),
                        owner.getId(),
                        SecurityEventCategory.FILE_UPLOAD_COMPLETED,
                        saved.getId(),
                        saved.getSize() != null ? saved.getSize() : 0L);

                return FileResponse.from(saved);
            } catch (RuntimeException ex) {
                if (!syncRegistered) {
                    safeDeleteObject(s3Key);
                }
                throw ex;
            }
        });

        if (blockedRef.get() != null) {
            if (!outerTx && protectiveModeService != null) {
                protectiveModeService.recordBlockedOperationAttempt(
                        ownerId, ownerId, ProtectedOperation.NEW_FILE_UPLOAD, folderId);
            }
            throw blockedRef.get();
        }

        dispatchOutsideTx(outerTx, pendingSignal);
        scheduleCheckpointEvaluation(outerTx, ownerId, response != null ? response.getId() : null, versionIdRef.get(), "DIRECT_UPLOAD");
        return response;
    }

    /**
     * Lists files for the dashboard/browser.
     *  - If "search" is provided, we search the user's ENTIRE drive by
     *    filename (ignoring folderId).
     *  - Otherwise we list exactly one folder level: root (folderId=null)
     *    or a specific active folder's direct contents.
     *  - "type" filters by file category/extension after that.
     *  - "sortBy"/"sortDir" control ordering.
     */
    @Transactional(readOnly = true)
    public List<FileResponse> listFiles(Long ownerId, Long folderId, String search,
                                         String type, String sortBy, String sortDir) {
        List<com.filesphere.entity.File> files;

        if (search != null && !search.isBlank()) {
            files = fileRepository.findByOwnerIdAndDeletedFalseAndOriginalNameContainingIgnoreCase(ownerId, search.trim());
        } else if (folderId != null) {
            folderRepository.findByIdAndOwnerIdAndDeletedFalse(folderId, ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
            files = fileRepository.findByOwnerIdAndFolderIdAndDeletedFalse(ownerId, folderId);
        } else {
            files = fileRepository.findByOwnerIdAndFolderIsNullAndDeletedFalse(ownerId);
        }

        if (type != null && !type.isBlank()) {
            Set<String> matchExtensions = resolveTypeToExtensions(type);
            files = files.stream()
                    .filter(f -> matchExtensions.contains(FileUtils.extractExtension(f.getOriginalName())))
                    .collect(Collectors.toList());
        }

        Comparator<com.filesphere.entity.File> comparator = buildComparator(sortBy);
        if ("asc".equalsIgnoreCase(sortDir)) {
            files.sort(comparator);
        } else {
            files.sort(comparator.reversed());
        }

        return files.stream().map(FileResponse::from).collect(Collectors.toList());
    }

    /** Maps a friendly category name to the real file extensions it covers. */
    private Set<String> resolveTypeToExtensions(String type) {
        switch (type.toLowerCase()) {
            case "image":
            case "images":
                return Set.of("jpg", "jpeg", "png");
            case "document":
            case "documents":
                return Set.of("pdf", "doc", "docx", "txt");
            case "archive":
            case "archives":
                return Set.of("zip");
            case "video":
            case "videos":
                return Set.of("mkv", "mp4", "mov", "avi", "webm");
            default:
                // Not a known category -- treat it as an exact extension, e.g. "pdf"
                return Set.of(type.toLowerCase());
        }
    }

    private Comparator<com.filesphere.entity.File> buildComparator(String sortBy) {
        String key = (sortBy == null) ? "date" : sortBy.toLowerCase();
        switch (key) {
            case "name":
                return Comparator.comparing(f -> f.getOriginalName().toLowerCase());
            case "size":
                return Comparator.comparing(com.filesphere.entity.File::getSize);
            case "date":
            default:
                return Comparator.comparing(com.filesphere.entity.File::getCreatedAt);
        }
    }

    @Transactional
    public FileResponse moveFile(Long fileId, Long ownerId, Long newFolderId) {
        com.filesphere.entity.File file = getOwnedFile(fileId, ownerId);

        Folder folder = null;
        if (newFolderId != null) {
            folder = folderRepository.findByIdAndOwnerIdAndDeletedFalse(newFolderId, ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
        }

        file.setFolder(folder);
        com.filesphere.entity.File saved = fileRepository.save(file);

        activityLogService.log(file.getOwner(), ActivityAction.FILE_MOVE, "Moved " + file.getOriginalName());
        return FileResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public FileResponse getFileMetadata(Long fileId, Long requestingUserId) {
        return FileResponse.from(getAccessibleFile(fileId, requestingUserId));
    }

    /**
     * Fetches a file ONLY if it belongs to the given owner and is NOT in Trash.
     */
    @Transactional(readOnly = true)
    public com.filesphere.entity.File getOwnedFile(Long fileId, Long ownerId) {
        com.filesphere.entity.File file = fileRepository.findByIdAndOwnerId(fileId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
        if (file.isDeleted()) {
            throw new ResourceNotFoundException("File not found");
        }
        return file;
    }

    /**
     * Fetches a file for VIEWING/DOWNLOADING purposes, allowing either the owner
     * or someone with an active USER-type share.
     */
    @Transactional(readOnly = true)
    public com.filesphere.entity.File getAccessibleFile(Long fileId, Long requestingUserId) {
        com.filesphere.entity.File file = fileRepository.findById(fileId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));

        if (file.isDeleted()) {
            throw new ResourceNotFoundException("File not found");
        }

        boolean isOwner = file.getOwner().getId().equals(requestingUserId);
        if (isOwner) {
            return file;
        }

        LocalDateTime now = LocalDateTime.now();
        boolean hasActiveShare = fileShareRepository.findByFileIdAndRevokedFalse(fileId).stream()
                .anyMatch(share -> share.getShareType() == ShareType.USER
                        && share.getSharedWith() != null
                        && share.getSharedWith().getId().equals(requestingUserId)
                        && (share.getExpiresAt() == null || share.getExpiresAt().isAfter(now)));

        if (!hasActiveShare) {
            throw new ResourceNotFoundException("File not found");
        }
        return file;
    }

    /**
     * Fetches a file for UPLOADING A NEW VERSION: allowed for the owner, or
     * an active EDITOR share.
     */
    @Transactional(readOnly = true)
    public com.filesphere.entity.File getEditableFile(Long fileId, Long userId) {
        com.filesphere.entity.File file = fileRepository.findById(fileId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
        if (file.isDeleted()) {
            throw new ResourceNotFoundException("File not found");
        }
        if (file.getOwner().getId().equals(userId)) {
            return file;
        }

        LocalDateTime now = LocalDateTime.now();
        Optional<FileShare> share = fileShareRepository.findByFileIdAndRevokedFalse(fileId).stream()
                .filter(s -> s.getShareType() == ShareType.USER
                        && s.getSharedWith() != null
                        && s.getSharedWith().getId().equals(userId)
                        && (s.getExpiresAt() == null || s.getExpiresAt().isAfter(now)))
                .findFirst();

        if (share.isEmpty()) {
            throw new ResourceNotFoundException("File not found");
        }
        if (share.get().getPermission() != SharePermission.EDITOR) {
            throw new UnauthorizedActionException("You have view-only access to this file.");
        }
        return file;
    }

    public InputStream downloadFile(Long fileId, Long requestingUserId) {
        com.filesphere.entity.File file = executeInTx(() -> {
            com.filesphere.entity.File accessible = getAccessibleFile(fileId, requestingUserId);
            if (verificationService != null) {
                verificationService.assertReadableForDownload(accessible, null);
            }
            if (accessible.getOwner() != null) {
                accessible.getOwner().getId();
            }
            userRepository.findById(requestingUserId)
                    .orElseThrow(() -> new ResourceNotFoundException("User not found"));
            return accessible;
        });

        InputStream stream = (verificationService != null)
                ? verificationService.openVerifyingDownloadStream(file, null, requestingUserId, "DOWNLOAD")
                : s3Service.getObjectStream(file.getS3Key());

        try {
            executeInTx(() -> {
                User actor = userRepository.findById(requestingUserId)
                        .orElseThrow(() -> new ResourceNotFoundException("User not found"));
                activityLogService.log(actor, ActivityAction.DOWNLOAD, "Downloaded " + file.getOriginalName());
                return null;
            });
            return stream;
        } catch (RuntimeException ex) {
            try { stream.close(); } catch (Exception ignored) {}
            throw ex;
        }
    }

    public void trashFile(Long fileId, Long ownerId) {
        boolean outerTx = TransactionSynchronizationManager.isActualTransactionActive();

        AtomicReference<SecurityBehaviorSignal> pendingSignal = new AtomicReference<>();
        AtomicReference<ProtectiveModeActiveException> blockedRef = new AtomicReference<>();

        executeInTx(() -> {
            com.filesphere.entity.File file = getOwnedFile(fileId, ownerId);
            if (protectiveModeService != null) {
                var blocked = protectiveModeService.checkInCurrentTxForUpdate(
                        ownerId, ProtectedOperation.MOVE_TO_TRASH, true);
                if (blocked.isPresent()) {
                    blockedRef.set(blocked.get());
                    return null;
                }
            }
            long optVersion = file.getOptLockVersion() != null ? file.getOptLockVersion() : 0L;
            long size = file.getSize() != null ? file.getSize() : 0L;

            file.setDeleted(true);
            file.setDeletedAt(LocalDateTime.now());
            fileRepository.save(file);

            if (recoveryService != null) {
                recoveryService.markSourceFileDeletedState(ownerId, file.getId(), true);
            }

            activityLogService.log(file.getOwner(), ActivityAction.DELETE, "Moved " + file.getOriginalName() + " to Trash");
            recordSignalForDispatch(
                    outerTx,
                    pendingSignal,
                    "TRASH:FILE:" + file.getId() + ":V" + optVersion,
                    ownerId,
                    file.getOwner().getId(),
                    SecurityEventCategory.FILE_DELETED_OR_TRASHED,
                    file.getId(),
                    size);
            return null;
        });

        if (blockedRef.get() != null) {
            if (!outerTx && protectiveModeService != null) {
                protectiveModeService.recordBlockedOperationAttempt(
                        ownerId, ownerId, ProtectedOperation.MOVE_TO_TRASH, fileId);
            }
            throw blockedRef.get();
        }

        dispatchOutsideTx(outerTx, pendingSignal);
    }

    @Transactional(readOnly = true)
    public List<FileResponse> listTrash(Long ownerId) {
        return fileRepository.findByOwnerIdAndDeletedTrue(ownerId).stream()
                .map(FileResponse::from)
                .collect(Collectors.toList());
    }

    @Transactional
    public FileResponse restoreFile(Long fileId, Long ownerId) {
        lockOwner(ownerId);
        com.filesphere.entity.File file = getOwnedFileAnyState(fileId, ownerId);

        if (!file.isDeleted()) {
            throw new InvalidRequestException("This file is not in Trash.");
        }

        fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(ownerId, file.getChecksum())
                .ifPresent(existing -> {
                    throw new DuplicateFileException("An identical active file already exists.");
                });

        if (file.getFolder() != null && file.getFolder().isDeleted()) {
            file.setFolder(null);
        }

        file.setDeleted(false);
        file.setDeletedAt(null);
        com.filesphere.entity.File saved = fileRepository.save(file);

        if (recoveryService != null) {
            recoveryService.markSourceFileDeletedState(ownerId, saved.getId(), false);
        }

        activityLogService.log(file.getOwner(), ActivityAction.RESTORE, "Restored " + file.getOriginalName() + " from Trash");
        return FileResponse.from(saved);
    }

    /**
     * Permanently deletes a trashed file: removes sharing records, version history,
     * and the file row inside the database transaction, then deletes stored
     * objects after commit ONLY when they are not protected by retained recovery checkpoints.
     */
    public void permanentlyDeleteFile(Long fileId, Long ownerId) {
        boolean outerTx = TransactionSynchronizationManager.isActualTransactionActive();

        AtomicReference<SecurityBehaviorSignal> pendingSignal = new AtomicReference<>();
        AtomicReference<ProtectiveModeActiveException> blockedRef = new AtomicReference<>();

        executeInTx(() -> {
            com.filesphere.entity.File file = getOwnedFileAnyState(fileId, ownerId);

            if (protectiveModeService != null) {
                var blocked = protectiveModeService.checkInCurrentTxForUpdate(
                        ownerId, ProtectedOperation.PERMANENT_DELETE, true);
                if (blocked.isPresent()) {
                    blockedRef.set(blocked.get());
                    return null;
                }
            }

            if (!file.isDeleted()) {
                throw new InvalidRequestException("Move the file to Trash before permanently deleting it.");
            }

            List<FileVersion> versions = fileVersionRepository.findByFileIdOrderByVersionNumberDesc(fileId);
            List<FileShare> shares = fileShareRepository.findByFileId(fileId);

            Set<String> allS3Keys = new HashSet<>();
            allS3Keys.add(file.getS3Key());
            versions.forEach(v -> allS3Keys.add(v.getS3Key()));

            User owner = file.getOwner();
            String originalName = file.getOriginalName();
            long deletedFileSize = file.getSize() != null ? file.getSize() : 0L;

            if (recoveryService != null) {
                recoveryService.markSourceFileDeletedState(ownerId, fileId, true);
            }

            if (multipartUploadSessionRepository != null) {
                List<MultipartUploadSession> targetSessions = multipartUploadSessionRepository.findByTargetFileId(fileId);
                for (MultipartUploadSession session : targetSessions) {
                    if (session.isReservedBytesActive()
                            && (session.getStatus() == MultipartUploadStatus.INITIATED
                                || session.getStatus() == MultipartUploadStatus.IN_PROGRESS)) {
                        allS3Keys.add(session.getS3Key());
                        try {
                            s3Service.abortMultipartUpload(session.getS3Key(), session.getS3UploadId());
                        } catch (RuntimeException ex) {
                            log.warn("Failed to abort in-progress version upload {} during file permanent deletion",
                                    session.getSessionId(), ex);
                        }
                        session.setStatus(MultipartUploadStatus.ABORTED);
                        session.setReservedBytesActive(false);
                    }
                    if (multipartUploadPartRepository != null) {
                        multipartUploadPartRepository.deleteBySessionId(session.getId());
                    }
                    multipartUploadSessionRepository.delete(session);
                }
            }
            if (!shares.isEmpty()) {
                fileShareRepository.deleteAll(shares);
            }
            if (!versions.isEmpty()) {
                fileVersionRepository.deleteAll(versions);
            }
            fileRepository.delete(file);
            fileRepository.flush();

            activityLogService.log(owner, ActivityAction.PERMANENT_DELETE, "Permanently deleted " + originalName);
            recordSignalForDispatch(
                    outerTx,
                    pendingSignal,
                    "PERM_DELETE:FILE:" + fileId,
                    ownerId,
                    owner.getId(),
                    SecurityEventCategory.FILE_DELETED_OR_TRASHED,
                    fileId,
                    deletedFileSize);

            Collection<String> keysToDelete = (recoveryService != null)
                    ? recoveryService.filterDeletableStorageKeys(allS3Keys)
                    : allS3Keys;
            if (!keysToDelete.isEmpty()) {
                deleteObjectsAfterCommit(keysToDelete);
            }
            return null;
        });

        if (blockedRef.get() != null) {
            if (!outerTx && protectiveModeService != null) {
                protectiveModeService.recordBlockedOperationAttempt(
                        ownerId, ownerId, ProtectedOperation.PERMANENT_DELETE, fileId);
            }
            throw blockedRef.get();
        }

        dispatchOutsideTx(outerTx, pendingSignal);
    }

    private com.filesphere.entity.File getOwnedFileAnyState(Long fileId, Long ownerId) {
        return fileRepository.findByIdAndOwnerId(fileId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
    }

    User lockOwner(Long ownerId) {
        return userRepository.findByIdForUpdate(ownerId)
                .or(() -> userRepository.findById(ownerId))
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
    }

    public void assertWithinQuota(User owner, long additionalBytes) {
        long retainedUsed = fileRepository.sumRetainedBytesByOwner(owner.getId());
        long reservedUsed = (multipartUploadSessionRepository != null)
                ? multipartUploadSessionRepository.sumActiveReservedBytesByOwner(owner.getId(), LocalDateTime.now())
                : 0L;
        long currentUsed = retainedUsed + reservedUsed;
        long quota = owner.getStorageQuotaBytes();
        if (currentUsed > quota || additionalBytes > quota - currentUsed) {
            throw new StorageQuotaExceededException(
                    "Storage quota exceeded. Wait for active uploads or permanently delete unused files to free space.");
        }
    }

    public List<String> getAllowedExtensionsList() {
        return Arrays.stream(allowedExtensionsRaw.split(","))
                .map(String::trim)
                .map(String::toLowerCase)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

    public String validateAllowedExtension(String filename) {
        String extension = FileUtils.extractExtension(filename);
        Set<String> allowedExtensions = new HashSet<>(getAllowedExtensionsList());
        if (extension.isBlank() || !allowedExtensions.contains(extension)) {
            throw new InvalidRequestException(
                    "File type '." + extension + "' is not allowed. Allowed types: " + allowedExtensionsRaw);
        }
        return extension;
    }

    public long getMaxProxyUploadBytes() {
        return maxFileSizeMb * 1024L * 1024L;
    }

    public long getMaxMultipartFileSizeBytes() {
        return maxMultipartFileSizeBytes;
    }

    public void validateMultipartDeclaredSize(long declaredSize) {
        if (declaredSize <= 0) {
            throw new InvalidRequestException("File size must be greater than zero.");
        }
        if (declaredSize > maxMultipartFileSizeBytes) {
            throw new InvalidRequestException(
                    "File exceeds the maximum allowed upload size of " + (maxMultipartFileSizeBytes / (1024L * 1024L * 1024L)) + " GB.");
        }
    }

    boolean registerRollbackDelete(String s3Key) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) {
                        safeDeleteObject(s3Key);
                    }
                }
            });
            return true;
        }
        return false;
    }

    void safeDeleteObject(String s3Key) {
        try {
            s3Service.deleteObject(s3Key);
        } catch (RuntimeException ex) {
            log.error("Failed to clean up orphaned storage object '{}'", s3Key, ex);
        }
    }

    private void deleteObjectsAfterCommit(Collection<String> keys) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    deleteAllStorageKeys(keys);
                }
            });
        } else {
            deleteAllStorageKeys(keys);
        }
    }

    private void deleteAllStorageKeys(Collection<String> keys) {
        RuntimeException firstFailure = null;
        for (String key : keys) {
            try {
                s3Service.deleteObject(key);
            } catch (RuntimeException ex) {
                log.error("Failed to delete storage object '{}' during permanent file deletion", key, ex);
                if (firstFailure == null) {
                    firstFailure = ex;
                }
            }
        }
        if (firstFailure != null) {
            if (firstFailure instanceof StorageException storageException) {
                throw storageException;
            }
            throw new StorageException("Failed to delete one or more stored objects.", firstFailure);
        }
    }

    /**
     * Shared by both a brand-new upload and a new-version upload -- the
     * same type/size rules apply either way. Package-visible so
     * FileVersionService can reuse it.
     */
    void validateUploadedFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new InvalidRequestException("Cannot upload an empty file.");
        }

        validateAllowedExtension(file.getOriginalFilename());

        long maxBytes = getMaxProxyUploadBytes();
        if (file.getSize() > maxBytes) {
            throw new InvalidRequestException("File exceeds the maximum allowed size of " + maxFileSizeMb + " MB.");
        }
    }

    private <T> T executeInTx(java.util.function.Supplier<T> work) {
        if (txTemplate == null) {
            return work.get();
        }
        return txTemplate.execute(tx -> work.get());
    }

    private void recordSignalForDispatch(boolean outerTxActive,
                                         AtomicReference<SecurityBehaviorSignal> pendingSignal,
                                         String eventKey,
                                         Long actorUserId,
                                         Long fileOwnerUserId,
                                         SecurityEventCategory category,
                                         Long resourceId,
                                         long sizeBytes) {
        if (behaviorEventPublisher == null) {
            return;
        }
        SecurityBehaviorSignal signal = behaviorEventPublisher.buildValidatedSignal(
                eventKey, actorUserId, fileOwnerUserId, category, resourceId, sizeBytes, false);
        if (signal == null) {
            return;
        }
        if (outerTxActive) {
            behaviorEventPublisher.publishPreparedSignal(signal);
        } else {
            pendingSignal.set(signal);
        }
    }

    private void dispatchOutsideTx(boolean outerTxActive, AtomicReference<SecurityBehaviorSignal> pendingSignal) {
        if (!outerTxActive && pendingSignal.get() != null && behaviorEventPublisher != null) {
            behaviorEventPublisher.publishPreparedSignal(pendingSignal.get());
        }
    }

    void scheduleCheckpointEvaluation(boolean outerTxActive,
                                      Long ownerId,
                                      Long fileId,
                                      Long fileVersionId,
                                      String provenance) {
        if (recoveryService == null || ownerId == null || fileId == null) {
            return;
        }
        if (outerTxActive && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    recoveryService.evaluateAndCreateCheckpoint(ownerId, fileId, fileVersionId, provenance);
                }
            });
            return;
        }
        recoveryService.evaluateAndCreateCheckpoint(ownerId, fileId, fileVersionId, provenance);
    }
}
