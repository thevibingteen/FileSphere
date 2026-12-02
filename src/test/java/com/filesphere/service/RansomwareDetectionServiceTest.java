package com.filesphere.service;

import com.filesphere.config.RansomwareDetectionProperties;
import com.filesphere.dto.SecurityAlertResponse;
import com.filesphere.dto.SecurityStatusResponse;
import com.filesphere.entity.*;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.repository.SecurityAlertRepository;
import com.filesphere.repository.SecurityBehaviorEventRepository;
import com.filesphere.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RansomwareDetectionServiceTest {

    @Mock private SecurityBehaviorEventRepository eventRepository;
    @Mock private SecurityAlertRepository alertRepository;
    @Mock private UserRepository userRepository;
    @Mock private PlatformTransactionManager transactionManager;

    private MutableClock clock;
    private RansomwareDetectionProperties properties;
    private RansomwareDetectionService service;
    private User user;
    private List<SecurityBehaviorEvent> inMemoryEvents;
    private List<SecurityAlert> inMemoryAlerts;
    private AtomicLong eventIdSeq;
    private AtomicLong alertIdSeq;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-11-30T10:00:00Z"));
        properties = new RansomwareDetectionProperties();
        user = new User();
        user.setId(1L);
        user.setName("Alice");
        user.setEmail("alice@example.com");

        inMemoryEvents = new ArrayList<>();
        inMemoryAlerts = new ArrayList<>();
        eventIdSeq = new AtomicLong(1L);
        alertIdSeq = new AtomicLong(1L);

        lenient().when(transactionManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        lenient().when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(user));
        lenient().when(userRepository.findById(1L)).thenReturn(Optional.of(user));

        lenient().when(eventRepository.existsByEventKey(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return inMemoryEvents.stream().anyMatch(e -> key.equals(e.getEventKey()));
        });

        lenient().when(eventRepository.saveAndFlush(any(SecurityBehaviorEvent.class))).thenAnswer(inv -> {
            SecurityBehaviorEvent evt = inv.getArgument(0);
            long id = eventIdSeq.getAndIncrement();
            setFieldId(evt, id);
            inMemoryEvents.add(evt);
            return evt;
        });

        lenient().when(eventRepository.findMaxIdByActorUserId(anyLong())).thenAnswer(inv -> {
            Long uid = inv.getArgument(0);
            return inMemoryEvents.stream()
                    .filter(e -> e.getActorUserId().equals(uid))
                    .mapToLong(SecurityBehaviorEvent::getId)
                    .max()
                    .orElse(0L);
        });

        lenient().when(eventRepository.summarizeWindowByActorAfterWatermark(anyLong(), any(), any(), anyLong()))
                .thenAnswer(inv -> {
                    Long uid = inv.getArgument(0);
                    Instant start = inv.getArgument(1);
                    Instant end = inv.getArgument(2);
                    long minId = inv.getArgument(3);

                    Map<SecurityEventCategory, List<SecurityBehaviorEvent>> grouped = new EnumMap<>(SecurityEventCategory.class);
                    for (SecurityBehaviorEvent e : inMemoryEvents) {
                        if (e.getActorUserId().equals(uid)
                                && e.getId() > minId
                                && !e.getOccurredAt().isBefore(start)
                                && !e.getOccurredAt().isAfter(end)) {
                            grouped.computeIfAbsent(e.getCategory(), k -> new ArrayList<>()).add(e);
                        }
                    }

                    List<Object[]> rows = new ArrayList<>();
                    for (var entry : grouped.entrySet()) {
                        long distinct = entry.getValue().stream().map(SecurityBehaviorEvent::getResourceId).distinct().count();
                        long count = entry.getValue().size();
                        long bytes = entry.getValue().stream().mapToLong(SecurityBehaviorEvent::getSizeBytes).sum();
                        rows.add(new Object[]{entry.getKey(), distinct, count, bytes});
                    }
                    return rows;
                });

        lenient().when(alertRepository.findFirstByActiveDeduplicationKey(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return inMemoryAlerts.stream().filter(a -> key.equals(a.getActiveDeduplicationKey())).findFirst();
        });

        lenient().when(alertRepository.findTopByUserIdAndStatusOrderByResolvedAtDescIdDesc(anyLong(), eq(AlertStatus.RESOLVED)))
                .thenAnswer(inv -> {
                    Long uid = inv.getArgument(0);
                    return inMemoryAlerts.stream()
                            .filter(a -> a.getUser().getId().equals(uid) && a.getStatus() == AlertStatus.RESOLVED)
                            .max(Comparator.comparing(SecurityAlert::getResolvedAt).thenComparing(SecurityAlert::getId));
                });

        lenient().when(alertRepository.findByIdAndUserId(anyLong(), anyLong())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            Long uid = inv.getArgument(1);
            return inMemoryAlerts.stream()
                    .filter(a -> a.getId().equals(id) && a.getUser().getId().equals(uid))
                    .findFirst();
        });

        lenient().when(alertRepository.countByUserIdAndStatus(anyLong(), any())).thenAnswer(inv -> {
            Long uid = inv.getArgument(0);
            AlertStatus status = inv.getArgument(1);
            return inMemoryAlerts.stream()
                    .filter(a -> a.getUser().getId().equals(uid) && a.getStatus() == status)
                    .count();
        });

        lenient().when(alertRepository.findMaxRiskScoreByUserIdAndStatus(anyLong(), any())).thenAnswer(inv -> {
            Long uid = inv.getArgument(0);
            AlertStatus status = inv.getArgument(1);
            return inMemoryAlerts.stream()
                    .filter(a -> a.getUser().getId().equals(uid) && a.getStatus() == status)
                    .mapToInt(SecurityAlert::getRiskScore)
                    .max()
                    .orElse(0);
        });

        lenient().when(alertRepository.saveAndFlush(any(SecurityAlert.class))).thenAnswer(inv -> {
            SecurityAlert a = inv.getArgument(0);
            if (a.getId() == null) {
                a.setId(alertIdSeq.getAndIncrement());
                inMemoryAlerts.add(a);
            }
            return a;
        });

        service = new RansomwareDetectionService(
                eventRepository, alertRepository, userRepository, properties, transactionManager, clock);
    }

    private static void setFieldId(SecurityBehaviorEvent evt, long id) {
        try {
            var field = SecurityBehaviorEvent.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(evt, id);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private Optional<SecurityAlertResponse> emit(String key, SecurityEventCategory cat, long resourceId, long sizeBytes, boolean background) {
        return service.processCommittedSignal(
                new SecurityBehaviorSignal(key, 1L, 1L, cat, resourceId, sizeBytes, background));
    }

    @Test
    void deletionsBelowAndAtThreshold_followExactRule1Semantics() {
        for (int i = 1; i <= 7; i++) {
            assertTrue(emit("del-" + i, SecurityEventCategory.FILE_DELETED_OR_TRASHED, i, 100L, false).isEmpty());
        }
        assertEquals(0, inMemoryAlerts.size());

        SecurityAlertResponse alert = emit("del-8", SecurityEventCategory.FILE_DELETED_OR_TRASHED, 8L, 100L, false)
                .orElseThrow();
        assertEquals(55, alert.getRiskScore());
        assertEquals(AlertSeverity.HIGH, alert.getSeverity());
        assertEquals(List.of("MASS_DELETION"), alert.getDetectionCategories());
        assertEquals(8, alert.getSuspiciousOperationCount());
        assertEquals(1, alert.getOccurrenceCount());
        assertEquals(AlertStatus.OPEN, alert.getStatus());
        assertTrue(alert.getExplanation().contains("threshold: 8"));
    }

    @Test
    void distinctResourceCounting_preventsTrashAndPermDeleteOfSameFileFromDoubleCounting() {
        // File 1..7 trashed + file 1 permanently deleted = still 7 distinct files!
        for (int i = 1; i <= 7; i++) {
            assertTrue(emit("trash-" + i, SecurityEventCategory.FILE_DELETED_OR_TRASHED, i, 50L, false).isEmpty());
        }
        assertTrue(emit("perm-1", SecurityEventCategory.FILE_DELETED_OR_TRASHED, 1L, 50L, false).isEmpty());
        assertEquals(0, inMemoryAlerts.size());
    }

    @Test
    void rapidModification_triggersAtTenDistinctFiles_andIgnoresTenVersionsOnSingleFile() {
        for (int v = 1; v <= 12; v++) {
            assertTrue(emit("single-file-v" + v, SecurityEventCategory.FILE_VERSION_CREATED_OR_MODIFIED, 99L, 1024L, false).isEmpty());
        }
        assertEquals(0, inMemoryAlerts.size());

        clock.advance(Duration.ofMinutes(10));
        for (int f = 1; f <= 9; f++) {
            assertTrue(emit("mod-" + f, SecurityEventCategory.FILE_VERSION_CREATED_OR_MODIFIED, 100L + f, 1024L, false).isEmpty());
        }
        SecurityAlertResponse alert = emit("mod-10", SecurityEventCategory.FILE_VERSION_CREATED_OR_MODIFIED, 110L, 1024L, false)
                .orElseThrow();
        assertEquals(45, alert.getRiskScore());
        assertEquals(AlertSeverity.MEDIUM, alert.getSeverity());
        assertEquals(List.of("RAPID_MODIFICATION"), alert.getDetectionCategories());
    }

    @Test
    void uploadBurstRules_distinguishSingleLargeUploadAndLowVolumeFromCombinedAndHighVolumeBursts() {
        // Single 3 GiB upload: no alert
        assertTrue(emit("up-3gb", SecurityEventCategory.FILE_UPLOAD_COMPLETED, 1L, 3L * 1024 * 1024 * 1024, false).isEmpty());
        assertEquals(0, inMemoryAlerts.size());

        // 20 total uploads totaling under 512 MiB (19 small ones + 1 large? Wait: use fresh window!)
        clock.advance(Duration.ofMinutes(10));
        for (int i = 1; i <= 20; i++) {
            assertTrue(emit("small-20-" + i, SecurityEventCategory.FILE_UPLOAD_COMPLETED, 200L + i, 1024L * 1024L, false).isEmpty());
        }
        assertEquals(0, inMemoryAlerts.size());

        // 35 small uploads within 5 minutes -> triggers high-volume count threshold (25 pts, MEDIUM)
        clock.advance(Duration.ofMinutes(10));
        for (int i = 1; i <= 34; i++) {
            assertTrue(emit("burst35-" + i, SecurityEventCategory.FILE_UPLOAD_COMPLETED, 300L + i, 10_000L, false).isEmpty());
        }
        SecurityAlertResponse highCountAlert = emit("burst35-35", SecurityEventCategory.FILE_UPLOAD_COMPLETED, 335L, 10_000L, false)
                .orElseThrow();
        assertEquals(25, highCountAlert.getRiskScore());
        assertEquals(AlertSeverity.MEDIUM, highCountAlert.getSeverity());
        assertTrue(highCountAlert.getExplanation().contains("supporting signal"));

        // Combined 20 uploads >= 512 MiB in a fresh window
        service.resolveAlert(highCountAlert.getId(), 1L);
        clock.advance(Duration.ofMinutes(10));
        long chunk = 30L * 1024 * 1024; // 20 * 30 MiB = 600 MiB >= 512 MiB
        for (int i = 1; i <= 19; i++) {
            assertTrue(emit("heavy-" + i, SecurityEventCategory.FILE_UPLOAD_COMPLETED, 400L + i, chunk, false).isEmpty());
        }
        SecurityAlertResponse combinedBytesAlert = emit("heavy-20", SecurityEventCategory.FILE_UPLOAD_COMPLETED, 420L, chunk, false)
                .orElseThrow();
        assertEquals(25, combinedBytesAlert.getRiskScore());
        assertEquals(20, combinedBytesAlert.getUploadedFilesCount());
    }

    @Test
    void combinedSignals_addBonusAndClampMaximumAt100() {
        // Rapid modification (45) + Upload burst (25) + Combined (+20) = 90 (CRITICAL)
        for (int i = 1; i <= 10; i++) {
            emit("mod-" + i, SecurityEventCategory.FILE_VERSION_CREATED_OR_MODIFIED, 10L + i, 500L, false);
        }
        long mb30 = 30L * 1024 * 1024;
        for (int i = 1; i <= 19; i++) {
            emit("up-" + i, SecurityEventCategory.FILE_UPLOAD_COMPLETED, 100L + i, mb30, false);
        }
        SecurityAlertResponse alert90 = emit("up-20", SecurityEventCategory.FILE_UPLOAD_COMPLETED, 120L, mb30, false)
                .orElseThrow();
        assertEquals(90, alert90.getRiskScore());
        assertEquals(AlertSeverity.CRITICAL, alert90.getSeverity());
        assertTrue(alert90.getDetectionCategories().contains("COMBINED_SUSPICIOUS_BEHAVIOUR"));

        // Add mass deletion (+55) -> raw 145 clamped to 100!
        for (int i = 1; i <= 7; i++) {
            emit("del-" + i, SecurityEventCategory.FILE_DELETED_OR_TRASHED, 500L + i, 100L, false);
        }
        SecurityAlertResponse clampedAlert = emit("del-8", SecurityEventCategory.FILE_DELETED_OR_TRASHED, 508L, 100L, false)
                .orElseThrow();
        assertEquals(100, clampedAlert.getRiskScore());
        assertEquals(AlertSeverity.CRITICAL, clampedAlert.getSeverity());
        assertEquals(1, inMemoryAlerts.size()); // Deduplicated into same alert!
        assertTrue(clampedAlert.getExplanation().contains("clamped to 100/100"));
    }

    @Test
    void rollingWindowAndConfigurableThresholds_workDeterministicallyWithInjectedClock() {
        // Split 5 deletions + 3 deletions across 6 minutes -> outside 5-min window -> no alert
        for (int i = 1; i <= 5; i++) {
            assertTrue(emit("early-" + i, SecurityEventCategory.FILE_DELETED_OR_TRASHED, i, 10L, false).isEmpty());
        }
        clock.advance(Duration.ofSeconds(305));
        for (int i = 6; i <= 8; i++) {
            assertTrue(emit("late-" + i, SecurityEventCategory.FILE_DELETED_OR_TRASHED, i, 10L, false).isEmpty());
        }
        assertEquals(0, inMemoryAlerts.size());

        // Background recovery events are ignored
        assertTrue(emit("bg-1", SecurityEventCategory.FILE_UPLOAD_COMPLETED, 999L, 999_999_999L, true).isEmpty());
        assertEquals(0, inMemoryEvents.stream().filter(e -> "bg-1".equals(e.getEventKey())).count());

        // Custom lower thresholds work cleanly
        properties.setMassDeletionThreshold(2);
        properties.setMassDeletionScore(30);
        properties.setMediumSeverityThreshold(20);
        properties.setHighSeverityThreshold(60);
        properties.setAlertThreshold(20);

        clock.advance(Duration.ofMinutes(10));
        assertTrue(emit("custom-1", SecurityEventCategory.FILE_DELETED_OR_TRASHED, 701L, 10L, false).isEmpty());
        SecurityAlertResponse customAlert = emit("custom-2", SecurityEventCategory.FILE_DELETED_OR_TRASHED, 702L, 10L, false)
                .orElseThrow();
        assertEquals(30, customAlert.getRiskScore());
        assertEquals(AlertSeverity.MEDIUM, customAlert.getSeverity());
    }

    @Test
    void alertLifecycle_transitionsCleanlyAndRejectsInvalidOperations() {
        for (int i = 1; i <= 8; i++) {
            emit("del-" + i, SecurityEventCategory.FILE_DELETED_OR_TRASHED, i, 10L, false);
        }
        SecurityAlert alert = inMemoryAlerts.get(0);

        SecurityAlertResponse acked = service.acknowledgeAlert(alert.getId(), 1L);
        assertEquals(AlertStatus.ACKNOWLEDGED, acked.getStatus());
        assertNotNull(acked.getAcknowledgedAt());

        SecurityAlertResponse resolved = service.resolveAlert(alert.getId(), 1L);
        assertEquals(AlertStatus.RESOLVED, resolved.getStatus());
        assertNotNull(resolved.getResolvedAt());
        assertNull(alert.getActiveDeduplicationKey());

        SecurityStatusResponse status = service.getSecurityStatus(1L);
        assertEquals(0, status.getRiskScore());
        assertEquals(AlertSeverity.LOW, status.getRiskLevel());
        assertEquals(0, status.getActiveAlertsCount());

        assertThrows(InvalidRequestException.class, () -> service.acknowledgeAlert(alert.getId(), 1L));
        assertThrows(ResourceNotFoundException.class, () -> service.getAlert(alert.getId(), 999L));
    }

    @Test
    void listenerIsolation_neverPropagatesDetectionFailures() {
        RansomwareDetectionService failingService = mock(RansomwareDetectionService.class);
        doThrow(new RuntimeException("Simulated DB timeout")).when(failingService).processCommittedSignal(any());
        RansomwareDetectionListener listener = new RansomwareDetectionListener(failingService);

        assertDoesNotThrow(() -> listener.onSecurityBehaviorSignal(
                new SecurityBehaviorSignal("fail-key", 1L, 1L, SecurityEventCategory.FILE_DELETED_OR_TRASHED, 5L, 100L, false)));
    }

    private static class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration d) {
            this.current = this.current.plus(d);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
