package com.filesphere.service;

import com.filesphere.config.RansomwareDetectionProperties;
import com.filesphere.dto.SecurityAlertPageResponse;
import com.filesphere.dto.SecurityAlertResponse;
import com.filesphere.dto.SecurityStatusResponse;
import com.filesphere.entity.*;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.repository.SecurityAlertRepository;
import com.filesphere.repository.SecurityBehaviorEventRepository;
import com.filesphere.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Deterministic behaviour-based ransomware detection engine.
 *
 * <p>Evaluates committed user file operations over a sliding server-side window
 * (default 5 minutes / 300s) using configurable rules, bounded 0-100 risk scoring,
 * deduplicated persistent {@link SecurityAlert} lifecycle management, and strict
 * actor-scoped authorization.</p>
 */
@Service
public class RansomwareDetectionService {

    private static final Logger log = LoggerFactory.getLogger(RansomwareDetectionService.class);
    private static final int MAX_EXPLANATION_LENGTH = 1480;

    private final SecurityBehaviorEventRepository eventRepository;
    private final SecurityAlertRepository alertRepository;
    private final UserRepository userRepository;
    private final RansomwareDetectionProperties properties;
    private final TransactionTemplate requiresNewTx;
    private final Clock clock;
    private final ProtectiveModeService protectiveModeService;
    private final com.filesphere.repository.IntegrityIncidentRepository integrityIncidentRepository;
    private final com.filesphere.repository.RecoveryCheckpointRepository recoveryCheckpointRepository;

    public RansomwareDetectionService(SecurityBehaviorEventRepository eventRepository,
                                      SecurityAlertRepository alertRepository,
                                      UserRepository userRepository,
                                      RansomwareDetectionProperties properties,
                                      PlatformTransactionManager transactionManager,
                                      Clock clock) {
        this(eventRepository, alertRepository, userRepository, properties, transactionManager, clock, null, null, null);
    }

    public RansomwareDetectionService(SecurityBehaviorEventRepository eventRepository,
                                      SecurityAlertRepository alertRepository,
                                      UserRepository userRepository,
                                      RansomwareDetectionProperties properties,
                                      PlatformTransactionManager transactionManager,
                                      Clock clock,
                                      ProtectiveModeService protectiveModeService) {
        this(eventRepository, alertRepository, userRepository, properties, transactionManager, clock,
                protectiveModeService, null, null);
    }

    @Autowired
    public RansomwareDetectionService(SecurityBehaviorEventRepository eventRepository,
                                      SecurityAlertRepository alertRepository,
                                      UserRepository userRepository,
                                      RansomwareDetectionProperties properties,
                                      PlatformTransactionManager transactionManager,
                                      Clock clock,
                                      ProtectiveModeService protectiveModeService,
                                      com.filesphere.repository.IntegrityIncidentRepository integrityIncidentRepository,
                                      com.filesphere.repository.RecoveryCheckpointRepository recoveryCheckpointRepository) {
        this.eventRepository = eventRepository;
        this.alertRepository = alertRepository;
        this.userRepository = userRepository;
        this.properties = properties;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.protectiveModeService = protectiveModeService;
        this.integrityIncidentRepository = integrityIncidentRepository;
        this.recoveryCheckpointRepository = recoveryCheckpointRepository;
    }

    /**
     * Evaluates the user's current bounded risk score (0-100) consistently with Security Center.
     */
    @Transactional(readOnly = true)
    public int getCurrentRiskScore(Long userId) {
        if (userId == null || !properties.isEnabled()) {
            return 0;
        }
        Instant now = currentTimestamp();
        WindowAssessment assessment = computeWindowAssessment(userId, now);
        int maxOpenScore = alertRepository.findMaxRiskScoreByUserIdAndStatus(userId, AlertStatus.OPEN);
        return Math.max(assessment.riskScore(), maxOpenScore);
    }

    /**
     * Records a committed user file operation idempotently and evaluates whether
     * an alert must be created or updated inside the active deduplication window.
     */
    public Optional<SecurityAlertResponse> processCommittedSignal(SecurityBehaviorSignal signal) {
        if (!properties.isEnabled() || signal == null || signal.backgroundJob()
                || signal.actorUserId() == null || signal.resourceId() == null || signal.category() == null) {
            return Optional.empty();
        }

        Instant now = currentTimestamp();
        boolean inserted = recordEventIdempotently(signal, now);
        if (!inserted) {
            return Optional.empty();
        }

        return evaluateAndPersistAlertWithRetry(signal.actorUserId(), now);
    }

    /**
     * Evaluates current window metrics and active alerts for the authenticated user.
     */
    @Transactional(readOnly = true)
    public SecurityStatusResponse getSecurityStatus(Long userId) {
        if (userId == null) {
            throw new ResourceNotFoundException("User not found");
        }
        Instant now = currentTimestamp();
        WindowAssessment assessment = properties.isEnabled()
                ? computeWindowAssessment(userId, now)
                : WindowAssessment.empty(now, properties);

        long openCount = alertRepository.countByUserIdAndStatus(userId, AlertStatus.OPEN);
        long ackCount = alertRepository.countByUserIdAndStatus(userId, AlertStatus.ACKNOWLEDGED);
        long resolvedCount = alertRepository.countByUserIdAndStatus(userId, AlertStatus.RESOLVED);
        long activeCount = openCount + ackCount;
        int maxOpenScore = alertRepository.findMaxRiskScoreByUserIdAndStatus(userId, AlertStatus.OPEN);

        int overallScore = Math.max(assessment.riskScore(), maxOpenScore);
        AlertSeverity overallSeverity = properties.resolveSeverity(overallScore);

        SecurityStatusResponse status = new SecurityStatusResponse();
        status.setEnabled(properties.isEnabled());
        status.setRiskScore(overallScore);
        status.setWindowRiskScore(assessment.riskScore());
        status.setRiskLevel(overallSeverity);
        status.setMonitoringWindowSeconds(properties.getMonitoringWindowSeconds());
        status.setAlertThreshold(properties.getAlertThreshold());
        status.setActiveAlertsCount(activeCount);
        status.setOpenAlertsCount(openCount);
        status.setAcknowledgedAlertsCount(ackCount);
        status.setResolvedAlertsCount(resolvedCount);
        status.setActiveCategories(assessment.triggeredCategories().stream().map(Enum::name).toList());
        status.setWindowMetrics(new SecurityStatusResponse.WindowMetricsDto(
                assessment.deletedFilesCount(),
                assessment.modifiedFilesCount(),
                assessment.uploadedFilesCount(),
                assessment.uploadedTotalBytes(),
                properties.getMassDeletionThreshold(),
                properties.getRapidModificationThreshold(),
                properties.getUploadCountThreshold(),
                properties.getUploadAggregateSizeBytes(),
                properties.getUploadHighVolumeCountThreshold()
        ));
        status.setSummary(buildStatusSummary(assessment, overallScore, overallSeverity, openCount));
        status.setEvaluatedAt(now);
        if (protectiveModeService != null) {
            status.setProtection(protectiveModeService.getOwnProtectionStatus(userId));
        }
        if (integrityIncidentRepository != null) {
            status.setOpenIntegrityIncidentsCount(
                    integrityIncidentRepository.countByOwnerIdAndStatus(userId, IntegrityIncidentStatus.OPEN));
        }
        if (recoveryCheckpointRepository != null) {
            status.setCorruptedCheckpointsCount(
                    recoveryCheckpointRepository.countByOwnerIdAndIntegrityStatusAndRecoveryStatusNot(
                            userId, IntegrityStatus.CORRUPTED, CheckpointRecoveryStatus.EXPIRED));
            status.setVerifiedCheckpointsCount(
                    recoveryCheckpointRepository.countByOwnerIdAndIntegrityStatusAndRecoveryStatusNot(
                            userId, IntegrityStatus.VERIFIED, CheckpointRecoveryStatus.EXPIRED));
        }
        return status;
    }

    @Transactional(readOnly = true)
    public SecurityAlertPageResponse listAlerts(Long userId, int page, int size, AlertStatus statusFilter) {
        PageRequest pageable = PageRequest.of(page, size);
        Page<SecurityAlert> result = (statusFilter == null)
                ? alertRepository.findByUserIdOrderByLastDetectedAtDescIdDesc(userId, pageable)
                : alertRepository.findByUserIdAndStatusOrderByLastDetectedAtDescIdDesc(userId, statusFilter, pageable);

        List<SecurityAlertResponse> items = result.getContent().stream()
                .map(SecurityAlertResponse::from)
                .toList();

        return new SecurityAlertPageResponse(
                items,
                result.getNumber(),
                result.getSize(),
                result.getTotalElements(),
                result.getTotalPages(),
                result.hasNext(),
                result.hasPrevious()
        );
    }

    @Transactional(readOnly = true)
    public SecurityAlertResponse getAlert(Long alertId, Long userId) {
        SecurityAlert alert = alertRepository.findByIdAndUserId(alertId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Security alert not found"));
        return SecurityAlertResponse.from(alert);
    }

    @Transactional
    public SecurityAlertResponse acknowledgeAlert(Long alertId, Long userId) {
        SecurityAlert alert = alertRepository.findByIdAndUserId(alertId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Security alert not found"));
        if (alert.getStatus() == AlertStatus.RESOLVED) {
            throw new InvalidRequestException("Resolved alerts cannot be acknowledged.");
        }
        if (alert.getStatus() == AlertStatus.OPEN) {
            Instant now = currentTimestamp();
            alert.setStatus(AlertStatus.ACKNOWLEDGED);
            alert.setAcknowledgedAt(now);
            alert.setUpdatedAt(now);
            alert = alertRepository.saveAndFlush(alert);
        }
        return SecurityAlertResponse.from(alert);
    }

    @Transactional
    public SecurityAlertResponse resolveAlert(Long alertId, Long userId) {
        SecurityAlert alert = alertRepository.findByIdAndUserId(alertId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Security alert not found"));
        if (alert.getStatus() != AlertStatus.RESOLVED) {
            Instant now = currentTimestamp();
            long watermark = eventRepository.findMaxIdByActorUserId(userId);
            alert.setStatus(AlertStatus.RESOLVED);
            alert.setResolvedAt(now);
            alert.setResolvedEventWatermark(watermark);
            alert.setActiveDeduplicationKey(null);
            alert.setUpdatedAt(now);
            alert = alertRepository.saveAndFlush(alert);
        }
        return SecurityAlertResponse.from(alert);
    }

    // ---------------- Internal Evaluation & Alert Upsert ----------------

    private boolean recordEventIdempotently(SecurityBehaviorSignal signal, Instant occurredAt) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                Boolean inserted = requiresNewTx.execute(tx -> {
                    if (eventRepository.existsByEventKey(signal.eventKey())) {
                        return Boolean.FALSE;
                    }
                    SecurityBehaviorEvent evt = new SecurityBehaviorEvent();
                    evt.setEventKey(truncateKey(signal.eventKey(), 180));
                    evt.setActorUserId(signal.actorUserId());
                    evt.setFileOwnerUserId(signal.fileOwnerUserId() != null ? signal.fileOwnerUserId() : signal.actorUserId());
                    evt.setCategory(signal.category());
                    evt.setResourceId(signal.resourceId());
                    evt.setSizeBytes(Math.max(0L, signal.sizeBytes()));
                    evt.setOccurredAt(occurredAt);
                    eventRepository.saveAndFlush(evt);
                    return Boolean.TRUE;
                });
                return Boolean.TRUE.equals(inserted);
            } catch (DataIntegrityViolationException ex) {
                Boolean alreadyPresent = requiresNewTx.execute(tx -> eventRepository.existsByEventKey(signal.eventKey()));
                if (Boolean.TRUE.equals(alreadyPresent)) {
                    log.debug("Ignoring duplicate security behavior event key '{}'", signal.eventKey());
                    return false;
                }
                log.debug("Retrying security behavior event persistence after transient constraint race for key '{}' (attempt {})",
                        signal.eventKey(), attempt + 1);
            }
        }
        throw new IllegalStateException("Failed to record security behavior event after retries: " + signal.eventKey());
    }

    private Optional<SecurityAlertResponse> evaluateAndPersistAlertWithRetry(Long actorUserId, Instant now) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                SecurityAlertResponse saved = requiresNewTx.execute(tx ->
                        evaluateAndPersistAlertLocked(actorUserId, now));
                return Optional.ofNullable(saved);
            } catch (DataIntegrityViolationException | OptimisticLockingFailureException raceEx) {
                log.debug("Retrying concurrent alert upsert for actor {} (attempt {})", actorUserId, attempt + 1);
            }
        }
        return Optional.empty();
    }

    private SecurityAlertResponse evaluateAndPersistAlertLocked(Long actorUserId, Instant now) {
        User actor = userRepository.findByIdForUpdate(actorUserId)
                .or(() -> userRepository.findById(actorUserId))
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        WindowAssessment assessment = computeWindowAssessment(actorUserId, now);
        if (assessment.riskScore() < properties.getAlertThreshold()) {
            return null;
        }

        String activeKey = activeDeduplicationKey(actorUserId);
        Instant dedupCutoff = now.minusSeconds(properties.getDeduplicationWindowSeconds());
        Optional<SecurityAlert> existingOpt = alertRepository.findFirstByActiveDeduplicationKey(activeKey);

        SecurityAlert saved;
        if (existingOpt.isPresent()) {
            SecurityAlert existing = existingOpt.get();
            boolean withinDedupWindow = existing.getStatus() != AlertStatus.RESOLVED
                    && existing.getLastDetectedAt() != null
                    && !existing.getLastDetectedAt().isBefore(dedupCutoff);

            if (withinDedupWindow) {
                saved = updateExistingAlert(existing, assessment, now);
            } else {
                existing.setActiveDeduplicationKey(null);
                existing.setUpdatedAt(now);
                alertRepository.saveAndFlush(existing);
                saved = createNewAlert(actor, activeKey, assessment, now);
            }
        } else {
            saved = createNewAlert(actor, activeKey, assessment, now);
        }

        if (protectiveModeService != null) {
            long releasedWatermark = protectiveModeService.getLatestReleasedWatermark(actorUserId);
            WindowAssessment effectiveAssessment = releasedWatermark > 0L
                    ? computeWindowAssessment(actorUserId, now, releasedWatermark)
                    : assessment;
            boolean reactivated = protectiveModeService.evaluateAndActivateInLockedTx(
                    actor, saved, effectiveAssessment.riskScore(), effectiveAssessment.explanation(), now);
            if (reactivated && saved.getStatus() == AlertStatus.ACKNOWLEDGED) {
                saved.setStatus(AlertStatus.OPEN);
                saved.setAcknowledgedAt(null);
                saved.setUpdatedAt(now);
                saved = alertRepository.saveAndFlush(saved);
            }
        }
        return SecurityAlertResponse.from(saved);
    }

    private SecurityAlert createNewAlert(User actor,
                                         String activeKey,
                                         WindowAssessment assessment,
                                         Instant now) {
        SecurityAlert alert = new SecurityAlert();
        alert.setUser(actor);
        alert.setDetectedAt(now);
        alert.setLastDetectedAt(now);
        alert.setMonitoringWindowSeconds(properties.getMonitoringWindowSeconds());
        alert.setWindowStartAt(assessment.windowStart());
        alert.setWindowEndAt(assessment.windowEnd());
        alert.setDetectionCategories(joinCategories(assessment.triggeredCategories()));
        alert.setRiskScore(assessment.riskScore());
        alert.setSeverity(assessment.severity());
        alert.setDeletedFilesCount(assessment.deletedFilesCount());
        alert.setModifiedFilesCount(assessment.modifiedFilesCount());
        alert.setUploadedFilesCount(assessment.uploadedFilesCount());
        alert.setUploadedTotalBytes(assessment.uploadedTotalBytes());
        alert.setSuspiciousOperationCount(assessment.suspiciousOperationCount());
        alert.setExplanation(truncateExplanation(assessment.explanation()));
        alert.setOccurrenceCount(1);
        alert.setStatus(AlertStatus.OPEN);
        alert.setDeduplicationKey("ALERT:" + actor.getId() + ":" + now.toEpochMilli() + ":"
                + UUID.randomUUID().toString().substring(0, 8));
        alert.setActiveDeduplicationKey(activeKey);
        alert.setCreatedAt(now);
        alert.setUpdatedAt(now);

        SecurityAlert saved = alertRepository.saveAndFlush(alert);
        log.warn("Created ransomware behaviour security alert id={} actor={} severity={} score={} categories={}",
                saved.getId(), actor.getId(), saved.getSeverity(), saved.getRiskScore(), saved.getDetectionCategories());
        return saved;
    }

    private SecurityAlert updateExistingAlert(SecurityAlert existing,
                                              WindowAssessment assessment,
                                              Instant now) {
        EnumSet<RansomwareRuleCategory> mergedCategories = parseRuleCategories(existing.getDetectionCategories());
        mergedCategories.addAll(assessment.triggeredCategories());

        boolean massDeletion = mergedCategories.contains(RansomwareRuleCategory.MASS_DELETION);
        boolean rapidModification = mergedCategories.contains(RansomwareRuleCategory.RAPID_MODIFICATION);
        boolean uploadBurst = mergedCategories.contains(RansomwareRuleCategory.UNUSUAL_UPLOAD_BURST);

        int primaryCount = (massDeletion ? 1 : 0) + (rapidModification ? 1 : 0) + (uploadBurst ? 1 : 0);
        if (primaryCount >= 2) {
            mergedCategories.add(RansomwareRuleCategory.COMBINED_SUSPICIOUS_BEHAVIOUR);
        }

        int deletedCount = Math.max(existing.getDeletedFilesCount(), assessment.deletedFilesCount());
        int modifiedCount = Math.max(existing.getModifiedFilesCount(), assessment.modifiedFilesCount());
        int uploadedCount = Math.max(existing.getUploadedFilesCount(), assessment.uploadedFilesCount());
        long uploadedBytes = Math.max(existing.getUploadedTotalBytes(), assessment.uploadedTotalBytes());

        ScoredOutcome outcome = scoreCategories(
                massDeletion, rapidModification, uploadBurst,
                deletedCount, modifiedCount, uploadedCount, uploadedBytes,
                properties.getMonitoringWindowSeconds());

        AlertSeverity previousSeverity = existing.getSeverity();
        if (existing.getStatus() == AlertStatus.ACKNOWLEDGED
                && outcome.severity().ordinal() > previousSeverity.ordinal()) {
            existing.setStatus(AlertStatus.OPEN);
            existing.setAcknowledgedAt(null);
        }

        existing.setLastDetectedAt(now);
        existing.setWindowStartAt(assessment.windowStart());
        existing.setWindowEndAt(assessment.windowEnd());
        existing.setDetectionCategories(joinCategories(mergedCategories));
        existing.setRiskScore(outcome.clampedScore());
        existing.setSeverity(outcome.severity());
        existing.setDeletedFilesCount(deletedCount);
        existing.setModifiedFilesCount(modifiedCount);
        existing.setUploadedFilesCount(uploadedCount);
        existing.setUploadedTotalBytes(uploadedBytes);
        existing.setSuspiciousOperationCount(outcome.suspiciousOperationCount());
        existing.setExplanation(truncateExplanation(outcome.explanation()));
        existing.setOccurrenceCount(existing.getOccurrenceCount() + 1);
        existing.setUpdatedAt(now);

        SecurityAlert saved = alertRepository.saveAndFlush(existing);
        return saved;
    }

    WindowAssessment computeWindowAssessment(Long actorUserId, Instant now) {
        return computeWindowAssessment(actorUserId, now, 0L);
    }

    WindowAssessment computeWindowAssessment(Long actorUserId, Instant now, long extraMinEventId) {
        int windowSeconds = properties.getMonitoringWindowSeconds();
        Instant windowStart = now.minusSeconds(windowSeconds);

        long resolvedWatermark = alertRepository
                .findTopByUserIdAndStatusOrderByResolvedAtDescIdDesc(actorUserId, AlertStatus.RESOLVED)
                .map(SecurityAlert::getResolvedEventWatermark)
                .orElse(0L);
        long minEventId = Math.max(resolvedWatermark, extraMinEventId);

        List<Object[]> rows = eventRepository.summarizeWindowByActorAfterWatermark(
                actorUserId, windowStart, now, minEventId);

        int deletedDistinct = 0;
        int modifiedDistinct = 0;
        int uploadedDistinct = 0;
        long uploadedTotalBytes = 0L;

        for (Object[] row : rows) {
            if (row == null || row.length < 4 || row[0] == null) {
                continue;
            }
            SecurityEventCategory cat = (SecurityEventCategory) row[0];
            int distinctCount = ((Number) row[1]).intValue();
            long bytesSum = ((Number) row[3]).longValue();

            switch (cat) {
                case FILE_DELETED_OR_TRASHED -> deletedDistinct = distinctCount;
                case FILE_VERSION_CREATED_OR_MODIFIED -> modifiedDistinct = distinctCount;
                case FILE_UPLOAD_COMPLETED -> {
                    uploadedDistinct = distinctCount;
                    uploadedTotalBytes = bytesSum;
                }
            }
        }

        boolean massDeletion = deletedDistinct >= properties.getMassDeletionThreshold();
        boolean rapidModification = modifiedDistinct >= properties.getRapidModificationThreshold();
        boolean uploadVolumeWithBytes = uploadedDistinct >= properties.getUploadCountThreshold()
                && uploadedTotalBytes >= properties.getUploadAggregateSizeBytes();
        boolean uploadHighCountOnly = uploadedDistinct >= properties.getUploadHighVolumeCountThreshold();
        boolean uploadBurst = uploadVolumeWithBytes || uploadHighCountOnly;

        ScoredOutcome outcome = scoreCategories(
                massDeletion, rapidModification, uploadBurst,
                deletedDistinct, modifiedDistinct, uploadedDistinct, uploadedTotalBytes,
                windowSeconds);

        return new WindowAssessment(
                windowStart,
                now,
                deletedDistinct,
                modifiedDistinct,
                uploadedDistinct,
                uploadedTotalBytes,
                outcome.categories(),
                outcome.clampedScore(),
                outcome.severity(),
                outcome.suspiciousOperationCount(),
                outcome.explanation()
        );
    }

    private ScoredOutcome scoreCategories(boolean massDeletion,
                                          boolean rapidModification,
                                          boolean uploadBurst,
                                          int deletedCount,
                                          int modifiedCount,
                                          int uploadedCount,
                                          long uploadedTotalBytes,
                                          int windowSeconds) {
        EnumSet<RansomwareRuleCategory> triggered = EnumSet.noneOf(RansomwareRuleCategory.class);
        List<String> clauses = new ArrayList<>();
        int rawScore = 0;
        int suspiciousOps = 0;
        int primarySignals = 0;

        String windowLabel = formatWindowLabel(windowSeconds);

        if (massDeletion) {
            triggered.add(RansomwareRuleCategory.MASS_DELETION);
            rawScore += properties.getMassDeletionScore();
            suspiciousOps += deletedCount;
            primarySignals++;
            clauses.add("Mass file deletion detected: " + deletedCount + " distinct file deletions/trash actions in "
                    + windowLabel + " (threshold: " + properties.getMassDeletionThreshold()
                    + ", +" + properties.getMassDeletionScore() + " pts)");
        }

        if (rapidModification) {
            triggered.add(RansomwareRuleCategory.RAPID_MODIFICATION);
            rawScore += properties.getRapidModificationScore();
            suspiciousOps += modifiedCount;
            primarySignals++;
            clauses.add("Rapid file modification detected: " + modifiedCount + " distinct files received new versions in "
                    + windowLabel + " (threshold: " + properties.getRapidModificationThreshold()
                    + ", +" + properties.getRapidModificationScore() + " pts)");
        }

        if (uploadBurst) {
            triggered.add(RansomwareRuleCategory.UNUSUAL_UPLOAD_BURST);
            rawScore += properties.getUploadBurstScore();
            suspiciousOps += uploadedCount;
            primarySignals++;
            String sizeText = formatBytesHuman(uploadedTotalBytes);
            String thresholdBytesText = formatBytesHuman(properties.getUploadAggregateSizeBytes());
            String supportingNote = primarySignals == 1
                    ? " (supporting signal only — monitor for deletions or rapid modifications)"
                    : "";
            clauses.add("Unusual upload burst detected: " + uploadedCount + " completed uploads totaling " + sizeText
                    + " in " + windowLabel + " (threshold: " + properties.getUploadCountThreshold()
                    + " files + " + thresholdBytesText + ", or " + properties.getUploadHighVolumeCountThreshold()
                    + " files, +" + properties.getUploadBurstScore() + " pts)" + supportingNote);
        }

        if (primarySignals >= 2) {
            triggered.add(RansomwareRuleCategory.COMBINED_SUSPICIOUS_BEHAVIOUR);
            rawScore += properties.getCombinedBonusScore();
            clauses.add("Combined suspicious behaviour across " + primarySignals + " independent rule categories (+"
                    + properties.getCombinedBonusScore() + " bonus pts)");
        }

        int clamped = Math.max(0, Math.min(100, rawScore));
        AlertSeverity severity = properties.resolveSeverity(clamped);

        String explanation;
        if (clauses.isEmpty()) {
            explanation = "No suspicious behaviour thresholds exceeded in the last " + windowLabel + ".";
        } else {
            String scoreSummary = (rawScore > 100)
                    ? "Combined raw score " + rawScore + " clamped to " + clamped + "/100 (" + severity + ")."
                    : "Total risk score: " + clamped + "/100 (" + severity + ").";
            explanation = String.join("; ", clauses) + ". " + scoreSummary;
        }

        return new ScoredOutcome(triggered, clamped, severity, suspiciousOps, explanation);
    }

    private String buildStatusSummary(WindowAssessment assessment,
                                      int overallScore,
                                      AlertSeverity overallSeverity,
                                      long openAlertsCount) {
        if (!properties.isEnabled()) {
            return "Behaviour-based ransomware detection is currently disabled by configuration.";
        }
        if (!assessment.triggeredCategories().isEmpty()) {
            return assessment.explanation();
        }
        if (openAlertsCount > 0) {
            return "Active alert posture: " + openAlertsCount + " open security alert(s) awaiting review (highest score "
                    + overallScore + "/100, " + overallSeverity + ").";
        }
        return "Normal activity: no ransomware-like behaviour detected in the last "
                + formatWindowLabel(properties.getMonitoringWindowSeconds()) + ".";
    }

    private EnumSet<RansomwareRuleCategory> parseRuleCategories(String raw) {
        EnumSet<RansomwareRuleCategory> set = EnumSet.noneOf(RansomwareRuleCategory.class);
        if (raw == null || raw.isBlank()) {
            return set;
        }
        for (String token : raw.split(",")) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                set.add(RansomwareRuleCategory.valueOf(trimmed));
            } catch (IllegalArgumentException ignored) {
                // Ignore unknown legacy/historical enum tokens defensively
            }
        }
        return set;
    }

    private String joinCategories(Collection<RansomwareRuleCategory> categories) {
        return categories.stream()
                .map(Enum::name)
                .collect(Collectors.joining(","));
    }

    private String activeDeduplicationKey(Long userId) {
        return "ACTIVE:USER:" + userId;
    }

    private String truncateKey(String key, int maxLen) {
        return key.length() <= maxLen ? key : key.substring(0, maxLen);
    }

    private String truncateExplanation(String text) {
        return text.length() <= MAX_EXPLANATION_LENGTH ? text : text.substring(0, MAX_EXPLANATION_LENGTH);
    }

    private Instant currentTimestamp() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static String formatWindowLabel(int seconds) {
        if (seconds % 60 == 0) {
            long mins = seconds / 60L;
            return mins == 1 ? "1 min (" + seconds + "s)" : mins + " min (" + seconds + "s)";
        }
        return seconds + "s";
    }

    private static String formatBytesHuman(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kib = bytes / 1024.0;
        if (kib < 1024.0) {
            return String.format(Locale.US, "%.1f KiB", kib);
        }
        double mib = kib / 1024.0;
        if (mib < 1024.0) {
            return String.format(Locale.US, "%.1f MiB", mib);
        }
        double gib = mib / 1024.0;
        return String.format(Locale.US, "%.2f GiB", gib);
    }

    record WindowAssessment(
            Instant windowStart,
            Instant windowEnd,
            int deletedFilesCount,
            int modifiedFilesCount,
            int uploadedFilesCount,
            long uploadedTotalBytes,
            EnumSet<RansomwareRuleCategory> triggeredCategories,
            int riskScore,
            AlertSeverity severity,
            int suspiciousOperationCount,
            String explanation
    ) {
        static WindowAssessment empty(Instant now, RansomwareDetectionProperties props) {
            return new WindowAssessment(
                    now.minusSeconds(props.getMonitoringWindowSeconds()),
                    now,
                    0, 0, 0, 0L,
                    EnumSet.noneOf(RansomwareRuleCategory.class),
                    0,
                    AlertSeverity.LOW,
                    0,
                    "Behaviour-based ransomware detection is currently disabled."
            );
        }
    }

    private record ScoredOutcome(
            EnumSet<RansomwareRuleCategory> categories,
            int clampedScore,
            AlertSeverity severity,
            int suspiciousOperationCount,
            String explanation
    ) {
    }
}
