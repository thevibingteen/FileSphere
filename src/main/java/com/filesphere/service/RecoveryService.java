package com.filesphere.service;

import com.filesphere.config.IntegrityProperties;
import com.filesphere.dto.*;
import com.filesphere.entity.*;
import com.filesphere.exception.IntegrityViolationException;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.exception.StorageQuotaExceededException;
import com.filesphere.repository.*;
import com.filesphere.util.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Orchestrates SHA-256 verified recovery checkpoints, storage retention across
 * deletions, verify-before-restore disaster recovery, and centralized Recovery
 * Center reporting/audit APIs.
 */
@Service
public class RecoveryService {

    private static final Logger log = LoggerFactory.getLogger(RecoveryService.class);
    private static final DateTimeFormatter RECOVERED_SUFFIX_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private final RecoveryCheckpointRepository checkpointRepository;
    private final IntegrityIncidentRepository incidentRepository;
    private final RecoveryAuditLogRepository auditLogRepository;
    private final FileRepository fileRepository;
    private final FileVersionRepository fileVersionRepository;
    private final FolderRepository folderRepository;
    private final UserRepository userRepository;
    private final ActivityLogService activityLogService;
    private final IntegrityVerificationService verificationService;
    private final S3Service s3Service;
    private final IntegrityProperties properties;
    private final RansomwareDetectionService ransomwareDetectionService;
    private final ProtectiveModeService protectiveModeService;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate requiresNewTx;
    private final Clock clock;

    @Autowired
    public RecoveryService(RecoveryCheckpointRepository checkpointRepository,
                           IntegrityIncidentRepository incidentRepository,
                           RecoveryAuditLogRepository auditLogRepository,
                           FileRepository fileRepository,
                           FileVersionRepository fileVersionRepository,
                           FolderRepository folderRepository,
                           UserRepository userRepository,
                           ActivityLogService activityLogService,
                           IntegrityVerificationService verificationService,
                           S3Service s3Service,
                           IntegrityProperties properties,
                           RansomwareDetectionService ransomwareDetectionService,
                           ProtectiveModeService protectiveModeService,
                           PlatformTransactionManager transactionManager,
                           Clock clock) {
        this.checkpointRepository = checkpointRepository;
        this.incidentRepository = incidentRepository;
        this.auditLogRepository = auditLogRepository;
        this.fileRepository = fileRepository;
        this.fileVersionRepository = fileVersionRepository;
        this.folderRepository = folderRepository;
        this.userRepository = userRepository;
        this.activityLogService = activityLogService;
        this.verificationService = verificationService;
        this.s3Service = s3Service;
        this.properties = properties;
        this.ransomwareDetectionService = ransomwareDetectionService;
        this.protectiveModeService = protectiveModeService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Evaluates trust eligibility after an upload/version transaction commits and creates
     * an automatic VERIFIED RECOVERY POINT checkpoint only when the account is NOT in
     * Protective Mode and risk score is below the configured threshold.
     */
    public Optional<RecoveryCheckpointResponse> evaluateAndCreateCheckpoint(Long ownerId,
                                                                            Long fileId,
                                                                            Long fileVersionId,
                                                                            String provenance) {
        if (!properties.isEnabled() || ownerId == null || fileId == null) {
            return Optional.empty();
        }
        try {
            RecoveryCheckpoint created = requiresNewTx.execute(tx ->
                    createCheckpointInTx(ownerId, fileId, fileVersionId, provenance));
            return Optional.ofNullable(created).map(RecoveryCheckpointResponse::from);
        } catch (RuntimeException ex) {
            log.warn("Could not evaluate recovery checkpoint for file {} version {}: {}",
                    fileId, fileVersionId, ex.getMessage());
            return Optional.empty();
        }
    }

    private RecoveryCheckpoint createCheckpointInTx(Long ownerId,
                                                    Long fileId,
                                                    Long fileVersionId,
                                                    String provenance) {
        File file = fileRepository.findByIdAndOwnerId(fileId, ownerId).orElse(null);
        if (file == null) {
            return null;
        }
        FileVersion fv = resolveTargetVersion(file, fileVersionId);
        if (fv == null) {
            return null;
        }

        if (!VerifyingDigestInputStream.isValidSha256Hex(fv.getChecksum())
                || fv.getIntegrityStatus() != IntegrityStatus.VERIFIED) {
            return null;
        }

        boolean protectiveActive = protectiveModeService != null && protectiveModeService.isProtectionActive(ownerId);
        int riskScore = ransomwareDetectionService != null ? ransomwareDetectionService.getCurrentRiskScore(ownerId) : 0;
        Instant now = currentTimestamp();

        if (protectiveActive || riskScore >= properties.getTrustedCheckpointMaxRiskScore()) {
            User owner = userRepository.findById(ownerId).orElse(null);
            recordAudit(ownerId, ownerId, owner != null ? owner.getEmail() : null,
                    RecoveryAuditAction.CHECKPOINT_SKIPPED_UNTRUSTED_STATE,
                    null, file.getId(), fv.getId(), null, null,
                    fv.getIntegrityStatus(), IntegrityFailureReason.NONE, fv.getChecksum(),
                    "Skipped automatic recovery checkpoint for \"" + file.getOriginalName()
                            + "\" v" + fv.getVersionNumber() + ": riskScore=" + riskScore
                            + " (required <" + properties.getTrustedCheckpointMaxRiskScore()
                            + "), protectiveModeActive=" + protectiveActive + ".",
                    now);
            return null;
        }

        Optional<RecoveryCheckpoint> existingOpt = checkpointRepository
                .findFirstByOwnerIdAndSourceFileIdAndS3KeyAndRecoveryStatusNotOrderByVersionNumberDescIdDesc(
                        ownerId, file.getId(), fv.getS3Key(), CheckpointRecoveryStatus.EXPIRED);
        if (existingOpt.isPresent()) {
            return existingOpt.get();
        }

        RecoveryCheckpoint cp = new RecoveryCheckpoint();
        cp.setOwnerId(ownerId);
        cp.setSourceFileId(file.getId());
        cp.setSourceFileVersionId(fv.getId());
        cp.setSourceFolderId(file.getFolder() != null ? file.getFolder().getId() : null);
        cp.setOriginalName(file.getOriginalName());
        cp.setContentType(fv.getContentType() != null && !fv.getContentType().isBlank()
                ? fv.getContentType()
                : (file.getContentType() != null ? file.getContentType() : "application/octet-stream"));
        cp.setSizeBytes(fv.getSize() != null ? fv.getSize() : (file.getSize() != null ? file.getSize() : 0L));
        cp.setS3Key(fv.getS3Key());
        cp.setS3VersionId(fv.getS3VersionId());
        cp.setExpectedChecksum(fv.getChecksum().toLowerCase(Locale.ROOT));
        cp.setChecksumAlgorithm("SHA-256");
        cp.setVersionNumber(fv.getVersionNumber());
        cp.setIntegrityStatus(IntegrityStatus.VERIFIED);
        cp.setRecoveryStatus(CheckpointRecoveryStatus.ACTIVE);
        cp.setSourceFileDeleted(file.isDeleted());
        cp.setTrustLabel(RecoveryCheckpoint.TRUST_LABEL_VERIFIED_RECOVERY_POINT);
        cp.setCreationRiskScore(riskScore);
        cp.setProvenance(provenance != null ? provenance : "UPLOAD");
        cp.setLastFailureReason(IntegrityFailureReason.NONE);
        cp.setLastVerifiedAt(now);
        cp.setExpiresAt(now.plus(properties.getDefaultRetentionDays(), ChronoUnit.DAYS));

        RecoveryCheckpoint saved = checkpointRepository.saveAndFlush(cp);

        User owner = userRepository.findById(ownerId).orElse(null);
        recordAudit(ownerId, ownerId, owner != null ? owner.getEmail() : null,
                RecoveryAuditAction.CHECKPOINT_CREATED,
                saved.getId(), file.getId(), fv.getId(), null, null,
                IntegrityStatus.VERIFIED, IntegrityFailureReason.NONE, saved.getExpectedChecksum(),
                "Created VERIFIED RECOVERY POINT #" + saved.getId() + " for \"" + file.getOriginalName()
                        + "\" v" + fv.getVersionNumber() + " (provenance=" + saved.getProvenance()
                        + ", riskScore=" + riskScore + ").",
                now);
        return saved;
    }

    private FileVersion resolveTargetVersion(File file, Long fileVersionId) {
        if (fileVersionId != null) {
            return fileVersionRepository.findById(fileVersionId)
                    .filter(v -> v.getFile().getId().equals(file.getId()))
                    .orElse(null);
        }
        return fileVersionRepository.findByFileIdAndS3Key(file.getId(), file.getS3Key())
                .orElseGet(() -> fileVersionRepository.findByFileIdOrderByVersionNumberDesc(file.getId())
                        .stream().findFirst().orElse(null));
    }

    /**
     * Marks non-expired checkpoints belonging to a deleted/restored file inside the
     * caller's transaction so Recovery Center accurately reflects source file state.
     */
    public void markSourceFileDeletedState(Long ownerId, Long fileId, boolean deleted) {
        if (ownerId == null || fileId == null) {
            return;
        }
        Instant now = currentTimestamp();
        checkpointRepository.updateSourceFileDeletedState(
                ownerId, fileId, deleted, deleted ? now : null, now, CheckpointRecoveryStatus.EXPIRED);
    }

    /**
     * Excludes backing storage keys still protected by non-expired recovery checkpoints
     * so emptying Trash never destroys recoverable backup objects prematurely.
     */
    public Set<String> filterDeletableStorageKeys(Collection<String> candidateKeys) {
        if (candidateKeys == null || candidateKeys.isEmpty()) {
            return Set.of();
        }
        if (!properties.isEnabled() || !properties.isRetainCheckpointsOnPermanentDelete()) {
            return new LinkedHashSet<>(candidateKeys);
        }
        List<String> retained = checkpointRepository.findRetainedS3Keys(
                candidateKeys, CheckpointRecoveryStatus.EXPIRED, currentTimestamp());
        if (retained == null || retained.isEmpty()) {
            return new LinkedHashSet<>(candidateKeys);
        }
        Set<String> retainedSet = new HashSet<>(retained);
        Set<String> deletable = new LinkedHashSet<>();
        for (String key : candidateKeys) {
            if (!retainedSet.contains(key)) {
                deletable.add(key);
            }
        }
        return deletable;
    }

    /**
     * Non-destructive disaster recovery restore:
     * 1. Validates ownership and checkpoint status.
     * 2. Streams backing object bytes and verifies full SHA-256 BEFORE modifying active DB records.
     * 3. Restores into existing File (creating a NEW FileVersion, preserving prior history) or
     *    recreates a new File record when the original was permanently purged.
     * 4. Allowed even while Automatic Protective Mode is ACTIVE; never releases Protective Mode
     *    and never emits ransomware detection signals.
     */
    public RestoreCheckpointResponse restoreCheckpoint(Long checkpointId,
                                                       Long ownerId,
                                                       RestoreCheckpointRequest request) {
        RecoveryCheckpoint preCheck = checkpointRepository.findByIdAndOwnerId(checkpointId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("Recovery checkpoint not found"));

        Instant now = currentTimestamp();
        if (preCheck.getRecoveryStatus() == CheckpointRecoveryStatus.EXPIRED
                || (preCheck.getExpiresAt() != null && !preCheck.getExpiresAt().isAfter(now))) {
            throw new IntegrityViolationException(
                    org.springframework.http.HttpStatus.GONE,
                    "CHECKPOINT_EXPIRED",
                    IntegrityFailureReason.NONE,
                    "Recovery checkpoint #" + checkpointId + " has expired and is no longer restorable.",
                    preCheck.getSourceFileId(),
                    checkpointId,
                    preCheck.getExpectedChecksum(),
                    null);
        }

        // Verify raw storage bytes in full streaming mode BEFORE any restore DB mutation.
        IntegrityVerificationService.StreamVerificationOutcome verifiedOutcome =
                verificationService.verifyBeforeRestore(preCheck, ownerId);

        boolean protectiveRemainedActive = protectiveModeService != null
                && protectiveModeService.isProtectionActive(ownerId);

        RestoreCheckpointResponse result = txTemplate.execute(tx ->
                commitVerifiedRestoreInTx(checkpointId, ownerId, request, verifiedOutcome, protectiveRemainedActive));

        if (result == null) {
            throw new IllegalStateException("Restore transaction returned no result");
        }
        return result;
    }

    private RestoreCheckpointResponse commitVerifiedRestoreInTx(
            Long checkpointId,
            Long ownerId,
            RestoreCheckpointRequest request,
            IntegrityVerificationService.StreamVerificationOutcome verifiedOutcome,
            boolean protectiveRemainedActive) {

        Instant now = currentTimestamp();
        RecoveryCheckpoint cp = checkpointRepository.findByIdForUpdate(checkpointId)
                .filter(c -> c.getOwnerId().equals(ownerId))
                .orElseThrow(() -> new ResourceNotFoundException("Recovery checkpoint not found"));

        if (cp.getRecoveryStatus() == CheckpointRecoveryStatus.EXPIRED) {
            throw new IntegrityViolationException(
                    org.springframework.http.HttpStatus.GONE,
                    "CHECKPOINT_EXPIRED",
                    IntegrityFailureReason.NONE,
                    "Recovery checkpoint #" + checkpointId + " has expired.",
                    cp.getSourceFileId(), checkpointId, cp.getExpectedChecksum(), null);
        }

        User owner = userRepository.findByIdForUpdate(ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        DestinationResolution destination = resolveRestoreDestination(ownerId, cp, request);

        // Identify target existing file record if it still exists (or was previously restored onto).
        File targetFile = locateReusableTargetFile(ownerId, cp);

        boolean createdNewRecord = false;
        int restoredVersionNumber;
        File savedFile;

        if (targetFile != null) {
            targetFile = fileRepository.findByIdForUpdate(targetFile.getId()).orElse(targetFile);
            if (targetFile.isDeleted()) {
                targetFile.setDeleted(false);
                targetFile.setDeletedAt(null);
                targetFile.setFolder(destination.folder());
            } else if (request != null && request.getTargetFolderId() != null) {
                targetFile.setFolder(destination.folder());
            }

            if (request != null && request.getTargetFilename() != null && !request.getTargetFilename().isBlank()) {
                targetFile.setOriginalName(FileUtils.cleanDisplayName(request.getTargetFilename()));
            }

            int nextVer = targetFile.getCurrentVersion() + 1;
            restoredVersionNumber = nextVer;

            FileVersion restoredVersion = new FileVersion();
            restoredVersion.setFile(targetFile);
            restoredVersion.setVersionNumber(nextVer);
            restoredVersion.setS3Key(cp.getS3Key());
            restoredVersion.setS3VersionId(cp.getS3VersionId());
            restoredVersion.setContentType(cp.getContentType());
            restoredVersion.setSize(verifiedOutcome.actualSizeBytes());
            restoredVersion.setChecksum(verifiedOutcome.computedChecksum());
            restoredVersion.setChecksumAlgorithm("SHA-256");
            restoredVersion.setIntegrityStatus(IntegrityStatus.VERIFIED);
            restoredVersion.setLastVerifiedAt(now);
            restoredVersion.setIntegrityMessage("Restored from verified recovery checkpoint #" + cp.getId());
            fileVersionRepository.saveAndFlush(restoredVersion);

            targetFile.setS3Key(cp.getS3Key());
            targetFile.setContentType(cp.getContentType());
            targetFile.setSize(verifiedOutcome.actualSizeBytes());
            targetFile.setChecksum(verifiedOutcome.computedChecksum());
            targetFile.setChecksumAlgorithm("SHA-256");
            targetFile.setIntegrityStatus(IntegrityStatus.VERIFIED);
            targetFile.setLastVerifiedAt(now);
            targetFile.setIntegrityMessage("Restored from verified recovery checkpoint #" + cp.getId());
            targetFile.setCurrentVersion(nextVer);
            savedFile = fileRepository.saveAndFlush(targetFile);
        } else {
            // Original File row was permanently purged; enforce owner storage quota on re-materialization.
            assertOwnerWithinQuota(owner, verifiedOutcome.actualSizeBytes());

            String requestedName = (request != null && request.getTargetFilename() != null && !request.getTargetFilename().isBlank())
                    ? FileUtils.cleanDisplayName(request.getTargetFilename())
                    : cp.getOriginalName();
            String safeFinalName = disambiguateFilename(ownerId, destination.folder(), requestedName, now);

            createdNewRecord = true;
            restoredVersionNumber = 1;

            File recreated = new File();
            recreated.setOriginalName(safeFinalName);
            recreated.setS3Key(cp.getS3Key());
            recreated.setContentType(cp.getContentType());
            recreated.setSize(verifiedOutcome.actualSizeBytes());
            recreated.setChecksum(verifiedOutcome.computedChecksum());
            recreated.setChecksumAlgorithm("SHA-256");
            recreated.setIntegrityStatus(IntegrityStatus.VERIFIED);
            recreated.setLastVerifiedAt(now);
            recreated.setIntegrityMessage("Recovered after permanent deletion from verified checkpoint #" + cp.getId());
            recreated.setOwner(owner);
            recreated.setFolder(destination.folder());
            recreated.setCurrentVersion(1);
            savedFile = fileRepository.saveAndFlush(recreated);

            FileVersion firstVersion = new FileVersion();
            firstVersion.setFile(savedFile);
            firstVersion.setVersionNumber(1);
            firstVersion.setS3Key(cp.getS3Key());
            firstVersion.setS3VersionId(cp.getS3VersionId());
            firstVersion.setContentType(cp.getContentType());
            firstVersion.setSize(verifiedOutcome.actualSizeBytes());
            firstVersion.setChecksum(verifiedOutcome.computedChecksum());
            firstVersion.setChecksumAlgorithm("SHA-256");
            firstVersion.setIntegrityStatus(IntegrityStatus.VERIFIED);
            firstVersion.setLastVerifiedAt(now);
            firstVersion.setIntegrityMessage("Recovered from verified checkpoint #" + cp.getId());
            fileVersionRepository.saveAndFlush(firstVersion);
        }

        cp.setRecoveryStatus(CheckpointRecoveryStatus.RESTORED);
        cp.setIntegrityStatus(IntegrityStatus.VERIFIED);
        cp.setLastFailureReason(IntegrityFailureReason.NONE);
        cp.setLastErrorMessage(null);
        cp.setLastVerifiedAt(now);
        cp.setRestoredCount(cp.getRestoredCount() + 1);
        cp.setLastRestoredAt(now);
        cp.setLastRestoredFileId(savedFile.getId());
        cp.setSourceFileId(savedFile.getId());
        cp.setSourceFileDeleted(false);
        cp.setSourceFileDeletedAt(null);
        checkpointRepository.saveAndFlush(cp);

        String reasonSuffix = (request != null && request.getReason() != null && !request.getReason().isBlank())
                ? " (" + request.getReason().trim() + ")"
                : "";
        String actionMessage = "Restored \"" + savedFile.getOriginalName() + "\" as v" + restoredVersionNumber
                + " from VERIFIED RECOVERY POINT #" + cp.getId()
                + (destination.originalFolderUnavailable() ? " (original folder deleted; restored to My Drive root)" : "")
                + reasonSuffix;

        activityLogService.log(owner, ActivityAction.RECOVERY_RESTORE, actionMessage);
        recordAudit(ownerId, ownerId, owner.getEmail(),
                RecoveryAuditAction.RESTORE_SUCCEEDED,
                cp.getId(), savedFile.getId(), cp.getSourceFileVersionId(),
                savedFile.getId(), restoredVersionNumber,
                IntegrityStatus.VERIFIED, IntegrityFailureReason.NONE, verifiedOutcome.computedChecksum(),
                actionMessage, now);

        return new RestoreCheckpointResponse(
                cp.getId(),
                savedFile.getId(),
                savedFile.getOriginalName(),
                restoredVersionNumber,
                verifiedOutcome.computedChecksum(),
                verifiedOutcome.actualSizeBytes(),
                IntegrityStatus.VERIFIED,
                createdNewRecord,
                destination.originalFolderUnavailable(),
                protectiveRemainedActive,
                now,
                actionMessage
        );
    }

    /**
     * Explicitly purges a recovery checkpoint when allowed (blocked while Protective Mode
     * is ACTIVE). Deletes the backing object after commit ONLY if no active File, FileVersion,
     * or other non-expired RecoveryCheckpoint still references that s3Key.
     */
    public void purgeCheckpoint(Long checkpointId, Long ownerId) {
        if (protectiveModeService != null) {
            protectiveModeService.assertOperationAllowed(ownerId, ProtectedOperation.PERMANENT_DELETE, checkpointId);
        }
        txTemplate.executeWithoutResult(tx -> {
            RecoveryCheckpoint cp = checkpointRepository.findByIdForUpdate(checkpointId)
                    .filter(c -> c.getOwnerId().equals(ownerId))
                    .orElseThrow(() -> new ResourceNotFoundException("Recovery checkpoint not found"));

            Instant now = currentTimestamp();
            String s3Key = cp.getS3Key();
            String name = cp.getOriginalName();
            cp.setRecoveryStatus(CheckpointRecoveryStatus.EXPIRED);
            cp.setExpiresAt(now);
            checkpointRepository.saveAndFlush(cp);

            User actor = userRepository.findById(ownerId).orElse(null);
            recordAudit(ownerId, ownerId, actor != null ? actor.getEmail() : null,
                    RecoveryAuditAction.CHECKPOINT_PURGED,
                    cp.getId(), cp.getSourceFileId(), cp.getSourceFileVersionId(),
                    null, null, cp.getIntegrityStatus(), cp.getLastFailureReason(),
                    cp.getExpectedChecksum(),
                    "Explicitly purged recovery checkpoint #" + cp.getId() + " (\"" + name + "\").",
                    now);

            boolean stillReferenced = fileRepository.existsByS3Key(s3Key)
                    || fileVersionRepository.existsByS3Key(s3Key)
                    || checkpointRepository.existsRetainedByS3KeyExcluding(
                    s3Key, cp.getId(), CheckpointRecoveryStatus.EXPIRED, now);
            if (!stillReferenced) {
                deleteStorageObjectAfterCommit(s3Key);
            }
        });
    }

    @Transactional(readOnly = true)
    public RecoverySummaryResponse getSummary(Long ownerId) {
        Instant now = currentTimestamp();
        long total = checkpointRepository.countByOwnerIdAndRecoveryStatusNot(ownerId, CheckpointRecoveryStatus.EXPIRED);
        long verified = checkpointRepository.countByOwnerIdAndIntegrityStatusAndRecoveryStatusNot(
                ownerId, IntegrityStatus.VERIFIED, CheckpointRecoveryStatus.EXPIRED);
        long unverified = checkpointRepository.countByOwnerIdAndIntegrityStatusAndRecoveryStatusNot(
                ownerId, IntegrityStatus.UNVERIFIED, CheckpointRecoveryStatus.EXPIRED);
        long corrupted = checkpointRepository.countByOwnerIdAndIntegrityStatusAndRecoveryStatusNot(
                ownerId, IntegrityStatus.CORRUPTED, CheckpointRecoveryStatus.EXPIRED);
        long restored = checkpointRepository.countByOwnerIdAndRecoveryStatus(ownerId, CheckpointRecoveryStatus.RESTORED);
        long recoverableDeleted = checkpointRepository.countByOwnerIdAndSourceFileDeletedTrueAndRecoveryStatusNot(
                ownerId, CheckpointRecoveryStatus.EXPIRED);
        long openIncidents = incidentRepository.countByOwnerIdAndStatus(ownerId, IntegrityIncidentStatus.OPEN);
        long resolvedIncidents = incidentRepository.countByOwnerIdAndStatus(ownerId, IntegrityIncidentStatus.RESOLVED);

        return new RecoverySummaryResponse(
                properties.isEnabled(),
                properties.getTrustedCheckpointMaxRiskScore(),
                properties.isRetainCheckpointsOnPermanentDelete(),
                total,
                verified,
                unverified,
                corrupted,
                restored,
                recoverableDeleted,
                openIncidents,
                resolvedIncidents,
                now
        );
    }

    @Transactional(readOnly = true)
    public RecoveryCheckpointPageResponse listCheckpoints(Long ownerId,
                                                          int page,
                                                          int size,
                                                          IntegrityStatus integrityFilter,
                                                          CheckpointRecoveryStatus statusFilter) {
        PageRequest pageable = PageRequest.of(page, size);
        Page<RecoveryCheckpoint> result;
        if (integrityFilter != null && statusFilter != null) {
            result = checkpointRepository.findByOwnerIdAndIntegrityStatusAndRecoveryStatusOrderByCreatedAtDescIdDesc(
                    ownerId, integrityFilter, statusFilter, pageable);
        } else if (integrityFilter != null) {
            result = checkpointRepository.findByOwnerIdAndIntegrityStatusOrderByCreatedAtDescIdDesc(
                    ownerId, integrityFilter, pageable);
        } else if (statusFilter != null) {
            result = checkpointRepository.findByOwnerIdAndRecoveryStatusOrderByCreatedAtDescIdDesc(
                    ownerId, statusFilter, pageable);
        } else {
            result = checkpointRepository.findByOwnerIdOrderByCreatedAtDescIdDesc(ownerId, pageable);
        }

        List<RecoveryCheckpointResponse> items = result.getContent().stream()
                .map(RecoveryCheckpointResponse::from)
                .toList();
        return new RecoveryCheckpointPageResponse(
                items, result.getNumber(), result.getSize(),
                result.getTotalElements(), result.getTotalPages(),
                result.hasNext(), result.hasPrevious());
    }

    @Transactional(readOnly = true)
    public RecoveryCheckpointResponse getCheckpoint(Long checkpointId, Long ownerId) {
        RecoveryCheckpoint cp = checkpointRepository.findByIdAndOwnerId(checkpointId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("Recovery checkpoint not found"));
        return RecoveryCheckpointResponse.from(cp);
    }

    @Transactional(readOnly = true)
    public IntegrityIncidentPageResponse listIncidents(Long ownerId,
                                                       int page,
                                                       int size,
                                                       IntegrityIncidentStatus statusFilter) {
        PageRequest pageable = PageRequest.of(page, size);
        Page<IntegrityIncident> result = (statusFilter == null)
                ? incidentRepository.findByOwnerIdOrderByLastDetectedAtDescIdDesc(ownerId, pageable)
                : incidentRepository.findByOwnerIdAndStatusOrderByLastDetectedAtDescIdDesc(ownerId, statusFilter, pageable);
        List<IntegrityIncidentResponse> items = result.getContent().stream()
                .map(IntegrityIncidentResponse::from)
                .toList();
        return new IntegrityIncidentPageResponse(
                items, result.getNumber(), result.getSize(),
                result.getTotalElements(), result.getTotalPages(),
                result.hasNext(), result.hasPrevious());
    }

    @Transactional(readOnly = true)
    public RecoveryAuditPageResponse listHistory(Long ownerId, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size);
        Page<RecoveryAuditLog> result = auditLogRepository.findByOwnerIdOrderByOccurredAtDescIdDesc(ownerId, pageable);
        List<RecoveryAuditResponse> items = result.getContent().stream()
                .map(RecoveryAuditResponse::from)
                .toList();
        return new RecoveryAuditPageResponse(
                items, result.getNumber(), result.getSize(),
                result.getTotalElements(), result.getTotalPages(),
                result.hasNext(), result.hasPrevious());
    }

    private File locateReusableTargetFile(Long ownerId, RecoveryCheckpoint cp) {
        if (cp.getSourceFileId() != null) {
            Optional<File> direct = fileRepository.findByIdAndOwnerId(cp.getSourceFileId(), ownerId);
            if (direct.isPresent()) {
                return direct.get();
            }
        }
        if (cp.getLastRestoredFileId() != null) {
            Optional<File> previousRestored = fileRepository.findByIdAndOwnerId(cp.getLastRestoredFileId(), ownerId);
            if (previousRestored.isPresent()) {
                return previousRestored.get();
            }
        }
        return fileRepository.findByS3Key(cp.getS3Key())
                .filter(f -> f.getOwner().getId().equals(ownerId))
                .orElse(null);
    }

    private DestinationResolution resolveRestoreDestination(Long ownerId,
                                                            RecoveryCheckpoint cp,
                                                            RestoreCheckpointRequest request) {
        if (request != null && request.getTargetFolderId() != null) {
            Folder explicitFolder = folderRepository.findByIdAndOwnerIdAndDeletedFalse(request.getTargetFolderId(), ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Target folder not found"));
            return new DestinationResolution(explicitFolder, false);
        }
        if (cp.getSourceFolderId() != null) {
            Optional<Folder> original = folderRepository.findByIdAndOwnerIdAndDeletedFalse(cp.getSourceFolderId(), ownerId);
            if (original.isPresent()) {
                return new DestinationResolution(original.get(), false);
            }
            return new DestinationResolution(null, true);
        }
        return new DestinationResolution(null, false);
    }

    private String disambiguateFilename(Long ownerId, Folder folder, String requestedName, Instant now) {
        List<File> siblings = (folder == null)
                ? fileRepository.findByOwnerIdAndFolderIsNullAndDeletedFalse(ownerId)
                : fileRepository.findByOwnerIdAndFolderIdAndDeletedFalse(ownerId, folder.getId());
        boolean collision = siblings.stream()
                .anyMatch(f -> f.getOriginalName() != null && f.getOriginalName().equalsIgnoreCase(requestedName));
        if (!collision) {
            return requestedName;
        }
        String suffix = " (recovered " + RECOVERED_SUFFIX_FORMAT.format(now) + ")";
        int dotIdx = requestedName.lastIndexOf('.');
        String candidate = (dotIdx > 0)
                ? requestedName.substring(0, dotIdx) + suffix + requestedName.substring(dotIdx)
                : requestedName + suffix;
        if (candidate.length() > 255) {
            candidate = candidate.substring(0, 255);
        }
        return candidate;
    }

    private void assertOwnerWithinQuota(User owner, long additionalBytes) {
        long quota = owner.getStorageQuotaBytes();
        if (quota <= 0) {
            return;
        }
        long used = Math.max(0L, fileRepository.sumRetainedBytesByOwner(owner.getId()));
        if (used + additionalBytes > quota) {
            throw new StorageQuotaExceededException(
                    "Storage quota exceeded (" + used + " of " + quota + " bytes used).");
        }
    }

    private void deleteStorageObjectAfterCommit(String s3Key) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    s3Service.deleteObject(s3Key);
                }
            });
            return;
        }
        s3Service.deleteObject(s3Key);
    }

    private void recordAudit(Long ownerId,
                             Long actorId,
                             String actorEmail,
                             RecoveryAuditAction action,
                             Long checkpointId,
                             Long fileId,
                             Long fileVersionId,
                             Long restoredFileId,
                             Integer restoredVersionNumber,
                             IntegrityStatus integrityStatus,
                             IntegrityFailureReason failureReason,
                             String verifiedChecksum,
                             String details,
                             Instant now) {
        RecoveryAuditLog entry = new RecoveryAuditLog();
        entry.setOwnerId(ownerId);
        entry.setActorId(actorId);
        entry.setActorEmail(actorEmail);
        entry.setAction(action);
        entry.setCheckpointId(checkpointId);
        entry.setFileId(fileId);
        entry.setFileVersionId(fileVersionId);
        entry.setRestoredFileId(restoredFileId);
        entry.setRestoredVersionNumber(restoredVersionNumber);
        entry.setIntegrityStatus(integrityStatus);
        entry.setFailureReason(failureReason);
        entry.setVerifiedChecksum(verifiedChecksum);
        entry.setDetails(details != null && details.length() > 980 ? details.substring(0, 980) : details);
        entry.setOccurredAt(now);
        auditLogRepository.save(entry);
    }

    private Instant currentTimestamp() {
        return Instant.now(clock);
    }

    private record DestinationResolution(Folder folder, boolean originalFolderUnavailable) {
    }
}
