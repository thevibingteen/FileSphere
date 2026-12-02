package com.filesphere.service;

import com.filesphere.dto.*;
import com.filesphere.entity.*;
import com.filesphere.exception.*;
import com.filesphere.repository.*;
import com.filesphere.util.FileUtils;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class MultipartUploadService {

    private static final Logger log = LoggerFactory.getLogger(MultipartUploadService.class);
    private static final long MIN_S3_PART_SIZE_BYTES = 5L * 1024 * 1024;
    private static final int MAX_S3_PARTS = 10_000;
    private static final int MAX_ERROR_LENGTH = 480;

    private static final String PHASE_COMPLETING_S3 = "COMPLETING_S3";
    private static final String PHASE_VERIFYING_INTEGRITY = "VERIFYING_INTEGRITY";
    private static final String PHASE_SAVING_METADATA = "SAVING_METADATA";
    private static final String PHASE_RECOVERING = "RECOVERING";
    private static final String PHASE_RETRY_PENDING = "RETRY_PENDING";
    private static final String PHASE_COMPLETED = "COMPLETED";

    private final MultipartUploadSessionRepository sessionRepository;
    private final MultipartUploadPartRepository partRepository;
    private final FileRepository fileRepository;
    private final FileVersionRepository fileVersionRepository;
    private final FolderRepository folderRepository;
    private final UserRepository userRepository;
    private final FileService fileService;
    private final S3Service s3Service;
    private final ActivityLogService activityLogService;
    private final TransactionTemplate txTemplate;
    private final SecurityBehaviorEventPublisher behaviorEventPublisher;
    private final ProtectiveModeService protectiveModeService;
    private final RecoveryService recoveryService;

    private final ConcurrentHashMap<String, ReentrantLock> sessionFinalizationLocks = new ConcurrentHashMap<>();
    private final Set<String> activeBackgroundFinalizations = ConcurrentHashMap.newKeySet();
    private ExecutorService finalizationExecutor = createDefaultExecutor();

    @Value("${aws.s3.multipart-part-size-mb:16}")
    private long partSizeMb = 16L;

    @Value("${app.upload.local-part-size-bytes:0}")
    private long localPartSizeBytesOverride = 0L;

    @Value("${aws.s3.presigned-url-expiry-minutes:15}")
    private long presignedExpiryMinutes = 15L;

    @Value("${aws.s3.multipart-session-expiry-hours:48}")
    private long sessionExpiryHours = 48L;

    @Value("${app.upload.finalization-stale-seconds:120}")
    private long finalizationStaleSeconds = 120L;

    @Value("${app.upload.max-concurrent-small-uploads:2}")
    private int maxConcurrentSmallUploads = 2;

    @Value("${app.upload.max-concurrent-large-uploads:1}")
    private int maxConcurrentLargeUploads = 1;

    public MultipartUploadService(MultipartUploadSessionRepository sessionRepository,
                                  MultipartUploadPartRepository partRepository,
                                  FileRepository fileRepository,
                                  FileVersionRepository fileVersionRepository,
                                  FolderRepository folderRepository,
                                  UserRepository userRepository,
                                  FileService fileService,
                                  S3Service s3Service,
                                  ActivityLogService activityLogService,
                                  PlatformTransactionManager transactionManager) {
        this(sessionRepository, partRepository, fileRepository, fileVersionRepository,
                folderRepository, userRepository, fileService, s3Service,
                activityLogService, transactionManager, null, null, null);
    }

    public MultipartUploadService(MultipartUploadSessionRepository sessionRepository,
                                  MultipartUploadPartRepository partRepository,
                                  FileRepository fileRepository,
                                  FileVersionRepository fileVersionRepository,
                                  FolderRepository folderRepository,
                                  UserRepository userRepository,
                                  FileService fileService,
                                  S3Service s3Service,
                                  ActivityLogService activityLogService,
                                  PlatformTransactionManager transactionManager,
                                  SecurityBehaviorEventPublisher behaviorEventPublisher) {
        this(sessionRepository, partRepository, fileRepository, fileVersionRepository,
                folderRepository, userRepository, fileService, s3Service,
                activityLogService, transactionManager, behaviorEventPublisher, null, null);
    }

    public MultipartUploadService(MultipartUploadSessionRepository sessionRepository,
                                  MultipartUploadPartRepository partRepository,
                                  FileRepository fileRepository,
                                  FileVersionRepository fileVersionRepository,
                                  FolderRepository folderRepository,
                                  UserRepository userRepository,
                                  FileService fileService,
                                  S3Service s3Service,
                                  ActivityLogService activityLogService,
                                  PlatformTransactionManager transactionManager,
                                  SecurityBehaviorEventPublisher behaviorEventPublisher,
                                  ProtectiveModeService protectiveModeService) {
        this(sessionRepository, partRepository, fileRepository, fileVersionRepository,
                folderRepository, userRepository, fileService, s3Service,
                activityLogService, transactionManager, behaviorEventPublisher, protectiveModeService, null);
    }

    @Autowired
    public MultipartUploadService(MultipartUploadSessionRepository sessionRepository,
                                  MultipartUploadPartRepository partRepository,
                                  FileRepository fileRepository,
                                  FileVersionRepository fileVersionRepository,
                                  FolderRepository folderRepository,
                                  UserRepository userRepository,
                                  FileService fileService,
                                  S3Service s3Service,
                                  ActivityLogService activityLogService,
                                  PlatformTransactionManager transactionManager,
                                  SecurityBehaviorEventPublisher behaviorEventPublisher,
                                  ProtectiveModeService protectiveModeService,
                                  RecoveryService recoveryService) {
        this.sessionRepository = sessionRepository;
        this.partRepository = partRepository;
        this.fileRepository = fileRepository;
        this.fileVersionRepository = fileVersionRepository;
        this.folderRepository = folderRepository;
        this.userRepository = userRepository;
        this.fileService = fileService;
        this.s3Service = s3Service;
        this.activityLogService = activityLogService;
        this.txTemplate = transactionManager != null ? new TransactionTemplate(transactionManager) : null;
        this.behaviorEventPublisher = behaviorEventPublisher;
        this.protectiveModeService = protectiveModeService;
        this.recoveryService = recoveryService;
    }

    private static ExecutorService createDefaultExecutor() {
        return Executors.newFixedThreadPool(4, runnable -> {
            Thread t = new Thread(runnable, "filesphere-finalizer");
            t.setDaemon(true);
            return t;
        });
    }

    void setFinalizationExecutor(ExecutorService executor) {
        this.finalizationExecutor = executor != null ? executor : createDefaultExecutor();
    }

    @PreDestroy
    public void shutdownExecutor() {
        finalizationExecutor.shutdown();
    }

    @Transactional(readOnly = true)
    public UploadConfigResponse getUploadConfig() {
        return getUploadConfig(null);
    }

    @Transactional(readOnly = true)
    public UploadConfigResponse getUploadConfig(Long ownerId) {
        long quota = 0L;
        long used = 0L;
        long reserved = 0L;
        long remaining = 0L;
        if (ownerId != null) {
            User owner = userRepository.findById(ownerId).orElse(null);
            if (owner != null) {
                quota = owner.getStorageQuotaBytes();
                used = fileRepository.sumRetainedBytesByOwner(ownerId);
                reserved = sessionRepository.sumActiveReservedBytesByOwner(ownerId, LocalDateTime.now());
                remaining = Math.max(0L, quota - used - reserved);
            }
        }
        return new UploadConfigResponse(
                s3Service.getStorageProvider(),
                s3Service.getUploadMode(),
                fileService.getMaxProxyUploadBytes(),
                fileService.getMaxMultipartFileSizeBytes(),
                resolvePartSizeBytes(),
                fileService.getAllowedExtensionsList(),
                quota,
                used,
                reserved,
                remaining,
                Math.max(1, maxConcurrentSmallUploads),
                Math.max(1, maxConcurrentLargeUploads),
                3
        );
    }

    public MultipartInitResponse initNewFileUpload(Long ownerId, MultipartInitRequest request) {
        boolean outerTx = TransactionSynchronizationManager.isActualTransactionActive();

        AtomicReference<ProtectiveModeActiveException> blockedRef = new AtomicReference<>();
        AtomicReference<Long> blockedAccountRef = new AtomicReference<>();

        MultipartInitResponse response = executeInTx(() -> {
            User owner = fileService.lockOwner(ownerId);
            ProtectiveModeActiveException blocked = checkProtectionInTx(ownerId, ownerId, false, blockedAccountRef);
            if (blocked != null) {
                blockedRef.set(blocked);
                return null;
            }
            expireStaleSessionsForOwner(owner.getId());

            if (request.getFolderId() != null) {
                folderRepository.findByIdAndOwnerIdAndDeletedFalse(request.getFolderId(), ownerId)
                        .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
            }

            return createSession(owner, owner, null, request.getFolderId(), request);
        });

        if (blockedRef.get() != null) {
            if (!outerTx && protectiveModeService != null) {
                protectiveModeService.recordBlockedOperationAttempt(
                        blockedAccountRef.get(), ownerId, ProtectedOperation.NEW_FILE_UPLOAD, request.getFolderId());
            }
            throw blockedRef.get();
        }
        return response;
    }

    public MultipartInitResponse initNewVersionUpload(Long fileId, Long actingUserId, MultipartInitRequest request) {
        boolean outerTx = TransactionSynchronizationManager.isActualTransactionActive();

        AtomicReference<ProtectiveModeActiveException> blockedRef = new AtomicReference<>();
        AtomicReference<Long> blockedAccountRef = new AtomicReference<>();

        MultipartInitResponse response = executeInTx(() -> {
            File lockedTarget = fileRepository.findByIdForUpdate(fileId)
                    .or(() -> fileRepository.findById(fileId))
                    .orElseThrow(() -> new ResourceNotFoundException("File not found"));
            File targetFile = fileService.getEditableFile(lockedTarget.getId(), actingUserId);

            User quotaOwner = fileService.lockOwner(targetFile.getOwner().getId());
            ProtectiveModeActiveException blocked = checkProtectionInTx(
                    actingUserId, quotaOwner.getId(), true, blockedAccountRef);
            if (blocked != null) {
                blockedRef.set(blocked);
                return null;
            }

            User actor = quotaOwner.getId().equals(actingUserId)
                    ? quotaOwner
                    : userRepository.findById(actingUserId)
                        .orElseThrow(() -> new ResourceNotFoundException("User not found"));

            expireStaleSessionsForOwner(quotaOwner.getId());

            Long folderId = targetFile.getFolder() != null ? targetFile.getFolder().getId() : null;
            return createSession(actor, quotaOwner, targetFile, folderId, request);
        });

        if (blockedRef.get() != null) {
            if (!outerTx && protectiveModeService != null) {
                protectiveModeService.recordBlockedOperationAttempt(
                        blockedAccountRef.get(), actingUserId, ProtectedOperation.UPLOAD_NEW_VERSION, fileId);
            }
            throw blockedRef.get();
        }
        return response;
    }

    private MultipartInitResponse createSession(User sessionOwner,
                                                User quotaOwner,
                                                File targetFile,
                                                Long folderId,
                                                MultipartInitRequest request) {
        String cleanName = FileUtils.cleanDisplayName(request.getFilename());
        fileService.validateAllowedExtension(cleanName);

        long declaredSize = request.getSize();
        fileService.validateMultipartDeclaredSize(declaredSize);

        String normalizedClientUploadId = (request.getClientUploadId() != null && !request.getClientUploadId().isBlank())
                ? request.getClientUploadId().trim()
                : null;
        LocalDateTime now = LocalDateTime.now();
        if (normalizedClientUploadId != null) {
            List<MultipartUploadSession> existingActive = sessionRepository.findActiveByOwnerAndClientUploadId(
                    sessionOwner.getId(), normalizedClientUploadId, now);
            if (!existingActive.isEmpty()) {
                MultipartUploadSession existing = existingActive.get(0);
                boolean sameTarget = Objects.equals(
                        targetFile != null ? targetFile.getId() : null,
                        existing.getTargetFile() != null ? existing.getTargetFile().getId() : null);
                if (sameTarget
                        && Objects.equals(existing.getDeclaredSize(), declaredSize)
                        && cleanName.equals(existing.getOriginalName())) {
                    return new MultipartInitResponse(
                            existing.getSessionId(),
                            existing.getS3UploadId(),
                            existing.getS3Key(),
                            s3Service.getUploadMode(),
                            existing.getPartSizeBytes(),
                            existing.getTotalParts(),
                            existing.getExpiresAt()
                    );
                }
            }
        }

        String safeContentType = FileUtils.resolveSafeContentType(cleanName, request.getContentType());
        String expectedChecksum = normalizeOptionalChecksum(request.getExpectedChecksum());

        if (expectedChecksum != null) {
            if (targetFile == null) {
                fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(quotaOwner.getId(), expectedChecksum)
                        .ifPresent(existing -> {
                            throw new DuplicateFileException("This file already exists.");
                        });
            } else if (expectedChecksum.equalsIgnoreCase(targetFile.getChecksum())) {
                throw new DuplicateFileException("This file already exists as the current version.");
            }
        }

        fileService.assertWithinQuota(quotaOwner, declaredSize);

        long partSizeBytes = resolvePartSizeBytes();
        int totalParts = calculateTotalParts(declaredSize, partSizeBytes);

        String safeFileName = FileUtils.sanitizeFilename(cleanName);
        String s3Key = FileUtils.buildS3Key(quotaOwner.getId(), folderId, safeFileName);
        String s3UploadId = s3Service.initiateMultipartUpload(s3Key, safeContentType);

        try {
            MultipartUploadSession session = new MultipartUploadSession();
            session.setSessionId(UUID.randomUUID().toString());
            session.setClientUploadId(normalizedClientUploadId);
            session.setOwner(sessionOwner);
            session.setQuotaOwner(quotaOwner);
            session.setTargetFile(targetFile);
            session.setFolderId(targetFile == null ? folderId : null);
            session.setS3Key(s3Key);
            session.setS3UploadId(s3UploadId);
            session.setOriginalName(cleanName);
            session.setContentType(safeContentType);
            session.setDeclaredSize(declaredSize);
            session.setFileLastModified(request.getFileLastModified());
            session.setExpectedChecksum(expectedChecksum);
            session.setPartSizeBytes(partSizeBytes);
            session.setTotalParts(totalParts);
            session.setStatus(MultipartUploadStatus.INITIATED);
            session.setReservedBytesActive(true);
            session.setLastActivityAt(now);
            session.setExpiresAt(now.plusHours(Math.max(1L, sessionExpiryHours)));

            MultipartUploadSession saved = sessionRepository.saveAndFlush(session);
            return new MultipartInitResponse(
                    saved.getSessionId(),
                    saved.getS3UploadId(),
                    saved.getS3Key(),
                    s3Service.getUploadMode(),
                    saved.getPartSizeBytes(),
                    saved.getTotalParts(),
                    saved.getExpiresAt()
            );
        } catch (RuntimeException ex) {
            safeAbortStorage(s3Key, s3UploadId);
            throw ex;
        }
    }

    public List<MultipartSessionStatusResponse> listActiveSessions(Long ownerId) {
        record ActiveSnapshot(String sessionId, String s3Key, String s3UploadId, MultipartUploadStatus status) {
        }
        List<ActiveSnapshot> snapshots = txTemplate.execute(tx ->
                sessionRepository.findActiveSessionsByOwner(ownerId, LocalDateTime.now()).stream()
                        .map(s -> new ActiveSnapshot(s.getSessionId(), s.getS3Key(), s.getS3UploadId(), s.getStatus()))
                        .toList());
        if (snapshots == null || snapshots.isEmpty()) {
            return List.of();
        }

        List<MultipartSessionStatusResponse> results = new ArrayList<>();
        for (ActiveSnapshot snap : snapshots) {
            boolean reconcileParts = snap.status() == MultipartUploadStatus.INITIATED
                    || snap.status() == MultipartUploadStatus.IN_PROGRESS
                    || snap.status() == MultipartUploadStatus.PAUSED;
            StorageSyncResult sync = reconcileParts
                    ? fetchStoragePartsForReconciliation(snap.s3Key(), snap.s3UploadId())
                    : new StorageSyncResult(List.of(), false);

            MultipartSessionStatusResponse response = txTemplate.execute(tx -> {
                MultipartUploadSession session = sessionRepository.findBySessionIdAndOwnerIdForUpdate(snap.sessionId(), ownerId)
                        .or(() -> sessionRepository.findBySessionIdAndOwnerId(snap.sessionId(), ownerId))
                        .orElse(null);
                if (session == null) {
                    return null;
                }
                if (session.getStatus() == MultipartUploadStatus.COMPLETING
                        || session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE) {
                    List<MultipartUploadPart> parts = partRepository.findBySessionIdOrderByPartNumberAsc(session.getId());
                    return buildStatusResponse(session, parts);
                }
                if (session.getStatus() == MultipartUploadStatus.COMPLETED
                        || session.getStatus() == MultipartUploadStatus.ABORTED
                        || session.getStatus() == MultipartUploadStatus.FAILED
                        || session.getStatus() == MultipartUploadStatus.EXPIRED) {
                    return null;
                }
                if (sync.uploadGone()) {
                    if (isCompletedObjectAlreadyPresent(session.getS3Key())) {
                        List<MultipartUploadPart> parts = partRepository.findBySessionIdOrderByPartNumberAsc(session.getId());
                        return buildStatusResponse(session, parts);
                    }
                    markSessionStorageGone(session);
                    return null;
                }
                if (session.getExpiresAt() != null && !session.getExpiresAt().isAfter(LocalDateTime.now())) {
                    expireSessionEntity(session);
                    return null;
                }
                List<MultipartUploadPart> parts = reconcilePartEntities(session, sync.parts());
                return buildStatusResponse(session, parts);
            });
            if (response != null) {
                results.add(response);
            }
        }
        return results;
    }

    public MultipartSessionStatusResponse getSessionStatus(String sessionId, Long actorId) {
        SessionLocator locator = readSessionLocator(sessionId, actorId);
        if (!locator.needsStorageReconciliation()) {
            return txTemplate.execute(tx -> {
                MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
                List<MultipartUploadPart> parts = partRepository.findBySessionIdOrderByPartNumberAsc(session.getId());
                return buildStatusResponse(session, parts);
            });
        }

        StorageSyncResult sync = fetchStoragePartsForReconciliation(locator.s3Key(), locator.s3UploadId());
        return txTemplate.execute(tx -> {
            MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
            if (session.getStatus() == MultipartUploadStatus.COMPLETED
                    || session.getStatus() == MultipartUploadStatus.COMPLETING
                    || session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE
                    || session.getStatus() == MultipartUploadStatus.ABORTED
                    || session.getStatus() == MultipartUploadStatus.FAILED
                    || session.getStatus() == MultipartUploadStatus.EXPIRED) {
                return buildStatusResponse(session, partRepository.findBySessionIdOrderByPartNumberAsc(session.getId()));
            }
            if (sync.uploadGone()) {
                if (isCompletedObjectAlreadyPresent(session.getS3Key())) {
                    return buildStatusResponse(session, partRepository.findBySessionIdOrderByPartNumberAsc(session.getId()));
                }
                markSessionStorageGone(session);
                return buildStatusResponse(session, List.of());
            }
            if (session.getExpiresAt() != null && !session.getExpiresAt().isAfter(LocalDateTime.now())) {
                expireSessionEntity(session);
                return buildStatusResponse(session, List.of());
            }
            List<MultipartUploadPart> parts = reconcilePartEntities(session, sync.parts());
            return buildStatusResponse(session, parts);
        });
    }

    public MultipartSessionStatusResponse resumeUpload(String sessionId, Long actorId) {
        SessionLocator locator = readSessionLocator(sessionId, actorId);
        if (locator.status() == MultipartUploadStatus.COMPLETED
                || locator.status() == MultipartUploadStatus.COMPLETING
                || locator.status() == MultipartUploadStatus.FAILED_RETRYABLE) {
            return getSessionStatus(sessionId, actorId);
        }
        if (locator.status() == MultipartUploadStatus.ABORTED) {
            throw new InvalidRequestException("Upload session was aborted.");
        }
        if (locator.status() == MultipartUploadStatus.FAILED) {
            throw new InvalidRequestException("Upload session has failed and cannot be resumed.");
        }
        if (locator.status() == MultipartUploadStatus.EXPIRED) {
            throw new InvalidRequestException("Upload session has expired.");
        }

        StorageSyncResult sync = fetchStoragePartsForReconciliation(locator.s3Key(), locator.s3UploadId());
        record ResumeOutcome(MultipartSessionStatusResponse response, String errorMessage) {
        }
        ResumeOutcome outcome = txTemplate.execute(tx -> {
            MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
            if (session.getStatus() == MultipartUploadStatus.COMPLETED
                    || session.getStatus() == MultipartUploadStatus.COMPLETING
                    || session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE) {
                return new ResumeOutcome(
                        buildStatusResponse(session, partRepository.findBySessionIdOrderByPartNumberAsc(session.getId())),
                        null);
            }
            if (sync.uploadGone()) {
                if (isCompletedObjectAlreadyPresent(session.getS3Key())) {
                    return new ResumeOutcome(
                            buildStatusResponse(session, partRepository.findBySessionIdOrderByPartNumberAsc(session.getId())),
                            null);
                }
                markSessionStorageGone(session);
                return new ResumeOutcome(null, "Multipart upload session no longer exists in storage.");
            }
            String expiredReason = checkActiveOrMarkExpired(session, true);
            if (expiredReason != null) {
                return new ResumeOutcome(null, expiredReason);
            }

            List<MultipartUploadPart> reconciled = reconcilePartEntities(session, sync.parts());
            if (session.getStatus() == MultipartUploadStatus.PAUSED
                    || session.getStatus() == MultipartUploadStatus.INITIATED) {
                session.setStatus(MultipartUploadStatus.IN_PROGRESS);
            }
            touchSessionActivity(session);
            sessionRepository.save(session);
            return new ResumeOutcome(buildStatusResponse(session, reconciled), null);
        });

        if (outcome != null && outcome.errorMessage() != null) {
            throw new InvalidRequestException(outcome.errorMessage());
        }
        return outcome != null ? outcome.response() : null;
    }

    @Transactional
    public MultipartSessionStatusResponse pauseUpload(String sessionId, Long actorId) {
        MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
        if (session.getStatus() == MultipartUploadStatus.COMPLETING
                || session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE) {
            throw new InvalidRequestException("Upload is currently finalizing and cannot be paused.");
        }
        String expiredReason = checkActiveOrMarkExpired(session, true);
        if (expiredReason != null) {
            throw new InvalidRequestException(expiredReason);
        }
        session.setStatus(MultipartUploadStatus.PAUSED);
        touchSessionActivity(session);
        sessionRepository.save(session);
        List<MultipartUploadPart> parts = partRepository.findBySessionIdOrderByPartNumberAsc(session.getId());
        return buildStatusResponse(session, parts);
    }

    @Transactional
    public MultipartSessionStatusResponse confirmUploadedPart(String sessionId,
                                                              Long actorId,
                                                              int partNumber,
                                                              MultipartPartConfirmRequest request) {
        MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
        if (session.getStatus() == MultipartUploadStatus.COMPLETING
                || session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE
                || session.getStatus() == MultipartUploadStatus.COMPLETED) {
            return buildStatusResponse(session, partRepository.findBySessionIdOrderByPartNumberAsc(session.getId()));
        }
        String expiredReason = checkActiveOrMarkExpired(session, true);
        if (expiredReason != null) {
            throw new InvalidRequestException(expiredReason);
        }
        if (partNumber < 1 || partNumber > session.getTotalParts()) {
            throw new InvalidRequestException(
                    "Part number " + partNumber + " is out of range (1.." + session.getTotalParts() + ").");
        }

        long expectedPartSize = computeExpectedPartSize(session, partNumber);
        long partSize = request.getSizeBytes() != null ? request.getSizeBytes() : expectedPartSize;
        if (partSize <= 0 || partSize > session.getPartSizeBytes()) {
            throw new InvalidRequestException("Part " + partNumber + " size is outside valid bounds.");
        }

        MultipartUploadPart part = partRepository.findBySessionIdAndPartNumber(session.getId(), partNumber)
                .orElseGet(MultipartUploadPart::new);
        part.setSession(session);
        part.setPartNumber(partNumber);
        part.setETag(request.getETag().trim());
        part.setSizeBytes(partSize);
        partRepository.saveAndFlush(part);

        if (session.getStatus() == MultipartUploadStatus.INITIATED) {
            session.setStatus(MultipartUploadStatus.IN_PROGRESS);
        }
        touchSessionActivity(session);
        sessionRepository.save(session);

        List<MultipartUploadPart> parts = partRepository.findBySessionIdOrderByPartNumberAsc(session.getId());
        return buildStatusResponse(session, parts);
    }

    public MultipartPartUrlsResponse generatePartUrls(String sessionId, Long actorId, MultipartPartUrlsRequest request) {
        record PrepResult(MultipartPartUrlsResponse response, String expiredMsg) {
        }
        PrepResult res = txTemplate.execute(tx -> {
            MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
            if (session.getStatus() == MultipartUploadStatus.COMPLETING
                    || session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE) {
                throw new InvalidRequestException("Upload is currently finalizing.");
            }
            String expiredReason = checkActiveOrMarkExpired(session, true);
            if (expiredReason != null) {
                return new PrepResult(null, expiredReason);
            }

            Duration expiry = Duration.ofMinutes(Math.max(1L, presignedExpiryMinutes));
            List<Integer> uniqueParts = request.getPartNumbers().stream().distinct().toList();
            List<MultipartPartUrlsResponse.PartUrl> urls = new ArrayList<>(uniqueParts.size());
            for (Integer partNumber : uniqueParts) {
                if (partNumber == null || partNumber < 1 || partNumber > session.getTotalParts()) {
                    throw new InvalidRequestException(
                            "Part number " + partNumber + " is out of range (1.." + session.getTotalParts() + ").");
                }
                String url = s3Service.generatePresignedPartUploadUrl(
                        session.getS3Key(), session.getS3UploadId(), partNumber, expiry);
                urls.add(new MultipartPartUrlsResponse.PartUrl(partNumber, url));
            }

            if (session.getStatus() == MultipartUploadStatus.INITIATED
                    || session.getStatus() == MultipartUploadStatus.PAUSED) {
                session.setStatus(MultipartUploadStatus.IN_PROGRESS);
            }
            touchSessionActivity(session);
            sessionRepository.save(session);
            return new PrepResult(new MultipartPartUrlsResponse(session.getSessionId(), expiry.getSeconds(), urls), null);
        });

        if (res != null && res.expiredMsg() != null) {
            throw new InvalidRequestException(res.expiredMsg());
        }
        return res != null ? res.response() : null;
    }

    public Map<String, Object> uploadLocalPart(String sessionId, Long actorId, int partNumber, InputStream stream) {
        record SessionMeta(Long sessionPk, String s3UploadId, long partSizeBytes, int totalParts, String expiredMsg) {
        }
        SessionMeta meta = txTemplate.execute(tx -> {
            MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
            if (session.getStatus() == MultipartUploadStatus.COMPLETING
                    || session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE) {
                throw new InvalidRequestException("Upload is currently finalizing.");
            }
            String expiredReason = checkActiveOrMarkExpired(session, true);
            if (expiredReason != null) {
                return new SessionMeta(session.getId(), null, 0L, 0, expiredReason);
            }
            if (partNumber < 1 || partNumber > session.getTotalParts()) {
                throw new InvalidRequestException(
                        "Part number " + partNumber + " is out of range (1.." + session.getTotalParts() + ").");
            }
            return new SessionMeta(session.getId(), session.getS3UploadId(), session.getPartSizeBytes(), session.getTotalParts(), null);
        });

        if (meta != null && meta.expiredMsg() != null) {
            throw new InvalidRequestException(meta.expiredMsg());
        }

        S3Service.LocalPartUploadResult result = s3Service.uploadLocalMultipartPart(
                meta.s3UploadId(), partNumber, stream);

        if (result.sizeBytes() > meta.partSizeBytes()) {
            throw new InvalidRequestException("Part " + partNumber + " exceeds configured part size limit.");
        }

        txTemplate.executeWithoutResult(tx -> {
            MultipartUploadSession session = sessionRepository.findById(meta.sessionPk())
                    .orElseThrow(() -> new ResourceNotFoundException("Upload session not found"));
            MultipartUploadPart part = partRepository.findBySessionIdAndPartNumber(session.getId(), partNumber)
                    .orElseGet(MultipartUploadPart::new);
            part.setSession(session);
            part.setPartNumber(partNumber);
            part.setETag(result.eTag());
            part.setSizeBytes(result.sizeBytes());
            partRepository.save(part);

            if (session.getStatus() == MultipartUploadStatus.INITIATED
                    || session.getStatus() == MultipartUploadStatus.PAUSED) {
                session.setStatus(MultipartUploadStatus.IN_PROGRESS);
            }
            touchSessionActivity(session);
            sessionRepository.save(session);
        });

        return Map.of(
                "partNumber", partNumber,
                "eTag", result.eTag(),
                "sizeBytes", result.sizeBytes()
        );
    }

    /**
     * Initiates durable asynchronous server-side finalization and returns immediately
     * so browser navigation or lost HTTP responses never interrupt completion.
     */
    public MultipartSessionStatusResponse startAsyncFinalization(String sessionId,
                                                                 Long actorId,
                                                                 MultipartCompleteRequest request) {
        SessionLocator locator = readSessionLocator(sessionId, actorId);
        if (locator.status() == MultipartUploadStatus.COMPLETED && locator.completedFileId() != null) {
            return getSessionStatus(sessionId, actorId);
        }

        if (activeBackgroundFinalizations.contains(sessionId)) {
            return getSessionStatus(sessionId, actorId);
        }

        ReentrantLock lock = lockForSession(sessionId);
        if (!lock.tryLock()) {
            return getSessionStatus(sessionId, actorId);
        }

        CompletionPrep prep;
        try {
            StorageSyncResult storageSync = (locator.status() == MultipartUploadStatus.INITIATED
                    || locator.status() == MultipartUploadStatus.IN_PROGRESS
                    || locator.status() == MultipartUploadStatus.PAUSED)
                    ? fetchStoragePartsForReconciliation(locator.s3Key(), locator.s3UploadId())
                    : new StorageSyncResult(List.of(), false);

            prep = beginFinalizationTx(sessionId, actorId, request, storageSync, false);
            if (prep.idempotentResponse() != null) {
                return getSessionStatus(sessionId, actorId);
            }
            if (prep.expiredMsg() != null) {
                throw new InvalidRequestException(prep.expiredMsg());
            }
        } finally {
            lock.unlock();
        }

        if (activeBackgroundFinalizations.add(sessionId)) {
            MultipartSessionStatusResponse statusSnapshot = getSessionStatus(sessionId, actorId);
            try {
                finalizationExecutor.execute(() -> {
                    ReentrantLock bgLock = lockForSession(sessionId);
                    bgLock.lock();
                    try {
                        completePreparedFinalization(prep);
                    } catch (RuntimeException ex) {
                        log.warn("Async finalization attempt for session {} ended with recoverable/error state: {}",
                                sessionId, ex.getMessage());
                    } finally {
                        activeBackgroundFinalizations.remove(sessionId);
                        bgLock.unlock();
                    }
                });
            } catch (RuntimeException submitEx) {
                activeBackgroundFinalizations.remove(sessionId);
                throw submitEx;
            }
            return statusSnapshot;
        }

        return getSessionStatus(sessionId, actorId);
    }

    /**
     * Synchronous durable finalization endpoint. Executes Phase A (COMPLETING + key commit),
     * Phase B (storage completion & streaming SHA-256 verification), and Phase C
     * (transactional File, FileVersion, ActivityLog, COMPLETED, quota release).
     */
    public FileResponse completeUpload(String sessionId, Long actorId, MultipartCompleteRequest request) {
        ReentrantLock lock = lockForSession(sessionId);
        lock.lock();
        try {
            return executeDurableFinalizationLocked(sessionId, actorId, request, false);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Recovers interrupted COMPLETING or FAILED_RETRYABLE sessions. Safe against concurrent
     * finalizers via per-session tryLock and database pessimistic write locking.
     */
    public int recoverInterruptedFinalizations() {
        LocalDateTime staleCutoff = LocalDateTime.now().minusSeconds(Math.max(0L, finalizationStaleSeconds));
        List<MultipartUploadSession> candidates = sessionRepository.findSessionsNeedingFinalizationRecovery(staleCutoff);
        if (candidates == null || candidates.isEmpty()) {
            return 0;
        }

        int recovered = 0;
        for (MultipartUploadSession candidate : candidates) {
            if (candidate.getSessionId() == null) {
                continue;
            }
            if (recoverSessionBySessionId(candidate.getSessionId(), candidate.getOwner().getId())) {
                recovered++;
            }
        }
        return recovered;
    }

    public boolean recoverSessionBySessionId(String sessionId, Long ownerId) {
        if (activeBackgroundFinalizations.contains(sessionId)) {
            return false;
        }
        ReentrantLock lock = lockForSession(sessionId);
        if (!lock.tryLock()) {
            return false;
        }
        try {
            executeDurableFinalizationLocked(sessionId, ownerId, null, true);
            return true;
        } catch (RuntimeException ex) {
            log.warn("Deferred recovery of multipart session {} due to: {}", sessionId, ex.getMessage());
            return false;
        } finally {
            lock.unlock();
        }
    }

    private FileResponse executeDurableFinalizationLocked(String sessionId,
                                                          Long actorId,
                                                          MultipartCompleteRequest request,
                                                          boolean recoveryMode) {
        SessionLocator locator = readSessionLocator(sessionId, actorId);
        if (locator.status() == MultipartUploadStatus.COMPLETED && locator.completedFileId() != null) {
            return loadIdempotentCompletedFile(locator.sessionPk());
        }

        StorageSyncResult storageSync = locator.needsStorageReconciliation()
                ? fetchStoragePartsForReconciliation(locator.s3Key(), locator.s3UploadId())
                : new StorageSyncResult(List.of(), false);

        CompletionPrep prep = beginFinalizationTx(sessionId, actorId, request, storageSync, recoveryMode);
        if (prep.idempotentResponse() != null) {
            return prep.idempotentResponse();
        }
        if (prep.expiredMsg() != null) {
            throw new InvalidRequestException(prep.expiredMsg());
        }

        return completePreparedFinalization(prep);
    }

    private FileResponse completePreparedFinalization(CompletionPrep prep) {
        if (prep.finalizedChecksum() != null && prep.finalizedSize() != null) {
            S3Service.CompletedMultipartResult cachedResult = new S3Service.CompletedMultipartResult(
                    prep.finalizedVersionId(),
                    prep.finalizedEtag(),
                    prep.finalizedSize(),
                    prep.finalizedChecksum());
            return runPhaseCPersistence(prep, cachedResult);
        }

        S3Service.CompletedMultipartResult storageResult;
        try {
            if (prep.alreadyAssembledInS3()) {
                updatePhaseCheckpoint(prep.sessionPk(), PHASE_VERIFYING_INTEGRITY, null, null, null, null);
                storageResult = s3Service.verifyCompletedMultipartObject(
                        prep.s3Key(),
                        prep.declaredSize(),
                        prep.expectedChecksum(),
                        false);
            } else {
                storageResult = s3Service.completeMultipartUpload(
                        prep.s3Key(),
                        prep.s3UploadId(),
                        prep.declaredSize(),
                        prep.parts(),
                        prep.expectedChecksum()
                );
            }
        } catch (ResourceNotFoundException notFoundEx) {
            if (isCompletedObjectAlreadyPresent(prep.s3Key())) {
                updatePhaseCheckpoint(prep.sessionPk(), PHASE_VERIFYING_INTEGRITY, null, null, null, null);
                storageResult = s3Service.verifyCompletedMultipartObject(
                        prep.s3Key(), prep.declaredSize(), prep.expectedChecksum(), false);
            } else {
                markNonRetryableFailure(prep.sessionPk(), true, notFoundEx.getMessage());
                throw notFoundEx;
            }
        } catch (InvalidRequestException | DuplicateFileException businessEx) {
            // Do not blindly delete a completed object on recovery; only abort an uncompleted upload if absent.
            boolean objExists = isCompletedObjectAlreadyPresent(prep.s3Key());
            markNonRetryableFailure(prep.sessionPk(), !objExists, businessEx.getMessage());
            throw businessEx;
        } catch (RuntimeException transientEx) {
            markRetryableFailure(prep.sessionPk(), transientEx.getMessage());
            throw transientEx;
        }

        // Persist verified S3 metadata immediately so any subsequent DB retry never re-streams 3 GB.
        updatePhaseCheckpoint(
                prep.sessionPk(),
                PHASE_SAVING_METADATA,
                storageResult.sizeBytes(),
                storageResult.checksum(),
                storageResult.eTag(),
                storageResult.versionId());

        return runPhaseCPersistence(prep, storageResult);
    }

    private FileResponse runPhaseCPersistence(CompletionPrep prep, S3Service.CompletedMultipartResult storageResult) {
        boolean outerTx = TransactionSynchronizationManager.isActualTransactionActive();
        AtomicReference<SecurityBehaviorSignal> pendingSignal = new AtomicReference<>();
        AtomicReference<ProtectiveModeActiveException> blockedRef = new AtomicReference<>();
        AtomicReference<Long> blockedAccountRef = new AtomicReference<>();
        AtomicReference<Long> versionIdRef = new AtomicReference<>();
        AtomicReference<String> provenanceRef = new AtomicReference<>();
        FileResponse response;
        try {
            response = txTemplate.execute(tx -> persistApplicationRecordsInTx(
                    prep, storageResult, pendingSignal, blockedRef, blockedAccountRef, versionIdRef, provenanceRef));
        } catch (DuplicateFileException | InvalidRequestException | ResourceNotFoundException | UnauthorizedActionException ex) {
            // Preserve any completed object in S3 while terminating invalid/duplicate DB completion cleanly.
            markNonRetryableFailure(prep.sessionPk(), false, ex.getMessage());
            throw ex;
        } catch (RuntimeException ex) {
            // Transient DB/locking/crash failure: retain completed S3 object, keep quota reserved, allow recovery.
            markRetryableFailure(prep.sessionPk(), ex.getMessage());
            throw ex;
        }
        if (blockedRef.get() != null) {
            ProtectiveModeActiveException blocked = blockedRef.get();
            markRetryableFailure(prep.sessionPk(), blocked.getMessage());
            if (!prep.recoveryMode() && !outerTx && protectiveModeService != null) {
                ProtectedOperation op = prep.targetFileId() != null
                        ? ProtectedOperation.UPLOAD_NEW_VERSION
                        : ProtectedOperation.NEW_FILE_UPLOAD;
                Long resId = prep.targetFileId() != null ? prep.targetFileId() : prep.folderId();
                protectiveModeService.recordBlockedOperationAttempt(
                        blockedAccountRef.get(), prep.actorId(), op, resId);
            }
            throw blocked;
        }
        if (pendingSignal.get() != null && behaviorEventPublisher != null) {
            behaviorEventPublisher.publishPreparedSignal(pendingSignal.get());
        }
        if (recoveryService != null && response != null && versionIdRef.get() != null) {
            fileService.scheduleCheckpointEvaluation(
                    outerTx, prep.quotaOwnerId(), response.getId(), versionIdRef.get(), provenanceRef.get());
        }
        return response;
    }

    private FileResponse persistApplicationRecordsInTx(
            CompletionPrep prep,
            S3Service.CompletedMultipartResult storageResult,
            AtomicReference<SecurityBehaviorSignal> pendingSignalOut,
            AtomicReference<ProtectiveModeActiveException> blockedOut,
            AtomicReference<Long> blockedAccountOut,
            AtomicReference<Long> persistedVersionIdOut,
            AtomicReference<String> provenanceOut) {
        MultipartUploadSession session = sessionRepository.findByIdForUpdate(prep.sessionPk())
                .or(() -> sessionRepository.findById(prep.sessionPk()))
                .orElseThrow(() -> new ResourceNotFoundException("Upload session not found"));

        if (session.getStatus() == MultipartUploadStatus.COMPLETED && session.getCompletedFileId() != null) {
            if (session.isReservedBytesActive()) {
                session.setReservedBytesActive(false);
                sessionRepository.save(session);
            }
            return loadIdempotentCompletedFile(session.getId());
        }

        File targetFile = null;
        if (prep.targetFileId() != null) {
            fileRepository.findByIdForUpdate(prep.targetFileId());
            targetFile = fileService.getEditableFile(prep.targetFileId(), prep.actorId());
        }
        User quotaOwner = fileService.lockOwner(prep.quotaOwnerId());

        ProtectiveModeActiveException blocked = checkProtectionInTx(
                prep.actorId(), quotaOwner.getId(), targetFile != null, blockedAccountOut);
        if (blocked != null) {
            blockedOut.set(blocked);
            return null;
        }

        java.time.Instant now = java.time.Instant.now();
        FileResponse response;
        Long persistedFileId;
        SecurityEventCategory behaviorCategory = null;
        String behaviorEventKey = null;
        long behaviorFileSize = storageResult.sizeBytes();
        if (targetFile == null) {
            provenanceOut.set(prep.recoveryMode() ? "MULTIPART_RECOVERY" : "MULTIPART_UPLOAD");
            Optional<File> existingByKey = fileRepository.findByS3Key(session.getS3Key());
            File saved;
            if (existingByKey.isPresent()) {
                saved = existingByKey.get();
                persistedFileId = saved.getId();
                behaviorFileSize = saved.getSize() != null ? saved.getSize() : storageResult.sizeBytes();
                Optional<FileVersion> existingVer = fileVersionRepository
                        .findByFileIdAndS3Key(saved.getId(), session.getS3Key());
                if (existingVer.isEmpty()) {
                    FileVersion firstVersion = new FileVersion();
                    firstVersion.setFile(saved);
                    firstVersion.setVersionNumber(Math.max(1, saved.getCurrentVersion()));
                    firstVersion.setS3Key(session.getS3Key());
                    firstVersion.setS3VersionId(storageResult.versionId());
                    firstVersion.setContentType(session.getContentType());
                    firstVersion.setSize(saved.getSize());
                    firstVersion.setChecksum(storageResult.checksum());
                    firstVersion.setChecksumAlgorithm("SHA-256");
                    firstVersion.setIntegrityStatus(IntegrityStatus.VERIFIED);
                    firstVersion.setLastVerifiedAt(now);
                    firstVersion.setIntegrityMessage("SHA-256 verified on multipart commit.");
                    persistedVersionIdOut.set(fileVersionRepository.saveAndFlush(firstVersion).getId());
                } else {
                    persistedVersionIdOut.set(existingVer.get().getId());
                }
                if (session.getStatus() != MultipartUploadStatus.COMPLETED) {
                    activityLogService.log(quotaOwner, ActivityAction.UPLOAD, "Uploaded " + saved.getOriginalName());
                    if (!prep.recoveryMode()) {
                        behaviorCategory = SecurityEventCategory.FILE_UPLOAD_COMPLETED;
                        behaviorEventKey = "UPLOAD:MP:" + session.getSessionId();
                    }
                }
                response = FileResponse.from(saved);
            } else {
                Folder destinationFolder = null;
                if (prep.folderId() != null) {
                    destinationFolder = folderRepository.findByIdAndOwnerIdAndDeletedFalse(prep.folderId(), quotaOwner.getId())
                            .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
                }

                fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(quotaOwner.getId(), storageResult.checksum())
                        .ifPresent(existing -> {
                            throw new DuplicateFileException("This file already exists.");
                        });

                File file = new File();
                file.setOriginalName(session.getOriginalName());
                file.setS3Key(session.getS3Key());
                file.setContentType(session.getContentType());
                file.setSize(storageResult.sizeBytes());
                file.setChecksum(storageResult.checksum());
                file.setChecksumAlgorithm("SHA-256");
                file.setIntegrityStatus(IntegrityStatus.VERIFIED);
                file.setLastVerifiedAt(now);
                file.setIntegrityMessage("SHA-256 verified on multipart commit.");
                file.setOwner(quotaOwner);
                file.setFolder(destinationFolder);
                file.setCurrentVersion(1);

                saved = fileRepository.saveAndFlush(file);
                persistedFileId = saved.getId();

                FileVersion firstVersion = new FileVersion();
                firstVersion.setFile(saved);
                firstVersion.setVersionNumber(1);
                firstVersion.setS3Key(session.getS3Key());
                firstVersion.setS3VersionId(storageResult.versionId());
                firstVersion.setContentType(session.getContentType());
                firstVersion.setSize(saved.getSize());
                firstVersion.setChecksum(storageResult.checksum());
                firstVersion.setChecksumAlgorithm("SHA-256");
                firstVersion.setIntegrityStatus(IntegrityStatus.VERIFIED);
                firstVersion.setLastVerifiedAt(now);
                firstVersion.setIntegrityMessage("SHA-256 verified on multipart commit.");
                persistedVersionIdOut.set(fileVersionRepository.saveAndFlush(firstVersion).getId());

                activityLogService.log(quotaOwner, ActivityAction.UPLOAD, "Uploaded " + saved.getOriginalName());
                if (!prep.recoveryMode()) {
                    behaviorCategory = SecurityEventCategory.FILE_UPLOAD_COMPLETED;
                    behaviorEventKey = "UPLOAD:MP:" + session.getSessionId();
                }
                response = FileResponse.from(saved);
            }
        } else {
            provenanceOut.set(prep.recoveryMode() ? "MULTIPART_VERSION_RECOVERY" : "MULTIPART_VERSION_UPLOAD");
            Optional<FileVersion> existingVersion = fileVersionRepository
                    .findByFileIdAndS3Key(targetFile.getId(), session.getS3Key());
            if (existingVersion.isPresent()) {
                persistedFileId = targetFile.getId();
                persistedVersionIdOut.set(existingVersion.get().getId());
                response = FileResponse.from(targetFile);
            } else {
                if (storageResult.checksum().equals(targetFile.getChecksum())) {
                    throw new DuplicateFileException("This file already exists as the current version.");
                }

                int nextVersion = targetFile.getCurrentVersion() + 1;
                FileVersion newVersion = new FileVersion();
                newVersion.setFile(targetFile);
                newVersion.setVersionNumber(nextVersion);
                newVersion.setS3Key(session.getS3Key());
                newVersion.setS3VersionId(storageResult.versionId());
                newVersion.setContentType(session.getContentType());
                newVersion.setSize(storageResult.sizeBytes());
                newVersion.setChecksum(storageResult.checksum());
                newVersion.setChecksumAlgorithm("SHA-256");
                newVersion.setIntegrityStatus(IntegrityStatus.VERIFIED);
                newVersion.setLastVerifiedAt(now);
                newVersion.setIntegrityMessage("SHA-256 verified on multipart version commit.");
                persistedVersionIdOut.set(fileVersionRepository.saveAndFlush(newVersion).getId());

                targetFile.setS3Key(session.getS3Key());
                targetFile.setSize(storageResult.sizeBytes());
                targetFile.setChecksum(storageResult.checksum());
                targetFile.setChecksumAlgorithm("SHA-256");
                targetFile.setIntegrityStatus(IntegrityStatus.VERIFIED);
                targetFile.setLastVerifiedAt(now);
                targetFile.setIntegrityMessage("SHA-256 verified on multipart version commit.");
                targetFile.setContentType(session.getContentType());
                targetFile.setCurrentVersion(nextVersion);
                File saved = fileRepository.saveAndFlush(targetFile);
                persistedFileId = saved.getId();

                User actor = userRepository.findById(prep.actorId())
                        .orElseThrow(() -> new ResourceNotFoundException("User not found"));
                activityLogService.log(actor, ActivityAction.UPLOAD,
                        "Uploaded a new version of \"" + targetFile.getOriginalName() + "\" (v" + nextVersion + ")");
                if (!prep.recoveryMode()) {
                    behaviorCategory = SecurityEventCategory.FILE_VERSION_CREATED_OR_MODIFIED;
                    behaviorEventKey = "VERSION:FILE:" + persistedFileId + ":V" + nextVersion + ":MP:" + session.getSessionId();
                }
                response = FileResponse.from(saved);
            }
        }

        session.setStatus(MultipartUploadStatus.COMPLETED);
        session.setFinalizationPhase(PHASE_COMPLETED);
        session.setCompletedFileId(persistedFileId);
        if (session.isReservedBytesActive()) {
            session.setReservedBytesActive(false);
        }
        session.setCompletedAt(LocalDateTime.now());
        session.setLastActivityAt(LocalDateTime.now());
        session.setLastError(null);
        sessionRepository.saveAndFlush(session);
        partRepository.deleteBySessionId(session.getId());

        if (behaviorCategory != null && !prep.recoveryMode() && behaviorEventPublisher != null) {
            pendingSignalOut.set(behaviorEventPublisher.buildValidatedSignal(
                    behaviorEventKey,
                    prep.actorId(),
                    quotaOwner.getId(),
                    behaviorCategory,
                    persistedFileId,
                    behaviorFileSize,
                    false));
        }

        return response;
    }

    private CompletionPrep beginFinalizationTx(String sessionId,
                                                 Long actorId,
                                                 MultipartCompleteRequest request,
                                                 StorageSyncResult storageSync,
                                                 boolean recoveryMode) {
        boolean outerTx = TransactionSynchronizationManager.isActualTransactionActive();
        AtomicReference<ProtectiveModeActiveException> blockedRef = new AtomicReference<>();
        AtomicReference<Long> blockedAccountRef = new AtomicReference<>();
        AtomicReference<Long> blockedResourceRef = new AtomicReference<>();
        AtomicReference<ProtectedOperation> blockedOpRef = new AtomicReference<>();

        CompletionPrep result = txTemplate.execute(tx -> {
            MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
            if (session.getStatus() == MultipartUploadStatus.COMPLETED && session.getCompletedFileId() != null) {
                return new CompletionPrep(
                        loadIdempotentCompletedFile(session.getId()),
                        session.getId(), actorId, null, null, null, null, null, 0L, null,
                        List.of(), false, null, null, null, null, null, recoveryMode);
            }

            if (session.getStatus() == MultipartUploadStatus.ABORTED) {
                return new CompletionPrep(null, session.getId(), actorId, null, null, null, null, null, 0L, null,
                        List.of(), false, null, null, null, null, "Upload session was aborted.", recoveryMode);
            }
            if (session.getStatus() == MultipartUploadStatus.FAILED) {
                return new CompletionPrep(null, session.getId(), actorId, null, null, null, null, null, 0L, null,
                        List.of(), false, null, null, null, null, "Upload session has failed and cannot be completed.", recoveryMode);
            }

            Long targetFileIdCheck = session.getTargetFile() != null ? session.getTargetFile().getId() : null;
            Long quotaOwnerIdCheck = session.getQuotaOwner().getId();
            ProtectiveModeActiveException blocked = checkProtectionInTx(
                    actorId, quotaOwnerIdCheck, targetFileIdCheck != null, blockedAccountRef);
            if (blocked != null) {
                blockedRef.set(blocked);
                blockedOpRef.set(targetFileIdCheck != null
                        ? ProtectedOperation.UPLOAD_NEW_VERSION
                        : ProtectedOperation.NEW_FILE_UPLOAD);
                blockedResourceRef.set(targetFileIdCheck != null ? targetFileIdCheck : session.getFolderId());
                return null;
            }

            boolean alreadyAssembled = session.getFinalizedSize() != null
                    || (session.getStatus() == MultipartUploadStatus.COMPLETING
                    && isCompletedObjectAlreadyPresent(session.getS3Key()))
                    || (session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE
                    && isCompletedObjectAlreadyPresent(session.getS3Key()))
                    || (storageSync.uploadGone() && isCompletedObjectAlreadyPresent(session.getS3Key()));

            if (storageSync.uploadGone() && !alreadyAssembled) {
                markSessionStorageGone(session);
                return new CompletionPrep(null, session.getId(), actorId, null, null, null, null, null, 0L, null,
                        List.of(), false, null, null, null, null,
                        "Multipart upload session no longer exists in storage.", recoveryMode);
            }

            if (session.getStatus() == MultipartUploadStatus.EXPIRED) {
                if (isCompletedObjectAlreadyPresent(session.getS3Key())) {
                    alreadyAssembled = true;
                } else {
                    return new CompletionPrep(null, session.getId(), actorId, null, null, null, null, null, 0L, null,
                            List.of(), false, null, null, null, null, "Upload session has expired.", recoveryMode);
                }
            } else if ((session.getStatus() == MultipartUploadStatus.INITIATED
                    || session.getStatus() == MultipartUploadStatus.IN_PROGRESS
                    || session.getStatus() == MultipartUploadStatus.PAUSED)
                    && session.getExpiresAt() != null
                    && !session.getExpiresAt().isAfter(LocalDateTime.now())) {
                if (isCompletedObjectAlreadyPresent(session.getS3Key())) {
                    alreadyAssembled = true;
                } else {
                    expireSessionEntity(session);
                    return new CompletionPrep(null, session.getId(), actorId, null, null, null, null, null, 0L, null,
                            List.of(), false, null, null, null, null, "Upload session has expired.", recoveryMode);
                }
            }

            List<S3Service.CompletedPartInfo> validatedParts = List.of();
            if (!alreadyAssembled) {
                List<MultipartUploadPart> reconciledDbParts = reconcilePartEntities(session, storageSync.parts());
                List<MultipartCompleteRequest.CompletedPartDto> submittedParts =
                        request != null ? request.getParts() : null;
                validatedParts = resolveAuthoritativeCompletionParts(session, storageSync.parts(), reconciledDbParts, submittedParts);
            }

            String expectedChecksum = resolveCompletionChecksum(
                    session.getExpectedChecksum(),
                    request != null ? request.getExpectedChecksum() : null);

            Long targetFileId = session.getTargetFile() != null ? session.getTargetFile().getId() : null;
            Long quotaOwnerId = session.getQuotaOwner().getId();

            if (targetFileId != null) {
                fileService.getEditableFile(targetFileId, actorId);
            } else if (session.getFolderId() != null) {
                folderRepository.findByIdAndOwnerIdAndDeletedFalse(session.getFolderId(), quotaOwnerId)
                        .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
            }

            if (session.getFinalizationKey() == null || session.getFinalizationKey().isBlank()) {
                session.setFinalizationKey(UUID.randomUUID().toString());
            }
            session.setFinalizationStartedAt(LocalDateTime.now());
            session.setFinalizationAttempts(session.getFinalizationAttempts() + 1);
            session.setStatus(MultipartUploadStatus.COMPLETING);
            session.setLastError(null);
            if (session.getFinalizedChecksum() != null && session.getFinalizedSize() != null) {
                session.setFinalizationPhase(PHASE_SAVING_METADATA);
            } else if (recoveryMode) {
                session.setFinalizationPhase(PHASE_RECOVERING);
            } else if (alreadyAssembled) {
                session.setFinalizationPhase(PHASE_VERIFYING_INTEGRITY);
            } else {
                session.setFinalizationPhase(PHASE_COMPLETING_S3);
            }
            touchSessionActivity(session);
            sessionRepository.saveAndFlush(session);

            return new CompletionPrep(
                    null,
                    session.getId(),
                    actorId,
                    quotaOwnerId,
                    targetFileId,
                    session.getFolderId(),
                    session.getS3Key(),
                    session.getS3UploadId(),
                    session.getDeclaredSize(),
                    expectedChecksum,
                    validatedParts,
                    alreadyAssembled,
                    session.getFinalizedSize(),
                    session.getFinalizedChecksum(),
                    session.getFinalizedEtag(),
                    session.getFinalizedVersionId(),
                    null,
                    recoveryMode
            );
        });

        if (blockedRef.get() != null) {
            if (!recoveryMode && !outerTx && protectiveModeService != null) {
                protectiveModeService.recordBlockedOperationAttempt(
                        blockedAccountRef.get(), actorId, blockedOpRef.get(), blockedResourceRef.get());
            }
            throw blockedRef.get();
        }
        return result;
    }

    @Transactional
    public void abortUpload(String sessionId, Long actorId) {
        MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
        if (session.getStatus() == MultipartUploadStatus.COMPLETED) {
            throw new InvalidRequestException("Cannot abort an upload that has already completed.");
        }
        if (session.getStatus() == MultipartUploadStatus.COMPLETING) {
            throw new InvalidRequestException("Upload is currently finalizing and cannot be aborted.");
        }
        if (session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE) {
            if (session.getFinalizedSize() != null || isCompletedObjectAlreadyPresent(session.getS3Key())) {
                throw new InvalidRequestException(
                        "Upload object already finished storage assembly and is queued for finalization recovery.");
            }
        }
        if (session.getStatus() == MultipartUploadStatus.ABORTED || session.getStatus() == MultipartUploadStatus.EXPIRED) {
            return;
        }

        s3Service.abortMultipartUpload(session.getS3Key(), session.getS3UploadId());
        partRepository.deleteBySessionId(session.getId());
        session.setStatus(MultipartUploadStatus.ABORTED);
        session.setReservedBytesActive(false);
        sessionRepository.save(session);
    }

    public int cleanupExpiredSessions() {
        List<MultipartUploadSession> expired = sessionRepository.findExpiredActiveSessions(LocalDateTime.now());
        int cleaned = 0;
        for (MultipartUploadSession candidate : expired) {
            try {
                if (Boolean.TRUE.equals(txTemplate.execute(tx -> expireSessionById(candidate.getId())))) {
                    cleaned++;
                }
            } catch (RuntimeException ex) {
                log.error("Failed to clean up expired multipart session {}", candidate.getSessionId(), ex);
            }
        }
        return cleaned;
    }

    // ---------------- Helper Methods ----------------

    private record CompletionPrep(
            FileResponse idempotentResponse,
            Long sessionPk,
            Long actorId,
            Long quotaOwnerId,
            Long targetFileId,
            Long folderId,
            String s3Key,
            String s3UploadId,
            long declaredSize,
            String expectedChecksum,
            List<S3Service.CompletedPartInfo> parts,
            boolean alreadyAssembledInS3,
            Long finalizedSize,
            String finalizedChecksum,
            String finalizedEtag,
            String finalizedVersionId,
            String expiredMsg,
            boolean recoveryMode
    ) {
    }

    private record SessionLocator(
            Long sessionPk,
            String s3Key,
            String s3UploadId,
            MultipartUploadStatus status,
            Long completedFileId
    ) {
        boolean needsStorageReconciliation() {
            return status == MultipartUploadStatus.INITIATED
                    || status == MultipartUploadStatus.IN_PROGRESS
                    || status == MultipartUploadStatus.PAUSED;
        }
    }

    private record StorageSyncResult(List<S3Service.UploadedPartInfo> parts, boolean uploadGone) {
    }

    private ReentrantLock lockForSession(String sessionId) {
        return sessionFinalizationLocks.computeIfAbsent(sessionId, k -> new ReentrantLock());
    }

    private boolean isCompletedObjectAlreadyPresent(String s3Key) {
        try {
            return s3Service.inspectObjectMetadata(s3Key).isPresent();
        } catch (RuntimeException ex) {
            log.debug("Could not inspect completed storage object '{}' safely: {}", s3Key, ex.getMessage());
            return false;
        }
    }

    private SessionLocator readSessionLocator(String sessionId, Long actorId) {
        return txTemplate.execute(tx -> {
            MultipartUploadSession s = sessionRepository.findBySessionIdAndOwnerId(sessionId, actorId)
                    .orElseThrow(() -> new ResourceNotFoundException("Upload session not found"));
            return new SessionLocator(s.getId(), s.getS3Key(), s.getS3UploadId(), s.getStatus(), s.getCompletedFileId());
        });
    }

    private StorageSyncResult fetchStoragePartsForReconciliation(String s3Key, String s3UploadId) {
        try {
            List<S3Service.UploadedPartInfo> listed = s3Service.listUploadedParts(s3Key, s3UploadId);
            return new StorageSyncResult(listed != null ? listed : List.of(), false);
        } catch (ResourceNotFoundException goneEx) {
            return new StorageSyncResult(List.of(), true);
        }
    }

    private List<MultipartUploadPart> reconcilePartEntities(MultipartUploadSession session,
                                                            List<S3Service.UploadedPartInfo> storageParts) {
        List<MultipartUploadPart> dbParts = partRepository.findBySessionIdOrderByPartNumberAsc(session.getId());
        if (storageParts == null || storageParts.isEmpty()) {
            return dbParts;
        }

        Map<Integer, S3Service.UploadedPartInfo> byPartNum = new TreeMap<>();
        for (S3Service.UploadedPartInfo sp : storageParts) {
            if (sp.partNumber() >= 1 && sp.partNumber() <= session.getTotalParts()
                    && sp.eTag() != null && !sp.eTag().isBlank()) {
                byPartNum.put(sp.partNumber(), sp);
            }
        }

        Map<Integer, MultipartUploadPart> dbByNum = new HashMap<>();
        for (MultipartUploadPart dp : dbParts) {
            if (!byPartNum.containsKey(dp.getPartNumber())) {
                partRepository.delete(dp);
            } else {
                dbByNum.put(dp.getPartNumber(), dp);
            }
        }

        List<MultipartUploadPart> synced = new ArrayList<>(byPartNum.size());
        for (S3Service.UploadedPartInfo sp : byPartNum.values()) {
            MultipartUploadPart entity = dbByNum.get(sp.partNumber());
            long size = sp.sizeBytes() > 0 ? sp.sizeBytes() : computeExpectedPartSize(session, sp.partNumber());
            if (entity == null) {
                entity = new MultipartUploadPart();
                entity.setSession(session);
                entity.setPartNumber(sp.partNumber());
                entity.setETag(sp.eTag());
                entity.setSizeBytes(size);
                entity = partRepository.save(entity);
            } else if (!Objects.equals(stripQuotes(entity.getETag()), stripQuotes(sp.eTag()))
                    || !Objects.equals(entity.getSizeBytes(), size)) {
                entity.setETag(sp.eTag());
                entity.setSizeBytes(size);
                entity = partRepository.save(entity);
            }
            synced.add(entity);
        }
        return synced;
    }

    private List<S3Service.CompletedPartInfo> resolveAuthoritativeCompletionParts(
            MultipartUploadSession session,
            List<S3Service.UploadedPartInfo> storageParts,
            List<MultipartUploadPart> dbParts,
            List<MultipartCompleteRequest.CompletedPartDto> submitted) {
        int expectedCount = session.getTotalParts();
        if (storageParts != null && !storageParts.isEmpty()) {
            Map<Integer, String> authMap = new TreeMap<>();
            for (S3Service.UploadedPartInfo sp : storageParts) {
                if (sp.eTag() != null && !sp.eTag().isBlank()) {
                    authMap.put(sp.partNumber(), sp.eTag());
                }
            }
            if (submitted != null && !submitted.isEmpty()) {
                Map<Integer, String> clientCheck = new TreeMap<>();
                for (MultipartCompleteRequest.CompletedPartDto dto : submitted) {
                    int num = dto.getPartNumber();
                    if (num < 1 || num > expectedCount) {
                        throw new InvalidRequestException("Part number " + num + " is out of valid range 1.." + expectedCount + ".");
                    }
                    if (clientCheck.containsKey(num)) {
                        throw new InvalidRequestException("Duplicate part number " + num + " submitted.");
                    }
                    String expectedEtag = authMap.get(num);
                    if (expectedEtag == null) {
                        throw new InvalidRequestException("Part " + num + " has not been uploaded to storage.");
                    }
                    if (!stripQuotes(expectedEtag).equalsIgnoreCase(stripQuotes(dto.getETag()))) {
                        throw new InvalidRequestException("Part " + num + " ETag does not match stored object part.");
                    }
                    clientCheck.put(num, dto.getETag().trim());
                }
            }
            List<S3Service.CompletedPartInfo> result = new ArrayList<>(expectedCount);
            for (int i = 1; i <= expectedCount; i++) {
                String eTag = authMap.get(i);
                if (eTag == null || eTag.isBlank()) {
                    throw new InvalidRequestException("Missing uploaded part " + i + " in storage.");
                }
                result.add(new S3Service.CompletedPartInfo(i, eTag));
            }
            return result;
        }

        // Fallback when storage listing returns empty (e.g. mocked storage in tests or DB-only verification)
        if (submitted != null && !submitted.isEmpty()) {
            return validateSubmittedParts(session, submitted);
        }
        Map<Integer, String> fromDb = new TreeMap<>();
        for (MultipartUploadPart p : dbParts) {
            fromDb.put(p.getPartNumber(), p.getETag());
        }
        List<S3Service.CompletedPartInfo> result = new ArrayList<>(expectedCount);
        for (int i = 1; i <= expectedCount; i++) {
            String etag = fromDb.get(i);
            if (etag == null || etag.isBlank()) {
                throw new InvalidRequestException("Missing uploaded part " + i + ".");
            }
            result.add(new S3Service.CompletedPartInfo(i, etag));
        }
        return result;
    }

    private FileResponse loadIdempotentCompletedFile(Long sessionPk) {
        MultipartUploadSession session = sessionRepository.findById(sessionPk)
                .orElseThrow(() -> new ResourceNotFoundException("Upload session not found"));
        if (session.getCompletedFileId() != null) {
            File file = fileRepository.findById(session.getCompletedFileId())
                    .orElseThrow(() -> new ResourceNotFoundException("Completed file record no longer exists."));
            return FileResponse.from(file);
        }
        Optional<File> byKey = fileRepository.findByS3Key(session.getS3Key());
        if (byKey.isPresent()) {
            return FileResponse.from(byKey.get());
        }
        throw new InvalidRequestException("Upload session is already completed.");
    }

    private MultipartSessionStatusResponse buildStatusResponse(MultipartUploadSession session,
                                                                List<MultipartUploadPart> parts) {
        Map<Integer, MultipartUploadPart> byNum = new TreeMap<>();
        for (MultipartUploadPart p : parts) {
            if (p.getPartNumber() >= 1 && p.getPartNumber() <= session.getTotalParts()) {
                byNum.put(p.getPartNumber(), p);
            }
        }

        List<MultipartSessionStatusResponse.CompletedPartSummary> completed = new ArrayList<>(byNum.size());
        List<Integer> missing = new ArrayList<>();
        long uploadedBytes = 0L;

        for (int i = 1; i <= session.getTotalParts(); i++) {
            MultipartUploadPart part = byNum.get(i);
            if (part != null) {
                long size = part.getSizeBytes() != null && part.getSizeBytes() > 0
                        ? part.getSizeBytes()
                        : computeExpectedPartSize(session, i);
                uploadedBytes += size;
                completed.add(new MultipartSessionStatusResponse.CompletedPartSummary(
                        i, part.getETag(), size));
            } else {
                missing.add(i);
            }
        }
        if (session.getStatus() == MultipartUploadStatus.COMPLETED
                || session.getStatus() == MultipartUploadStatus.COMPLETING
                || session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE) {
            if (session.getFinalizedSize() != null || completed.isEmpty()) {
                uploadedBytes = session.getDeclaredSize();
                if (session.getStatus() == MultipartUploadStatus.COMPLETED) {
                    missing = List.of();
                }
            } else {
                uploadedBytes = Math.min(session.getDeclaredSize(), uploadedBytes);
            }
        } else {
            uploadedBytes = Math.min(session.getDeclaredSize(), uploadedBytes);
        }

        return new MultipartSessionStatusResponse(
                session.getSessionId(),
                session.getS3UploadId(),
                session.getS3Key(),
                s3Service.getUploadMode(),
                s3Service.getStorageProvider(),
                session.getTargetFile() != null ? session.getTargetFile().getId() : null,
                session.getFolderId(),
                session.getOriginalName(),
                session.getContentType(),
                session.getDeclaredSize(),
                session.getFileLastModified(),
                session.getPartSizeBytes(),
                session.getTotalParts(),
                session.getStatus(),
                session.getFinalizationPhase(),
                session.getFinalizationStartedAt(),
                session.getFinalizationAttempts(),
                session.getLastError(),
                session.getCompletedFileId(),
                uploadedBytes,
                completed,
                missing,
                session.getCreatedAt(),
                session.getLastActivityAt(),
                session.getExpiresAt()
        );
    }

    private long computeExpectedPartSize(MultipartUploadSession session, int partNumber) {
        long start = (partNumber - 1L) * session.getPartSizeBytes();
        return Math.max(0L, Math.min(session.getPartSizeBytes(), session.getDeclaredSize() - start));
    }

    private void touchSessionActivity(MultipartUploadSession session) {
        LocalDateTime now = LocalDateTime.now();
        session.setLastActivityAt(now);
        session.setExpiresAt(now.plusHours(Math.max(1L, sessionExpiryHours)));
    }

    private void markSessionStorageGone(MultipartUploadSession session) {
        partRepository.deleteBySessionId(session.getId());
        session.setStatus(MultipartUploadStatus.EXPIRED);
        session.setReservedBytesActive(false);
        sessionRepository.save(session);
    }

    private void expireSessionEntity(MultipartUploadSession session) {
        safeAbortStorage(session.getS3Key(), session.getS3UploadId());
        partRepository.deleteBySessionId(session.getId());
        session.setStatus(MultipartUploadStatus.EXPIRED);
        session.setReservedBytesActive(false);
        sessionRepository.save(session);
    }

    private MultipartUploadSession lockOwnedSession(String sessionId, Long actorId) {
        return sessionRepository.findBySessionIdAndOwnerIdForUpdate(sessionId, actorId)
                .or(() -> sessionRepository.findBySessionIdAndOwnerId(sessionId, actorId))
                .orElseThrow(() -> new ResourceNotFoundException("Upload session not found"));
    }

    private String checkActiveOrMarkExpired(MultipartUploadSession session, boolean allowPaused) {
        if (session.getStatus() == MultipartUploadStatus.COMPLETED) {
            throw new InvalidRequestException("Upload session is already completed.");
        }
        if (session.getStatus() == MultipartUploadStatus.COMPLETING) {
            throw new InvalidRequestException("Upload completion is already in progress.");
        }
        if (session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE) {
            throw new InvalidRequestException("Upload finalization failed transiently and is awaiting retry.");
        }
        if (session.getStatus() == MultipartUploadStatus.ABORTED) {
            throw new InvalidRequestException("Upload session was aborted.");
        }
        if (session.getStatus() == MultipartUploadStatus.FAILED) {
            throw new InvalidRequestException("Upload session has failed and cannot be resumed.");
        }
        if (!allowPaused && session.getStatus() == MultipartUploadStatus.PAUSED) {
            throw new InvalidRequestException("Upload session is paused.");
        }
        if (session.getStatus() == MultipartUploadStatus.EXPIRED) {
            return "Upload session has expired.";
        }
        if (session.getExpiresAt() != null && !session.getExpiresAt().isAfter(LocalDateTime.now())) {
            expireSessionEntity(session);
            return "Upload session has expired.";
        }
        return null;
    }

    private void expireStaleSessionsForOwner(Long quotaOwnerId) {
        List<MultipartUploadSession> stale = sessionRepository.findExpiredActiveSessionsForOwner(
                quotaOwnerId, LocalDateTime.now());
        for (MultipartUploadSession s : stale) {
            expireSessionEntity(s);
        }
    }

    private void updatePhaseCheckpoint(Long sessionPk,
                                       String phase,
                                       Long sizeBytes,
                                       String checksum,
                                       String eTag,
                                       String versionId) {
        try {
            txTemplate.executeWithoutResult(tx -> sessionRepository.findById(sessionPk).ifPresent(s -> {
                if (s.getStatus() == MultipartUploadStatus.COMPLETED) {
                    return;
                }
                s.setFinalizationPhase(phase);
                if (sizeBytes != null) {
                    s.setFinalizedSize(sizeBytes);
                }
                if (checksum != null) {
                    s.setFinalizedChecksum(checksum);
                }
                if (eTag != null) {
                    s.setFinalizedEtag(eTag);
                }
                if (versionId != null) {
                    s.setFinalizedVersionId(versionId);
                }
                touchSessionActivity(s);
                sessionRepository.saveAndFlush(s);
            }));
        } catch (RuntimeException ex) {
            log.warn("Could not persist phase checkpoint '{}' for session {}", phase, sessionPk, ex);
        }
    }

    private void markRetryableFailure(Long sessionPk, String rawError) {
        try {
            txTemplate.executeWithoutResult(tx -> sessionRepository.findById(sessionPk).ifPresent(s -> {
                if (s.getStatus() == MultipartUploadStatus.COMPLETED) {
                    return;
                }
                s.setStatus(MultipartUploadStatus.FAILED_RETRYABLE);
                s.setFinalizationPhase(PHASE_RETRY_PENDING);
                s.setLastError(truncateError(rawError));
                s.setLastActivityAt(LocalDateTime.now());
                // Retain reservedBytesActive = true and NEVER delete completed S3 objects on retryable failure.
                sessionRepository.saveAndFlush(s);
            }));
        } catch (RuntimeException cleanupEx) {
            log.error("Failed to mark retryable finalization state on session {}", sessionPk, cleanupEx);
        }
    }

    private void markNonRetryableFailure(Long sessionPk, boolean abortMultipartIfUnassembled, String rawError) {
        try {
            txTemplate.executeWithoutResult(tx -> sessionRepository.findById(sessionPk).ifPresent(s -> {
                if (s.getStatus() == MultipartUploadStatus.COMPLETED) {
                    return;
                }
                if (abortMultipartIfUnassembled) {
                    safeAbortStorage(s.getS3Key(), s.getS3UploadId());
                    partRepository.deleteBySessionId(s.getId());
                }
                s.setStatus(MultipartUploadStatus.FAILED);
                s.setLastError(truncateError(rawError));
                s.setReservedBytesActive(false);
                sessionRepository.saveAndFlush(s);
            }));
        } catch (RuntimeException cleanupEx) {
            log.error("Failed to release failed multipart session {}", sessionPk, cleanupEx);
        }
    }

    private boolean expireSessionById(Long sessionPk) {
        Optional<MultipartUploadSession> opt = sessionRepository.findById(sessionPk);
        if (opt.isEmpty()) {
            return false;
        }
        MultipartUploadSession s = opt.get();
        if (!s.isReservedBytesActive()
                || s.getStatus() == MultipartUploadStatus.COMPLETING
                || s.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE
                || s.getStatus() == MultipartUploadStatus.COMPLETED
                || (s.getExpiresAt() != null && s.getExpiresAt().isAfter(LocalDateTime.now()))) {
            return false;
        }
        expireSessionEntity(s);
        return true;
    }

    private List<S3Service.CompletedPartInfo> validateSubmittedParts(
            MultipartUploadSession session,
            List<MultipartCompleteRequest.CompletedPartDto> submitted) {
        int expectedCount = session.getTotalParts();
        if (submitted.size() != expectedCount) {
            throw new InvalidRequestException(
                    "Expected " + expectedCount + " uploaded parts, but received " + submitted.size() + ".");
        }

        Map<Integer, String> unique = new TreeMap<>();
        for (MultipartCompleteRequest.CompletedPartDto dto : submitted) {
            int num = dto.getPartNumber();
            if (num < 1 || num > expectedCount) {
                throw new InvalidRequestException("Part number " + num + " is out of valid range 1.." + expectedCount + ".");
            }
            if (unique.containsKey(num)) {
                throw new InvalidRequestException("Duplicate part number " + num + " submitted.");
            }
            unique.put(num, dto.getETag().trim());
        }

        List<S3Service.CompletedPartInfo> result = new ArrayList<>(expectedCount);
        for (int i = 1; i <= expectedCount; i++) {
            String etag = unique.get(i);
            if (etag == null || etag.isBlank()) {
                throw new InvalidRequestException("Missing uploaded part " + i + ".");
            }
            result.add(new S3Service.CompletedPartInfo(i, etag));
        }
        return result;
    }

    public long resolvePartSizeBytes() {
        if (!s3Service.isS3Mode() && localPartSizeBytesOverride > 0) {
            return localPartSizeBytesOverride;
        }
        long configured = Math.max(1L, partSizeMb) * 1024L * 1024L;
        return Math.max(MIN_S3_PART_SIZE_BYTES, configured);
    }

    public int calculateTotalParts(long fileSize, long partSizeBytes) {
        long parts = (fileSize + partSizeBytes - 1L) / partSizeBytes;
        if (parts < 1 || parts > MAX_S3_PARTS) {
            throw new InvalidRequestException(
                    "File requires " + parts + " multipart chunks, exceeding maximum supported parts (" + MAX_S3_PARTS + ").");
        }
        return (int) parts;
    }

    private String normalizeOptionalChecksum(String checksum) {
        if (checksum == null || checksum.isBlank()) {
            return null;
        }
        String trimmed = checksum.trim().toLowerCase();
        if (!trimmed.matches("^[0-9a-f]{64}$")) {
            throw new InvalidRequestException("expectedChecksum must be a 64-character SHA-256 hex digest.");
        }
        return trimmed;
    }

    private String resolveCompletionChecksum(String initChecksum, String reqChecksum) {
        String normalizedReq = normalizeOptionalChecksum(reqChecksum);
        if (initChecksum != null && normalizedReq != null && !initChecksum.equalsIgnoreCase(normalizedReq)) {
            throw new InvalidRequestException("Completion checksum does not match upload initialization checksum.");
        }
        return normalizedReq != null ? normalizedReq : initChecksum;
    }

    private String stripQuotes(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private String truncateError(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Temporary finalization error";
        }
        return raw.length() <= MAX_ERROR_LENGTH ? raw : raw.substring(0, MAX_ERROR_LENGTH);
    }

    private void safeAbortStorage(String s3Key, String uploadId) {
        try {
            s3Service.abortMultipartUpload(s3Key, uploadId);
        } catch (RuntimeException ex) {
            log.warn("Failed to abort multipart upload {} for key {}", uploadId, s3Key, ex);
        }
    }

    private <T> T executeInTx(java.util.function.Supplier<T> work) {
        if (txTemplate == null) {
            return work.get();
        }
        return txTemplate.execute(tx -> work.get());
    }

    private ProtectiveModeActiveException checkProtectionInTx(Long actorId,
                                                              Long quotaOwnerId,
                                                              boolean hasTargetFile,
                                                              AtomicReference<Long> blockedAccountOut) {
        if (protectiveModeService == null) {
            return null;
        }
        ProtectedOperation op = hasTargetFile
                ? ProtectedOperation.UPLOAD_NEW_VERSION
                : ProtectedOperation.NEW_FILE_UPLOAD;
        var actorBlocked = protectiveModeService.checkInCurrentTxForUpdate(actorId, op, true);
        if (actorBlocked.isPresent()) {
            blockedAccountOut.set(actorId);
            return actorBlocked.get();
        }
        if (hasTargetFile && quotaOwnerId != null && !quotaOwnerId.equals(actorId)) {
            var ownerBlocked = protectiveModeService.checkInCurrentTxForUpdate(quotaOwnerId, op, false);
            if (ownerBlocked.isPresent()) {
                blockedAccountOut.set(quotaOwnerId);
                return ownerBlocked.get();
            }
        }
        return null;
    }
}
