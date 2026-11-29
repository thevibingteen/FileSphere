package com.filesphere.service;

import com.filesphere.dto.*;
import com.filesphere.entity.*;
import com.filesphere.exception.*;
import com.filesphere.repository.*;
import com.filesphere.util.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class MultipartUploadService {

    private static final Logger log = LoggerFactory.getLogger(MultipartUploadService.class);
    private static final long MIN_S3_PART_SIZE_BYTES = 5L * 1024 * 1024;
    private static final int MAX_S3_PARTS = 10_000;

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

    @Value("${aws.s3.multipart-part-size-mb:16}")
    private long partSizeMb = 16L;

    @Value("${app.upload.local-part-size-bytes:0}")
    private long localPartSizeBytesOverride = 0L;

    @Value("${aws.s3.presigned-url-expiry-minutes:15}")
    private long presignedExpiryMinutes = 15L;

    @Value("${aws.s3.multipart-session-expiry-hours:24}")
    private long sessionExpiryHours = 24L;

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
                                  PlatformTransactionManager transactionManager) {
        this.sessionRepository = sessionRepository;
        this.partRepository = partRepository;
        this.fileRepository = fileRepository;
        this.fileVersionRepository = fileVersionRepository;
        this.folderRepository = folderRepository;
        this.userRepository = userRepository;
        this.fileService = fileService;
        this.s3Service = s3Service;
        this.activityLogService = activityLogService;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    @Transactional(readOnly = true)
    public UploadConfigResponse getUploadConfig() {
        return new UploadConfigResponse(
                s3Service.getStorageProvider(),
                s3Service.getUploadMode(),
                fileService.getMaxProxyUploadBytes(),
                fileService.getMaxMultipartFileSizeBytes(),
                resolvePartSizeBytes(),
                fileService.getAllowedExtensionsList()
        );
    }

    @Transactional
    public MultipartInitResponse initNewFileUpload(Long ownerId, MultipartInitRequest request) {
        User owner = fileService.lockOwner(ownerId);
        expireStaleSessionsForOwner(owner.getId());

        if (request.getFolderId() != null) {
            folderRepository.findByIdAndOwnerIdAndDeletedFalse(request.getFolderId(), ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
        }

        return createSession(owner, owner, null, request.getFolderId(), request);
    }

    @Transactional
    public MultipartInitResponse initNewVersionUpload(Long fileId, Long actingUserId, MultipartInitRequest request) {
        File lockedTarget = fileRepository.findByIdForUpdate(fileId)
                .or(() -> fileRepository.findById(fileId))
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
        File targetFile = fileService.getEditableFile(lockedTarget.getId(), actingUserId);

        User quotaOwner = fileService.lockOwner(targetFile.getOwner().getId());
        User actor = quotaOwner.getId().equals(actingUserId)
                ? quotaOwner
                : userRepository.findById(actingUserId)
                    .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        expireStaleSessionsForOwner(quotaOwner.getId());

        Long folderId = targetFile.getFolder() != null ? targetFile.getFolder().getId() : null;
        return createSession(actor, quotaOwner, targetFile, folderId, request);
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
            session.setOwner(sessionOwner);
            session.setQuotaOwner(quotaOwner);
            session.setTargetFile(targetFile);
            session.setFolderId(targetFile == null ? folderId : null);
            session.setS3Key(s3Key);
            session.setS3UploadId(s3UploadId);
            session.setOriginalName(cleanName);
            session.setContentType(safeContentType);
            session.setDeclaredSize(declaredSize);
            session.setExpectedChecksum(expectedChecksum);
            session.setPartSizeBytes(partSizeBytes);
            session.setTotalParts(totalParts);
            session.setStatus(MultipartUploadStatus.INITIATED);
            session.setReservedBytesActive(true);
            session.setExpiresAt(LocalDateTime.now().plusHours(Math.max(1L, sessionExpiryHours)));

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

    public MultipartPartUrlsResponse generatePartUrls(String sessionId, Long actorId, MultipartPartUrlsRequest request) {
        record PrepResult(MultipartPartUrlsResponse response, String expiredMsg) {
        }
        PrepResult res = txTemplate.execute(tx -> {
            MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
            String expiredReason = checkActiveOrMarkExpired(session);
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

            if (session.getStatus() == MultipartUploadStatus.INITIATED) {
                session.setStatus(MultipartUploadStatus.IN_PROGRESS);
                sessionRepository.save(session);
            }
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
            String expiredReason = checkActiveOrMarkExpired(session);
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

            if (session.getStatus() == MultipartUploadStatus.INITIATED) {
                session.setStatus(MultipartUploadStatus.IN_PROGRESS);
                sessionRepository.save(session);
            }
        });

        return Map.of(
                "partNumber", partNumber,
                "eTag", result.eTag(),
                "sizeBytes", result.sizeBytes()
        );
    }

    public FileResponse completeUpload(String sessionId, Long actorId, MultipartCompleteRequest request) {
        record CompletionPrep(
                Long sessionPk,
                Long quotaOwnerId,
                Long targetFileId,
                Long folderId,
                String s3Key,
                String s3UploadId,
                long declaredSize,
                String expectedChecksum,
                List<S3Service.CompletedPartInfo> parts,
                String expiredMsg
        ) {
        }

        // Phase A (short tx): claim COMPLETING state, check expiry/ownership/folder/parts without holding DB locks across S3 I/O.
        CompletionPrep prep = txTemplate.execute(tx -> {
            MultipartUploadSession session = lockOwnedSession(sessionId, actorId);
            String expiredReason = checkActiveOrMarkExpired(session);
            if (expiredReason != null) {
                return new CompletionPrep(session.getId(), null, null, null, null, null, 0L, null, null, expiredReason);
            }

            List<S3Service.CompletedPartInfo> validatedParts = validateSubmittedParts(session, request.getParts());
            String expectedChecksum = resolveCompletionChecksum(session.getExpectedChecksum(), request.getExpectedChecksum());

            Long targetFileId = session.getTargetFile() != null ? session.getTargetFile().getId() : null;
            Long quotaOwnerId = session.getQuotaOwner().getId();

            if (targetFileId != null) {
                fileService.getEditableFile(targetFileId, actorId);
            } else if (session.getFolderId() != null) {
                folderRepository.findByIdAndOwnerIdAndDeletedFalse(session.getFolderId(), quotaOwnerId)
                        .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
            }

            session.setStatus(MultipartUploadStatus.COMPLETING);
            sessionRepository.save(session);

            return new CompletionPrep(
                    session.getId(),
                    quotaOwnerId,
                    targetFileId,
                    session.getFolderId(),
                    session.getS3Key(),
                    session.getS3UploadId(),
                    session.getDeclaredSize(),
                    expectedChecksum,
                    validatedParts,
                    null
            );
        });

        if (prep != null && prep.expiredMsg() != null) {
            throw new InvalidRequestException(prep.expiredMsg());
        }

        // Phase B (external storage I/O outside DB transaction): assemble & verify object size + SHA-256.
        S3Service.CompletedMultipartResult storageResult;
        try {
            storageResult = s3Service.completeMultipartUpload(
                    prep.s3Key(),
                    prep.s3UploadId(),
                    prep.declaredSize(),
                    prep.parts(),
                    prep.expectedChecksum()
            );
        } catch (RuntimeException ex) {
            markFailedAndRelease(prep.sessionPk(), true, false);
            throw ex;
        }

        // Phase C (final DB tx): persist File / FileVersion and release reservation.
        try {
            return txTemplate.execute(tx -> {
                MultipartUploadSession session = sessionRepository.findById(prep.sessionPk())
                        .orElseThrow(() -> new ResourceNotFoundException("Upload session not found"));

                File targetFile = null;
                if (prep.targetFileId() != null) {
                    fileRepository.findByIdForUpdate(prep.targetFileId());
                    targetFile = fileService.getEditableFile(prep.targetFileId(), actorId);
                }
                User quotaOwner = fileService.lockOwner(prep.quotaOwnerId());

                FileResponse response;
                if (targetFile == null) {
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
                    file.setOwner(quotaOwner);
                    file.setFolder(destinationFolder);
                    file.setCurrentVersion(1);

                    File saved = fileRepository.saveAndFlush(file);

                    FileVersion firstVersion = new FileVersion();
                    firstVersion.setFile(saved);
                    firstVersion.setVersionNumber(1);
                    firstVersion.setS3Key(session.getS3Key());
                    firstVersion.setS3VersionId(storageResult.versionId());
                    firstVersion.setContentType(session.getContentType());
                    firstVersion.setSize(saved.getSize());
                    firstVersion.setChecksum(storageResult.checksum());
                    fileVersionRepository.saveAndFlush(firstVersion);

                    activityLogService.log(quotaOwner, ActivityAction.UPLOAD, "Uploaded " + saved.getOriginalName());
                    response = FileResponse.from(saved);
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
                    fileVersionRepository.saveAndFlush(newVersion);

                    targetFile.setS3Key(session.getS3Key());
                    targetFile.setSize(storageResult.sizeBytes());
                    targetFile.setChecksum(storageResult.checksum());
                    targetFile.setContentType(session.getContentType());
                    targetFile.setCurrentVersion(nextVersion);
                    File saved = fileRepository.saveAndFlush(targetFile);

                    User actor = userRepository.findById(actorId)
                            .orElseThrow(() -> new ResourceNotFoundException("User not found"));
                    activityLogService.log(actor, ActivityAction.UPLOAD,
                            "Uploaded a new version of \"" + targetFile.getOriginalName() + "\" (v" + nextVersion + ")");
                    response = FileResponse.from(saved);
                }

                session.setStatus(MultipartUploadStatus.COMPLETED);
                session.setReservedBytesActive(false);
                session.setCompletedAt(LocalDateTime.now());
                sessionRepository.save(session);
                partRepository.deleteBySessionId(session.getId());

                return response;
            });
        } catch (RuntimeException ex) {
            markFailedAndRelease(prep.sessionPk(), false, true);
            throw ex;
        }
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

    private MultipartUploadSession lockOwnedSession(String sessionId, Long actorId) {
        return sessionRepository.findBySessionIdAndOwnerIdForUpdate(sessionId, actorId)
                .or(() -> sessionRepository.findBySessionIdAndOwnerId(sessionId, actorId))
                .orElseThrow(() -> new ResourceNotFoundException("Upload session not found"));
    }

    private String checkActiveOrMarkExpired(MultipartUploadSession session) {
        if (session.getStatus() == MultipartUploadStatus.COMPLETED) {
            throw new InvalidRequestException("Upload session is already completed.");
        }
        if (session.getStatus() == MultipartUploadStatus.COMPLETING) {
            throw new InvalidRequestException("Upload completion is already in progress.");
        }
        if (session.getStatus() == MultipartUploadStatus.ABORTED) {
            throw new InvalidRequestException("Upload session was aborted.");
        }
        if (session.getStatus() == MultipartUploadStatus.FAILED) {
            throw new InvalidRequestException("Upload session has failed and cannot be resumed.");
        }
        if (session.getStatus() == MultipartUploadStatus.EXPIRED) {
            return "Upload session has expired.";
        }
        if (!session.getExpiresAt().isAfter(LocalDateTime.now())) {
            safeAbortStorage(session.getS3Key(), session.getS3UploadId());
            partRepository.deleteBySessionId(session.getId());
            session.setStatus(MultipartUploadStatus.EXPIRED);
            session.setReservedBytesActive(false);
            sessionRepository.save(session);
            return "Upload session has expired.";
        }
        return null;
    }

    private void expireStaleSessionsForOwner(Long quotaOwnerId) {
        List<MultipartUploadSession> stale = sessionRepository.findExpiredActiveSessionsForOwner(
                quotaOwnerId, LocalDateTime.now());
        for (MultipartUploadSession s : stale) {
            safeAbortStorage(s.getS3Key(), s.getS3UploadId());
            partRepository.deleteBySessionId(s.getId());
            s.setStatus(MultipartUploadStatus.EXPIRED);
            s.setReservedBytesActive(false);
            sessionRepository.save(s);
        }
    }

    private void markFailedAndRelease(Long sessionPk, boolean abortMultipart, boolean deleteCompletedObject) {
        try {
            txTemplate.executeWithoutResult(tx -> sessionRepository.findById(sessionPk).ifPresent(s -> {
                if (abortMultipart) {
                    safeAbortStorage(s.getS3Key(), s.getS3UploadId());
                }
                if (deleteCompletedObject) {
                    safeDeleteCompletedObject(s.getS3Key());
                }
                partRepository.deleteBySessionId(s.getId());
                s.setStatus(MultipartUploadStatus.FAILED);
                s.setReservedBytesActive(false);
                sessionRepository.save(s);
            }));
        } catch (RuntimeException cleanupEx) {
            log.error("Failed to release multipart session {}", sessionPk, cleanupEx);
        }
    }

    private boolean expireSessionById(Long sessionPk) {
        Optional<MultipartUploadSession> opt = sessionRepository.findById(sessionPk);
        if (opt.isEmpty()) {
            return false;
        }
        MultipartUploadSession s = opt.get();
        if (!s.isReservedBytesActive() || s.getExpiresAt().isAfter(LocalDateTime.now())) {
            return false;
        }
        safeAbortStorage(s.getS3Key(), s.getS3UploadId());
        partRepository.deleteBySessionId(s.getId());
        s.setStatus(MultipartUploadStatus.EXPIRED);
        s.setReservedBytesActive(false);
        sessionRepository.save(s);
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

    private void safeAbortStorage(String s3Key, String uploadId) {
        try {
            s3Service.abortMultipartUpload(s3Key, uploadId);
        } catch (RuntimeException ex) {
            log.warn("Failed to abort multipart upload {} for key {}", uploadId, s3Key, ex);
        }
    }

    private void safeDeleteCompletedObject(String s3Key) {
        try {
            s3Service.deleteObject(s3Key);
        } catch (RuntimeException ex) {
            log.error("Failed to delete completed storage object '{}' after DB failure", s3Key, ex);
        }
    }
}
