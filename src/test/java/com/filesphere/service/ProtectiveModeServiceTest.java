package com.filesphere.service;

import com.filesphere.config.ProtectionProperties;
import com.filesphere.dto.ProtectionReleaseRequest;
import com.filesphere.dto.ProtectionStatusResponse;
import com.filesphere.entity.*;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ProtectiveModeActiveException;
import com.filesphere.exception.UnauthorizedActionException;
import com.filesphere.repository.AccountProtectionStateRepository;
import com.filesphere.repository.ProtectionAuditLogRepository;
import com.filesphere.repository.SecurityAlertRepository;
import com.filesphere.repository.SecurityBehaviorEventRepository;
import com.filesphere.repository.UserRepository;
import com.filesphere.security.CustomUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProtectiveModeServiceTest {

    @Mock private AccountProtectionStateRepository stateRepository;
    @Mock private ProtectionAuditLogRepository auditLogRepository;
    @Mock private SecurityAlertRepository alertRepository;
    @Mock private SecurityBehaviorEventRepository eventRepository;
    @Mock private UserRepository userRepository;
    @Mock private PlatformTransactionManager transactionManager;

    private ProtectionProperties properties;
    private Clock fixedClock;
    private ProtectiveModeService service;
    private User alice;
    private User bob;
    private User admin;

    @BeforeEach
    void setUp() {
        properties = new ProtectionProperties();
        fixedClock = Clock.fixed(Instant.parse("2026-11-30T11:00:00Z"), ZoneOffset.UTC);

        lenient().when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        lenient().doNothing().when(transactionManager).commit(any());
        lenient().doNothing().when(transactionManager).rollback(any());

        service = new ProtectiveModeService(
                stateRepository,
                auditLogRepository,
                alertRepository,
                eventRepository,
                userRepository,
                properties,
                transactionManager,
                fixedClock
        );

        alice = new User();
        alice.setId(1L);
        alice.setName("Alice");
        alice.setEmail("alice@example.com");
        alice.setRole(Role.USER);

        bob = new User();
        bob.setId(2L);
        bob.setName("Bob");
        bob.setEmail("bob@example.com");
        bob.setRole(Role.USER);

        admin = new User();
        admin.setId(99L);
        admin.setName("SecAdmin");
        admin.setEmail("admin@example.com");
        admin.setRole(Role.ADMIN);
    }

    @Test
    void evaluateAndActivate_belowThreshold_doesNotActivate() {
        SecurityAlert alert = createAlert(10L, alice, 45, AlertStatus.OPEN);

        boolean reactivated = service.evaluateAndActivateInLockedTx(
                alice, alert, 45, "Rapid modification medium risk", fixedClock.instant());

        assertFalse(reactivated);
        verify(stateRepository, never()).saveAndFlush(any());
        verify(auditLogRepository, never()).saveAndFlush(any());
    }

    @Test
    void evaluateAndActivate_reachesThreshold_persistsActiveStateAndAuditLog() {
        SecurityAlert alert = createAlert(12L, alice, 55, AlertStatus.OPEN);
        when(stateRepository.findFirstByActiveSlotKeyForUpdate("USER_1")).thenReturn(Optional.empty());
        when(stateRepository.findTopByUserIdAndStatusOrderByReleasedAtDescIdDesc(1L, ProtectionStatus.RELEASED))
                .thenReturn(Optional.empty());
        when(stateRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        when(auditLogRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        boolean reactivated = service.evaluateAndActivateInLockedTx(
                alice, alert, 55, "Mass deletion detected", fixedClock.instant());

        assertFalse(reactivated);
        verify(stateRepository).saveAndFlush(argThat(s ->
                s.getStatus() == ProtectionStatus.ACTIVE
                        && "USER_1".equals(s.getActiveSlotKey())
                        && Long.valueOf(12L).equals(s.getTriggeringAlertId())
                        && s.getRiskScoreAtActivation() == 55));
        verify(auditLogRepository).saveAndFlush(argThat(log ->
                log.getEventType() == ProtectionAuditEventType.PROTECTION_ACTIVATED
                        && Long.valueOf(1L).equals(log.getAccountId())
                        && Long.valueOf(12L).equals(log.getRelatedAlertId())));
    }

    @Test
    void evaluateAndActivate_whenAlreadyActive_isIdempotent() {
        AccountProtectionState active = activeStateFor(alice, 12L, 55);
        SecurityAlert alert = createAlert(12L, alice, 75, AlertStatus.OPEN);
        when(stateRepository.findFirstByActiveSlotKeyForUpdate("USER_1")).thenReturn(Optional.of(active));

        boolean reactivated = service.evaluateAndActivateInLockedTx(
                alice, alert, 75, "Combined signal", fixedClock.instant());

        assertFalse(reactivated);
        verify(stateRepository, never()).saveAndFlush(any());
        verify(auditLogRepository, never()).saveAndFlush(any());
    }

    @Test
    void assertOperationAllowed_blocksDestructiveOps_andAllowsNewFileUploadByDefault() {
        AccountProtectionState active = activeStateFor(alice, 15L, 55);
        when(stateRepository.findFirstByActiveSlotKey("USER_1")).thenReturn(Optional.of(active));
        when(stateRepository.incrementBlockedOperationsCount(eq("USER_1"), any())).thenReturn(1);
        when(userRepository.findById(1L)).thenReturn(Optional.of(alice));
        when(auditLogRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        // Unrelated new upload is allowed by default
        assertDoesNotThrow(() -> service.assertOperationAllowed(1L, ProtectedOperation.NEW_FILE_UPLOAD, null));

        ProtectiveModeActiveException ex = assertThrows(ProtectiveModeActiveException.class,
                () -> service.assertOperationAllowed(1L, ProtectedOperation.MOVE_TO_TRASH, 501L));

        assertEquals(ProtectedOperation.MOVE_TO_TRASH, ex.getRestrictedOperation());
        assertEquals(15L, ex.getTriggeringAlertId());
        assertEquals(55, ex.getRiskScoreAtActivation());
        verify(stateRepository).incrementBlockedOperationsCount(eq("USER_1"), any());
        verify(auditLogRepository).saveAndFlush(argThat(log ->
                log.getEventType() == ProtectionAuditEventType.PROTECTION_OPERATION_BLOCKED
                        && log.getRestrictedOperation() == ProtectedOperation.MOVE_TO_TRASH
                        && Long.valueOf(501L).equals(log.getTargetResourceId())));

        // When configured, NEW_FILE_UPLOAD is also enforced
        properties.setRestrictNewFileUpload(true);
        assertThrows(ProtectiveModeActiveException.class,
                () -> service.assertOperationAllowed(1L, ProtectedOperation.NEW_FILE_UPLOAD, null));
    }

    @Test
    void releaseProtection_enforcesAlertReview_reasonLength_confirmation_andCrossUserAuth() {
        AccountProtectionState active = activeStateFor(alice, 22L, 60);
        SecurityAlert openAlert = createAlert(22L, alice, 60, AlertStatus.OPEN);

        CustomUserDetails alicePrincipal = new CustomUserDetails(alice);
        CustomUserDetails bobPrincipal = new CustomUserDetails(bob);
        CustomUserDetails adminPrincipal = new CustomUserDetails(admin);

        // Non-admin cannot release another account
        ProtectionReleaseRequest crossReq = new ProtectionReleaseRequest();
        crossReq.setTargetAccountId(1L);
        crossReq.setConfirmed(true);
        crossReq.setReason("Trying to unlock Alice account");
        assertThrows(UnauthorizedActionException.class, () -> service.releaseProtection(bobPrincipal, crossReq));

        // Unconfirmed fails
        ProtectionReleaseRequest unconfirmedReq = new ProtectionReleaseRequest();
        unconfirmedReq.setConfirmed(false);
        unconfirmedReq.setReason("Reviewed alert thoroughly");
        assertThrows(InvalidRequestException.class, () -> service.releaseProtection(alicePrincipal, unconfirmedReq));

        // Short reason fails
        ProtectionReleaseRequest shortReq = new ProtectionReleaseRequest();
        shortReq.setConfirmed(true);
        shortReq.setReason("ok");
        assertThrows(InvalidRequestException.class, () -> service.releaseProtection(alicePrincipal, shortReq));

        // Unreviewed OPEN alert fails when policy requires alert review
        when(userRepository.existsById(1L)).thenReturn(true);
        when(stateRepository.findFirstByActiveSlotKeyForUpdate("USER_1")).thenReturn(Optional.of(active));
        when(alertRepository.findById(22L)).thenReturn(Optional.of(openAlert));

        ProtectionReleaseRequest validReq = new ProtectionReleaseRequest();
        validReq.setConfirmed(true);
        validReq.setReason("Verified legitimate activity and secured endpoint.");
        assertThrows(InvalidRequestException.class, () -> service.releaseProtection(alicePrincipal, validReq));

        // Once acknowledged, self-release or admin release succeeds cleanly
        openAlert.setStatus(AlertStatus.ACKNOWLEDGED);
        AtomicReference<AccountProtectionState> stateHolder = new AtomicReference<>(active);
        when(eventRepository.findMaxIdByActorUserId(1L)).thenReturn(88L);
        when(stateRepository.saveAndFlush(any())).thenAnswer(inv -> {
            AccountProtectionState s = inv.getArgument(0);
            stateHolder.set(s);
            return s;
        });
        when(stateRepository.findTopByUserIdOrderByActivatedAtDescIdDesc(1L))
                .thenAnswer(inv -> Optional.ofNullable(stateHolder.get()));
        when(auditLogRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        validReq.setTargetAccountId(1L);
        ProtectionStatusResponse released = service.releaseProtection(adminPrincipal, validReq);

        assertEquals(ProtectionStatus.RELEASED, released.getStatus());
        assertFalse(released.isActive());
        assertEquals("admin@example.com", released.getReleasedByEmail());
        assertEquals(Long.valueOf(88L), stateHolder.get().getReleasedEventWatermark());
        assertNull(stateHolder.get().getActiveSlotKey());
        verify(auditLogRepository).saveAndFlush(argThat(log ->
                log.getEventType() == ProtectionAuditEventType.PROTECTION_RELEASED
                        && Long.valueOf(99L).equals(log.getActorId())));
    }

    private AccountProtectionState activeStateFor(User user, Long alertId, int score) {
        AccountProtectionState s = new AccountProtectionState();
        s.setUser(user);
        s.setStatus(ProtectionStatus.ACTIVE);
        s.setActiveSlotKey(AccountProtectionState.activeSlotKeyForUser(user.getId()));
        s.setTriggeringAlertId(alertId);
        s.setRiskScoreAtActivation(score);
        s.setTriggerSummary("Mass deletion detected");
        s.setActivatedAt(fixedClock.instant());
        s.setLastStateUpdatedAt(fixedClock.instant());
        return s;
    }

    private SecurityAlert createAlert(Long id, User user, int score, AlertStatus status) {
        SecurityAlert a = new SecurityAlert();
        a.setUser(user);
        a.setRiskScore(score);
        a.setSeverity(score >= 75 ? AlertSeverity.CRITICAL : (score >= 50 ? AlertSeverity.HIGH : AlertSeverity.MEDIUM));
        a.setStatus(status);
        a.setExplanation("Test alert #" + id);
        try {
            var field = SecurityAlert.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(a, id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return a;
    }
}
