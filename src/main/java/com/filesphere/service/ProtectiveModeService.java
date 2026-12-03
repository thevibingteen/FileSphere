package com.filesphere.service;

import com.filesphere.config.ProtectionProperties;
import com.filesphere.dto.ProtectionAuditPageResponse;
import com.filesphere.dto.ProtectionAuditResponse;
import com.filesphere.dto.ProtectionReleaseRequest;
import com.filesphere.dto.ProtectionStatusResponse;
import com.filesphere.entity.*;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ProtectiveModeActiveException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.exception.UnauthorizedActionException;
import com.filesphere.repository.AccountProtectionStateRepository;
import com.filesphere.repository.ProtectionAuditLogRepository;
import com.filesphere.repository.SecurityAlertRepository;
import com.filesphere.repository.SecurityBehaviorEventRepository;
import com.filesphere.repository.UserRepository;
import com.filesphere.security.CustomUserDetails;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Persistent backend-enforced Automatic Protective Mode engine.
 *
 * <p>Manages account-level protection states ({@code INACTIVE}, {@code ACTIVE}, {@code RELEASED}),
 * automatic activation inside ransomware detection transactions, strict service-layer operation
 * blocking, auditable manual release workflow, and immutable audit history.</p>
 */
@Service
public class ProtectiveModeService {

    private static final Logger log = LoggerFactory.getLogger(ProtectiveModeService.class);

    private final AccountProtectionStateRepository protectionStateRepository;
    private final ProtectionAuditLogRepository auditLogRepository;
    private final SecurityAlertRepository alertRepository;
    private final SecurityBehaviorEventRepository eventRepository;
    private final UserRepository userRepository;
    private final ProtectionProperties properties;
    private final TransactionTemplate requiresNewTx;
    private final Clock clock;

    public ProtectiveModeService(AccountProtectionStateRepository protectionStateRepository,
                                 ProtectionAuditLogRepository auditLogRepository,
                                 SecurityAlertRepository alertRepository,
                                 SecurityBehaviorEventRepository eventRepository,
                                 UserRepository userRepository,
                                 ProtectionProperties properties,
                                 PlatformTransactionManager transactionManager,
                                 Clock clock) {
        this.protectionStateRepository = protectionStateRepository;
        this.auditLogRepository = auditLogRepository;
        this.alertRepository = alertRepository;
        this.eventRepository = eventRepository;
        this.userRepository = userRepository;
        this.properties = properties;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Returns the event-ID watermark from the most recent released episode for this user,
     * or {@code 0L} if never released. Used to require fresh post-release activity before
     * automatically reactivating protective mode.
     */
    public long getLatestReleasedWatermark(Long userId) {
        if (userId == null) {
            return 0L;
        }
        return protectionStateRepository
                .findTopByUserIdAndStatusOrderByReleasedAtDescIdDesc(userId, ProtectionStatus.RELEASED)
                .map(AccountProtectionState::getReleasedEventWatermark)
                .orElse(0L);
    }

    /**
     * Evaluates and activates protective mode inside the detection engine's existing
     * user-locked transaction. Idempotent when already ACTIVE.
     *
     * @return {@code true} if a prior RELEASED episode existed and protective mode reactivated
     */
    public boolean evaluateAndActivateInLockedTx(User actor,
                                                 SecurityAlert alert,
                                                 int effectiveRiskScore,
                                                 String triggerSummary,
                                                 Instant now) {
        if (!properties.isEnabled() || actor == null || actor.getId() == null) {
            return false;
        }
        if (effectiveRiskScore < properties.getActivationRiskThreshold()) {
            return false;
        }

        String slotKey = AccountProtectionState.activeSlotKeyForUser(actor.getId());
        if (protectionStateRepository.findFirstByActiveSlotKeyForUpdate(slotKey).isPresent()) {
            return false;
        }

        boolean hadPriorRelease = protectionStateRepository
                .findTopByUserIdAndStatusOrderByReleasedAtDescIdDesc(actor.getId(), ProtectionStatus.RELEASED)
                .isPresent();

        Instant effectiveNow = now != null ? now.truncatedTo(ChronoUnit.MILLIS) : currentTimestamp();
        String summary = (triggerSummary != null && !triggerSummary.isBlank())
                ? truncate(triggerSummary.trim(), 980)
                : "Suspicious high-risk file behaviour reached automatic protective mode threshold.";

        AccountProtectionState state = new AccountProtectionState();
        state.setUser(actor);
        state.setStatus(ProtectionStatus.ACTIVE);
        state.setActiveSlotKey(slotKey);
        state.setTriggeringAlertId(alert != null ? alert.getId() : null);
        state.setRiskScoreAtActivation(effectiveRiskScore);
        state.setTriggerSummary(summary);
        state.setActivatedAt(effectiveNow);
        state.setLastStateUpdatedAt(effectiveNow);
        state.setBlockedOperationsCount(0L);
        state.setCreatedAt(effectiveNow);
        state.setUpdatedAt(effectiveNow);

        AccountProtectionState saved = protectionStateRepository.saveAndFlush(state);

        if (properties.isAuditEnabled()) {
            ProtectionAuditLog entry = new ProtectionAuditLog();
            entry.setAccountId(actor.getId());
            entry.setActorId(actor.getId());
            entry.setActorEmail(actor.getEmail());
            entry.setProtectionStateId(saved.getId());
            entry.setEventType(ProtectionAuditEventType.PROTECTION_ACTIVATED);
            entry.setRelatedAlertId(saved.getTriggeringAlertId());
            entry.setRiskScore(effectiveRiskScore);
            entry.setDetails(truncate(
                    "Automatic protective mode activated at risk score " + effectiveRiskScore
                            + " (threshold " + properties.getActivationRiskThreshold() + "): " + summary,
                    980));
            entry.setOccurredAt(effectiveNow);
            entry.setCreatedAt(effectiveNow);
            auditLogRepository.saveAndFlush(entry);
        }

        log.warn("Activated FileSphere Automatic Protective Mode for account={} alertId={} riskScore={}",
                actor.getId(), saved.getTriggeringAlertId(), effectiveRiskScore);
        return hadPriorRelease;
    }

    /**
     * Returns whether automatic protective mode is currently ACTIVE for the account.
     */
    public boolean isProtectionActive(Long accountId) {
        if (!properties.isEnabled() || accountId == null) {
            return false;
        }
        return protectionStateRepository
                .findFirstByActiveSlotKey(AccountProtectionState.activeSlotKeyForUser(accountId))
                .map(state -> state.getStatus() == ProtectionStatus.ACTIVE)
                .orElse(false);
    }

    /**
     * Pre-transaction fast guard: checks if the acting user's account is currently under
     * protective mode for the given restricted operation. If blocked, increments the blocked
     * counter, records an audit entry in REQUIRES_NEW, and throws {@link ProtectiveModeActiveException}.
     */
    public void assertOperationAllowed(Long accountId, ProtectedOperation operation, Long targetResourceId) {
        if (!properties.isOperationRestricted(operation) || accountId == null) {
            return;
        }
        Optional<AccountProtectionState> activeOpt = protectionStateRepository
                .findFirstByActiveSlotKey(AccountProtectionState.activeSlotKeyForUser(accountId));
        if (activeOpt.isEmpty()) {
            return;
        }
        AccountProtectionState state = activeOpt.get();
        if (state.getStatus() != ProtectionStatus.ACTIVE) {
            return;
        }

        recordBlockedOperationAttempt(accountId, accountId, operation, targetResourceId);
        throw buildBlockedException(operation, state, true);
    }

    /**
     * Shared-resource owner guard when an acting user differs from the file owner.
     * Sanitizes the exception so cross-user alert IDs or risk scores are never leaked.
     */
    public void assertOwnerNotProtectedForSharedWrite(Long fileOwnerId,
                                                      Long actingUserId,
                                                      ProtectedOperation operation,
                                                      Long targetResourceId) {
        if (!properties.isOperationRestricted(operation)
                || fileOwnerId == null
                || fileOwnerId.equals(actingUserId)) {
            return;
        }
        Optional<AccountProtectionState> activeOpt = protectionStateRepository
                .findFirstByActiveSlotKey(AccountProtectionState.activeSlotKeyForUser(fileOwnerId));
        if (activeOpt.isEmpty() || activeOpt.get().getStatus() != ProtectionStatus.ACTIVE) {
            return;
        }

        recordBlockedOperationAttempt(fileOwnerId, actingUserId, operation, targetResourceId);
        throw buildBlockedException(operation, activeOpt.get(), false);
    }

    /**
     * Runs inside an ALREADY-OPEN outer transaction using the caller's single JDBC connection
     * (pessimistic write lock on activeSlotKey). Returns an exception to abort the outer
     * transaction safely WITHOUT opening a nested REQUIRES_NEW connection while the outer
     * transaction holds a pool slot. Callers should subsequently invoke
     * {@link #recordBlockedOperationAttempt(Long, Long, ProtectedOperation, Long)} outside the
     * aborted transaction.
     */
    public Optional<ProtectiveModeActiveException> checkInCurrentTxForUpdate(Long accountId,
                                                                           ProtectedOperation operation,
                                                                           boolean includeAccountMetadata) {
        if (!properties.isOperationRestricted(operation) || accountId == null) {
            return Optional.empty();
        }
        Optional<AccountProtectionState> activeOpt = protectionStateRepository
                .findFirstByActiveSlotKeyForUpdate(AccountProtectionState.activeSlotKeyForUser(accountId));
        if (activeOpt.isEmpty() || activeOpt.get().getStatus() != ProtectionStatus.ACTIVE) {
            return Optional.empty();
        }
        return Optional.of(buildBlockedException(operation, activeOpt.get(), includeAccountMetadata));
    }

    /**
     * Commits an audit entry and increments {@code blockedOperationsCount} in a clean
     * independent REQUIRES_NEW transaction after an operation is blocked.
     */
    public void recordBlockedOperationAttempt(Long protectedAccountId,
                                              Long actingUserId,
                                              ProtectedOperation operation,
                                              Long targetResourceId) {
        if (protectedAccountId == null || operation == null) {
            return;
        }
        try {
            requiresNewTx.executeWithoutResult(tx -> {
                String slotKey = AccountProtectionState.activeSlotKeyForUser(protectedAccountId);
                Instant now = currentTimestamp();
                Optional<AccountProtectionState> activeOpt = protectionStateRepository.findFirstByActiveSlotKey(slotKey);
                if (activeOpt.isEmpty() || activeOpt.get().getStatus() != ProtectionStatus.ACTIVE) {
                    return;
                }
                AccountProtectionState state = activeOpt.get();
                protectionStateRepository.incrementBlockedOperationsCount(slotKey, now);

                if (properties.isAuditEnabled()) {
                    User actor = actingUserId != null
                            ? userRepository.findById(actingUserId).orElse(null)
                            : null;
                    ProtectionAuditLog entry = new ProtectionAuditLog();
                    entry.setAccountId(protectedAccountId);
                    entry.setActorId(actingUserId != null ? actingUserId : protectedAccountId);
                    entry.setActorEmail(actor != null ? actor.getEmail() : null);
                    entry.setProtectionStateId(state.getId());
                    entry.setEventType(ProtectionAuditEventType.PROTECTION_OPERATION_BLOCKED);
                    entry.setRestrictedOperation(operation);
                    entry.setTargetResourceId(targetResourceId);
                    entry.setRelatedAlertId(state.getTriggeringAlertId());
                    entry.setRiskScore(state.getRiskScoreAtActivation());
                    entry.setDetails(truncate(
                            "Blocked restricted operation " + operation.name()
                                    + (targetResourceId != null ? " on resource #" + targetResourceId : "")
                                    + " while protective mode is ACTIVE.",
                            980));
                    entry.setOccurredAt(now);
                    entry.setCreatedAt(now);
                    auditLogRepository.saveAndFlush(entry);
                }
            });
        } catch (RuntimeException ex) {
            // Never allow auxiliary audit persistence contention to mask a 423 PROTECTIVE_MODE_ACTIVE enforcement
            log.warn("Could not record blocked operation audit entry for account={} op={}: {}",
                    protectedAccountId, operation, ex.getMessage());
        }
    }

    @Transactional(readOnly = true)
    public ProtectionStatusResponse getProtectionStatus(CustomUserDetails principal, Long requestedAccountId) {
        if (principal == null || principal.getId() == null) {
            throw new ResourceNotFoundException("User not found");
        }
        Long targetId = requestedAccountId != null ? requestedAccountId : principal.getId();
        boolean isSelf = targetId.equals(principal.getId());
        boolean isAdmin = isAdmin(principal);
        if (!isSelf && !isAdmin) {
            throw new UnauthorizedActionException("You are not authorized to inspect another account's protective mode status.");
        }
        return buildStatusResponse(targetId, principal);
    }

    @Transactional(readOnly = true)
    public ProtectionStatusResponse getOwnProtectionStatus(Long userId) {
        if (userId == null) {
            throw new ResourceNotFoundException("User not found");
        }
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        return buildStatusResponse(userId, new CustomUserDetails(user));
    }

    @Transactional(readOnly = true)
    public ProtectionAuditPageResponse listAuditHistory(CustomUserDetails principal,
                                                        Long requestedAccountId,
                                                        int page,
                                                        int size) {
        if (principal == null || principal.getId() == null) {
            throw new ResourceNotFoundException("User not found");
        }
        Long targetId = requestedAccountId != null ? requestedAccountId : principal.getId();
        boolean isSelf = targetId.equals(principal.getId());
        boolean isAdmin = isAdmin(principal);
        if (!isSelf && !isAdmin) {
            throw new UnauthorizedActionException("You are not authorized to view another account's protective mode history.");
        }
        if (!userRepository.existsById(targetId)) {
            throw new ResourceNotFoundException("Account not found");
        }

        Page<ProtectionAuditLog> result = auditLogRepository
                .findByAccountIdOrderByOccurredAtDescIdDesc(targetId, PageRequest.of(page, size));

        List<ProtectionAuditResponse> items = result.getContent().stream()
                .map(this::toAuditResponse)
                .toList();

        ProtectionAuditPageResponse response = new ProtectionAuditPageResponse();
        response.setAccountId(targetId);
        response.setContent(items);
        response.setPage(result.getNumber());
        response.setSize(result.getSize());
        response.setTotalElements(result.getTotalElements());
        response.setTotalPages(result.getTotalPages());
        return response;
    }

    @Transactional
    public ProtectionStatusResponse releaseProtection(CustomUserDetails principal, ProtectionReleaseRequest request) {
        if (principal == null || principal.getId() == null) {
            throw new ResourceNotFoundException("User not found");
        }
        Long targetId = (request != null && request.getTargetAccountId() != null)
                ? request.getTargetAccountId()
                : principal.getId();

        boolean isSelf = targetId.equals(principal.getId());
        boolean isAdmin = isAdmin(principal);

        if (!isSelf) {
            if (!isAdmin || !properties.isAllowAdminRelease()) {
                throw new UnauthorizedActionException(
                        "You are not authorized to release another account's protective mode.");
            }
        } else if (!properties.isAllowSelfRelease() && !(isAdmin && properties.isAllowAdminRelease())) {
            throw new UnauthorizedActionException(
                    "Self-release of protective mode is disabled by policy. An administrator must release your account.");
        }

        if (request == null || !Boolean.TRUE.equals(request.getConfirmed())) {
            throw new InvalidRequestException("Explicit confirmation (confirmed=true) is required to release protective mode.");
        }
        String trimmedReason = request.getReason() != null ? request.getReason().trim() : "";
        if (trimmedReason.length() < 10) {
            throw new InvalidRequestException("Please provide a clear release reason of at least 10 characters.");
        }
        if (!userRepository.existsById(targetId)) {
            throw new ResourceNotFoundException("Account not found");
        }

        AccountProtectionState active = protectionStateRepository
                .findFirstByActiveSlotKeyForUpdate(AccountProtectionState.activeSlotKeyForUser(targetId))
                .orElseThrow(() -> new InvalidRequestException(
                        "Protective mode is not currently active for this account."));

        if (properties.isRequireAlertReviewBeforeRelease() && active.getTriggeringAlertId() != null) {
            SecurityAlert triggerAlert = alertRepository.findById(active.getTriggeringAlertId()).orElse(null);
            if (triggerAlert != null && triggerAlert.getStatus() == AlertStatus.OPEN) {
                throw new InvalidRequestException(
                        "Triggering HIGH-risk security alert #" + triggerAlert.getId()
                                + " must be acknowledged or resolved before releasing protective mode.");
            }
        }

        Instant now = currentTimestamp();
        long watermark = eventRepository.findMaxIdByActorUserId(targetId);

        active.setStatus(ProtectionStatus.RELEASED);
        active.setActiveSlotKey(null);
        active.setReleasedAt(now);
        active.setReleasedByUserId(principal.getId());
        active.setReleasedByEmail(principal.getUsername());
        active.setReleaseReason(truncate(trimmedReason, 500));
        active.setReleasedEventWatermark(watermark);
        active.setLastStateUpdatedAt(now);
        active.setUpdatedAt(now);
        protectionStateRepository.saveAndFlush(active);

        if (properties.isAuditEnabled()) {
            ProtectionAuditLog entry = new ProtectionAuditLog();
            entry.setAccountId(targetId);
            entry.setActorId(principal.getId());
            entry.setActorEmail(principal.getUsername());
            entry.setProtectionStateId(active.getId());
            entry.setEventType(ProtectionAuditEventType.PROTECTION_RELEASED);
            entry.setRelatedAlertId(active.getTriggeringAlertId());
            entry.setRiskScore(active.getRiskScoreAtActivation());
            entry.setReleaseReason(active.getReleaseReason());
            entry.setDetails(truncate(
                    "Protective mode manually released by " + principal.getUsername()
                            + " (reason: " + active.getReleaseReason() + ").",
                    980));
            entry.setOccurredAt(now);
            entry.setCreatedAt(now);
            auditLogRepository.saveAndFlush(entry);
        }

        log.info("Released FileSphere Protective Mode for account={} by actor={} reason='{}'",
                targetId, principal.getUsername(), active.getReleaseReason());
        return buildStatusResponse(targetId, principal);
    }

    private ProtectionStatusResponse buildStatusResponse(Long accountId, CustomUserDetails viewer) {
        Optional<AccountProtectionState> latestOpt = protectionStateRepository
                .findTopByUserIdOrderByActivatedAtDescIdDesc(accountId);

        ProtectionStatusResponse resp = new ProtectionStatusResponse();
        resp.setAccountId(accountId);
        resp.setActivationRiskThreshold(properties.getActivationRiskThreshold());
        resp.setNotificationsEnabled(properties.isNotificationsEnabled());
        resp.setRequireAlertReviewBeforeRelease(properties.isRequireAlertReviewBeforeRelease());

        List<String> restricted = new ArrayList<>();
        for (ProtectedOperation op : ProtectedOperation.values()) {
            if (properties.isOperationRestricted(op)) {
                restricted.add(op.name());
            }
        }
        resp.setRestrictedOperations(restricted);

        List<String> permitted = new ArrayList<>(List.of(
                "DOWNLOAD_FILE",
                "RESTORE_FROM_TRASH",
                "RESTORE_PREVIOUS_VERSION",
                "BROWSE_FILES_AND_SHARED",
                "REVIEW_SECURITY_ALERTS"
        ));
        if (!properties.isOperationRestricted(ProtectedOperation.NEW_FILE_UPLOAD)) {
            permitted.add("UPLOAD_NEW_UNRELATED_FILE");
        }
        resp.setPermittedOperations(permitted);

        if (latestOpt.isEmpty()) {
            resp.setStatus(ProtectionStatus.INACTIVE);
            resp.setActive(false);
            resp.setBlockedOperationsCount(0L);
            resp.setAlertReviewedForRelease(true);
            resp.setCanRelease(false);
            resp.setReleaseBlockedReason("Protective mode is inactive.");
            return resp;
        }

        AccountProtectionState state = latestOpt.get();
        boolean isActive = state.getStatus() == ProtectionStatus.ACTIVE;

        resp.setStatus(state.getStatus());
        resp.setActive(isActive);
        resp.setTriggeringAlertId(state.getTriggeringAlertId());
        resp.setRiskScoreAtActivation(state.getRiskScoreAtActivation());
        resp.setTriggerSummary(state.getTriggerSummary());
        resp.setActivatedAt(state.getActivatedAt());
        resp.setLastStateUpdatedAt(state.getLastStateUpdatedAt());
        resp.setBlockedOperationsCount(state.getBlockedOperationsCount());
        resp.setReleasedAt(state.getReleasedAt());
        resp.setReleasedByUserId(state.getReleasedByUserId());
        resp.setReleasedByEmail(state.getReleasedByEmail());
        resp.setReleaseReason(state.getReleaseReason());

        AlertStatus triggerAlertStatus = null;
        if (state.getTriggeringAlertId() != null) {
            triggerAlertStatus = alertRepository.findById(state.getTriggeringAlertId())
                    .map(SecurityAlert::getStatus)
                    .orElse(null);
        }
        resp.setTriggeringAlertStatus(triggerAlertStatus);

        boolean alertReviewed = !properties.isRequireAlertReviewBeforeRelease()
                || triggerAlertStatus == null
                || triggerAlertStatus != AlertStatus.OPEN;
        resp.setAlertReviewedForRelease(alertReviewed);

        boolean isSelf = accountId.equals(viewer.getId());
        boolean isAdmin = isAdmin(viewer);
        boolean roleAllowed = isSelf
                ? (properties.isAllowSelfRelease() || (isAdmin && properties.isAllowAdminRelease()))
                : (isAdmin && properties.isAllowAdminRelease());

        if (!isActive) {
            resp.setCanRelease(false);
            resp.setReleaseBlockedReason("Protective mode is already released.");
        } else if (!roleAllowed) {
            resp.setCanRelease(false);
            resp.setReleaseBlockedReason("An administrator is required to release protective mode under current policy.");
        } else if (!alertReviewed) {
            resp.setCanRelease(false);
            resp.setReleaseBlockedReason("Acknowledge or resolve triggering alert #" + state.getTriggeringAlertId() + " first.");
        } else {
            resp.setCanRelease(true);
            resp.setReleaseBlockedReason(null);
        }

        return resp;
    }

    private ProtectionAuditResponse toAuditResponse(ProtectionAuditLog logEntry) {
        ProtectionAuditResponse dto = new ProtectionAuditResponse();
        dto.setId(logEntry.getId());
        dto.setAccountId(logEntry.getAccountId());
        dto.setActorId(logEntry.getActorId());
        dto.setActorEmail(logEntry.getActorEmail());
        dto.setProtectionStateId(logEntry.getProtectionStateId());
        dto.setEventType(logEntry.getEventType());
        dto.setRestrictedOperation(logEntry.getRestrictedOperation());
        dto.setTargetResourceId(logEntry.getTargetResourceId());
        dto.setRelatedAlertId(logEntry.getRelatedAlertId());
        dto.setRiskScore(logEntry.getRiskScore());
        dto.setReleaseReason(logEntry.getReleaseReason());
        dto.setDetails(logEntry.getDetails());
        dto.setOccurredAt(logEntry.getOccurredAt());
        return dto;
    }

    private ProtectiveModeActiveException buildBlockedException(ProtectedOperation operation,
                                                                AccountProtectionState state,
                                                                boolean includeAccountMetadata) {
        String actionLabel = switch (operation) {
            case MOVE_TO_TRASH -> "moving files to Trash";
            case PERMANENT_DELETE -> "permanently deleting files";
            case DELETE_FOLDER -> "deleting folders";
            case BULK_DESTRUCTIVE_FOLDER_OP -> "bulk destructive folder operations";
            case UPLOAD_NEW_VERSION -> "overwriting files with new versions";
            case NEW_FILE_UPLOAD -> "uploading new files";
        };
        if (!includeAccountMetadata) {
            return new ProtectiveModeActiveException(
                    "Automatic Protective Mode is active on the file owner's account. "
                            + "Action blocked: " + actionLabel + " is temporarily disabled.",
                    operation,
                    null,
                    null);
        }
        return new ProtectiveModeActiveException(
                "Automatic Protective Mode is active on your account after high-risk ransomware behaviour was detected. "
                        + "Action blocked: " + actionLabel
                        + ". Downloads, Trash restores, and previous version restores remain available. "
                        + "Review the triggering alert in the Security Center before releasing protective mode.",
                operation,
                state.getTriggeringAlertId(),
                state.getRiskScoreAtActivation());
    }

    private boolean isAdmin(CustomUserDetails principal) {
        return principal != null
                && principal.getUser() != null
                && principal.getUser().getRole() == Role.ADMIN;
    }

    private Instant currentTimestamp() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
