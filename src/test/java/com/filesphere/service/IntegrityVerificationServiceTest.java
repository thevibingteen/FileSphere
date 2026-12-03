package com.filesphere.service;

import com.filesphere.config.IntegrityProperties;
import com.filesphere.dto.IntegrityVerificationReportResponse;
import com.filesphere.entity.*;
import com.filesphere.exception.IntegrityViolationException;
import com.filesphere.exception.StorageException;
import com.filesphere.exception.StoragePreconditionFailedException;
import com.filesphere.repository.*;
import com.filesphere.util.FileUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class IntegrityVerificationServiceTest {

    @Mock private FileRepository fileRepository;
    @Mock private FileVersionRepository fileVersionRepository;
    @Mock private RecoveryCheckpointRepository checkpointRepository;
    @Mock private IntegrityIncidentRepository incidentRepository;
    @Mock private RecoveryAuditLogRepository auditLogRepository;
    @Mock private UserRepository userRepository;
    @Mock private ActivityLogService activityLogService;
    @Mock private S3Service s3Service;
    @Mock private PlatformTransactionManager txManager;

    private IntegrityProperties properties;
    private IntegrityVerificationService service;
    private User owner;

    @BeforeEach
    void setUp() {
        lenient().when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        properties = new IntegrityProperties();
        service = new IntegrityVerificationService(
                fileRepository, fileVersionRepository, checkpointRepository,
                incidentRepository, auditLogRepository, userRepository,
                activityLogService, s3Service, properties, txManager,
                Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC));

        owner = new User();
        owner.setId(1L);
        owner.setEmail("owner@test.com");
    }

    @Test
    void verifyFile_neverTrustsCompositeS3ChecksumOrEtag_andPassesOnlyOnRealFullSha256() {
        byte[] content = "real-file-bytes-for-s3-check".getBytes(StandardCharsets.UTF_8);
        String realSha = FileUtils.sha256Hex(content);

        File file = new File();
        file.setId(10L);
        file.setOwner(owner);
        file.setOriginalName("movie.mkv");
        file.setS3Key("users/1/movie.mkv");
        file.setSize((long) content.length);
        file.setChecksum(realSha);

        when(fileRepository.findByIdAndOwnerId(10L, 1L)).thenReturn(Optional.of(file));
        when(fileVersionRepository.findByFileIdAndS3Key(10L, "users/1/movie.mkv")).thenReturn(Optional.empty());
        // Composite multipart checksum & multipart ETag must NOT replace streaming full-file digest
        when(s3Service.inspectObjectMetadata("users/1/movie.mkv")).thenReturn(Optional.of(
                new S3Service.ObjectInspectionResult(
                        "users/1/movie.mkv", content.length, "\"abc123-5\"", "v1", "video/x-matroska",
                        true, Instant.now(), "AES256", "not-full-object==", "COMPOSITE")));
        when(s3Service.getObjectStream("users/1/movie.mkv")).thenReturn(new ByteArrayInputStream(content));
        when(fileVersionRepository.findByS3Key("users/1/movie.mkv")).thenReturn(List.of());
        when(checkpointRepository.findByOwnerIdAndS3KeyAndRecoveryStatusNot(1L, "users/1/movie.mkv", CheckpointRecoveryStatus.EXPIRED))
                .thenReturn(List.of());
        when(incidentRepository.findByOwnerIdAndS3KeyAndStatus(1L, "users/1/movie.mkv", IntegrityIncidentStatus.OPEN))
                .thenReturn(List.of());

        IntegrityVerificationReportResponse report = service.verifyFile(10L, 1L);

        assertTrue(report.verified());
        assertEquals(IntegrityStatus.VERIFIED, report.integrityStatus());
        assertEquals(realSha, report.computedChecksum());
        assertNull(report.nativeS3ChecksumSha256()); // COMPOSITE ignored
        assertEquals("COMPOSITE", report.nativeS3ChecksumType());
        assertEquals("\"abc123-5\"", report.s3ETag());
    }

    @Test
    void verifyFile_legacyMissingChecksum_returnsBaselineRequiredWithoutFalseCorrupted() {
        byte[] content = "legacy-pre-phase8-content".getBytes(StandardCharsets.UTF_8);
        String candidateSha = FileUtils.sha256Hex(content);

        File legacy = new File();
        legacy.setId(22L);
        legacy.setOwner(owner);
        legacy.setOriginalName("legacy.txt");
        legacy.setS3Key("users/1/legacy.txt");
        legacy.setSize((long) content.length);
        legacy.setChecksum("legacy-md5-placeholder");
        legacy.setIntegrityStatus(IntegrityStatus.UNVERIFIED);

        when(fileRepository.findByIdAndOwnerId(22L, 1L)).thenReturn(Optional.of(legacy));
        when(fileVersionRepository.findByFileIdAndS3Key(22L, "users/1/legacy.txt")).thenReturn(Optional.empty());
        when(s3Service.inspectObjectMetadata("users/1/legacy.txt")).thenReturn(Optional.empty());
        when(s3Service.getObjectStream("users/1/legacy.txt")).thenReturn(new ByteArrayInputStream(content));

        IntegrityVerificationReportResponse report = service.verifyFile(22L, 1L);

        assertFalse(report.verified());
        assertTrue(report.baselineRequired());
        assertEquals(IntegrityStatus.UNVERIFIED, report.integrityStatus());
        assertEquals(IntegrityFailureReason.LEGACY_CHECKSUM_UNAVAILABLE, report.failureReason());
        assertEquals(candidateSha, report.computedChecksum());
        verify(incidentRepository, never()).save(any());
    }

    @Test
    void verifyFile_whenAlreadyCorrupted_acceptBaselineRefuses() {
        File corrupted = new File();
        corrupted.setId(33L);
        corrupted.setOwner(owner);
        corrupted.setOriginalName("bad.bin");
        corrupted.setIntegrityStatus(IntegrityStatus.CORRUPTED);
        when(fileRepository.findByIdAndOwnerId(33L, 1L)).thenReturn(Optional.of(corrupted));

        IntegrityViolationException ex = assertThrows(IntegrityViolationException.class,
                () -> service.acceptFileBaseline(33L, 1L, "Accept corrupted?"));
        assertEquals("FILE_INTEGRITY_CORRUPTED", ex.getErrorCode());
        verify(s3Service, never()).getObjectStream(any());
    }

    @Test
    void decodeBase64ChecksumToHex_convertsFull32ByteDigestOnly() {
        byte[] thirtyTwo = new byte[32];
        for (int i = 0; i < 32; i++) thirtyTwo[i] = (byte) i;
        String b64 = Base64.getEncoder().encodeToString(thirtyTwo);

        String hex = IntegrityVerificationService.decodeBase64ChecksumToHex(b64);
        assertNotNull(hex);
        assertEquals(64, hex.length());
        assertNull(IntegrityVerificationService.decodeBase64ChecksumToHex("dG9vLXNob3J0"));
        assertNull(IntegrityVerificationService.decodeBase64ChecksumToHex("not valid base64!"));
    }

    @Test
    void openVerifyingDownloadStream_stagedVerificationBlocksCorruptedObjectBeforeServing() {
        byte[] expectedBytes = "expected-trusted-payload".getBytes(StandardCharsets.UTF_8);
        byte[] tamperedBytes = "tampered-corrupt-payload".getBytes(StandardCharsets.UTF_8);
        String expectedSha = FileUtils.sha256Hex(expectedBytes);

        File file = new File();
        file.setId(44L);
        file.setOwner(owner);
        file.setOriginalName("policy.txt");
        file.setS3Key("users/1/policy.txt");
        file.setSize((long) expectedBytes.length);
        file.setChecksum(expectedSha);
        file.setIntegrityStatus(IntegrityStatus.VERIFIED);

        when(s3Service.isS3Mode()).thenReturn(false);
        when(s3Service.getObjectStream("users/1/policy.txt")).thenReturn(new ByteArrayInputStream(tamperedBytes));
        when(fileRepository.findByIdAndOwnerId(44L, 1L)).thenReturn(Optional.of(file));
        when(fileVersionRepository.findByS3Key("users/1/policy.txt")).thenReturn(List.of());
        when(checkpointRepository.findByOwnerIdAndS3KeyAndRecoveryStatusNot(1L, "users/1/policy.txt", CheckpointRecoveryStatus.EXPIRED))
                .thenReturn(List.of());
        when(incidentRepository.findFirstByDedupKey(any())).thenReturn(Optional.empty());
        when(incidentRepository.saveAndFlush(any(IntegrityIncident.class))).thenAnswer(inv -> {
            IntegrityIncident inc = inv.getArgument(0);
            ReflectionTestUtils.setField(inc, "id", 99L);
            return inc;
        });

        IntegrityViolationException ex = assertThrows(IntegrityViolationException.class,
                () -> service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD"));
        assertEquals("FILE_INTEGRITY_CORRUPTED", ex.getErrorCode());
        assertEquals(IntegrityFailureReason.CHECKSUM_MISMATCH, ex.getFailureReason());
        verify(incidentRepository).saveAndFlush(any(IntegrityIncident.class));
    }

    @Test
    void openVerifyingDownloadStream_s3FullObjectSha256MatchUsesDirectSingleStream() throws Exception {
        byte[] payload = "single-put-aws-native-sha256".getBytes(StandardCharsets.UTF_8);
        String shaHex = FileUtils.sha256Hex(payload);
        byte[] rawDigest = java.security.MessageDigest.getInstance("SHA-256").digest(payload);
        String b64 = Base64.getEncoder().encodeToString(rawDigest);

        File file = new File();
        file.setId(45L);
        file.setOwner(owner);
        file.setOriginalName("aws-single.txt");
        file.setS3Key("users/1/aws-single.txt");
        file.setSize((long) payload.length);
        file.setChecksum(shaHex);
        file.setIntegrityStatus(IntegrityStatus.VERIFIED);

        when(s3Service.isS3Mode()).thenReturn(true);
        when(s3Service.inspectObjectMetadata("users/1/aws-single.txt")).thenReturn(Optional.of(
                new S3Service.ObjectInspectionResult(
                        "users/1/aws-single.txt", payload.length, "\"etag\"", "v1", "text/plain",
                        true, Instant.now(), "AES256", b64, "FULL_OBJECT")));
        when(s3Service.openPinnedObjectStream("users/1/aws-single.txt", "v1", "\"etag\"", null))
                .thenReturn(new S3Service.PinnedObjectStream(
                        new ByteArrayInputStream(payload), "\"etag\"", "v1", payload.length, b64, "FULL_OBJECT", null));

        try (var stream = service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD")) {
            assertArrayEquals(payload, stream.readAllBytes());
        }
        verify(s3Service, times(1)).openPinnedObjectStream("users/1/aws-single.txt", "v1", "\"etag\"", null);
        verify(s3Service, never()).getObjectStream("users/1/aws-single.txt");
    }

    @Test
    void openVerifyingDownloadStream_aboveStagingThresholdUsesPreflightAndRefusesCorrupted() {
        properties.setDownloadStagingMaxBytes(4L);
        byte[] expected = "expected-large-stream".getBytes(StandardCharsets.UTF_8);
        byte[] corrupt = "corrupt--large-stream".getBytes(StandardCharsets.UTF_8);
        String expectedSha = FileUtils.sha256Hex(expected);

        File file = new File();
        file.setId(46L);
        file.setOwner(owner);
        file.setOriginalName("large.mkv");
        file.setS3Key("users/1/large.mkv");
        file.setSize((long) expected.length);
        file.setChecksum(expectedSha);
        file.setIntegrityStatus(IntegrityStatus.VERIFIED);

        when(s3Service.isS3Mode()).thenReturn(true);
        when(s3Service.inspectObjectMetadata("users/1/large.mkv")).thenReturn(Optional.of(
                new S3Service.ObjectInspectionResult(
                        "users/1/large.mkv", expected.length, "\"etag-3\"", "v1", "video/x-matroska",
                        true, Instant.now(), "AES256", "composite==", "COMPOSITE")));
        when(s3Service.openObjectWithIdentity("users/1/large.mkv")).thenReturn(
                new S3Service.PinnedObjectStream(
                        new ByteArrayInputStream(corrupt), "\"etag-3\"", "v1", corrupt.length, null, "COMPOSITE", null));
        when(fileRepository.findByIdAndOwnerId(46L, 1L)).thenReturn(Optional.of(file));
        when(fileVersionRepository.findByS3Key("users/1/large.mkv")).thenReturn(List.of());
        when(checkpointRepository.findByOwnerIdAndS3KeyAndRecoveryStatusNot(1L, "users/1/large.mkv", CheckpointRecoveryStatus.EXPIRED))
                .thenReturn(List.of());
        when(incidentRepository.findFirstByDedupKey(any())).thenReturn(Optional.empty());
        when(incidentRepository.saveAndFlush(any(IntegrityIncident.class))).thenAnswer(inv -> {
            IntegrityIncident inc = inv.getArgument(0);
            ReflectionTestUtils.setField(inc, "id", 100L);
            return inc;
        });

        IntegrityViolationException ex = assertThrows(IntegrityViolationException.class,
                () -> service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD"));
        assertEquals("FILE_INTEGRITY_CORRUPTED", ex.getErrorCode());
        verify(s3Service, times(1)).openObjectWithIdentity("users/1/large.mkv");
        verify(s3Service, never()).openPinnedObjectStream(any(), any(), any(), any());
    }

    @Test
    void openVerifyingDownloadStream_s3FastPath_replacedAfterHead412FailsClosedWithIncident() throws Exception {
        byte[] payload = "trusted-s3-fastpath-bytes".getBytes(StandardCharsets.UTF_8);
        String shaHex = FileUtils.sha256Hex(payload);
        String b64 = Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(payload));

        File file = new File();
        file.setId(50L);
        file.setOwner(owner);
        file.setOriginalName("replaced.bin");
        file.setS3Key("users/1/replaced.bin");
        file.setSize((long) payload.length);
        file.setChecksum(shaHex);
        file.setIntegrityStatus(IntegrityStatus.VERIFIED);

        when(s3Service.isS3Mode()).thenReturn(true);
        when(s3Service.inspectObjectMetadata("users/1/replaced.bin")).thenReturn(Optional.of(
                new S3Service.ObjectInspectionResult(
                        "users/1/replaced.bin", payload.length, "\"etag-old\"", "v-old", "application/octet-stream",
                        true, Instant.now(), "AES256", b64, "FULL_OBJECT")));
        when(s3Service.openPinnedObjectStream("users/1/replaced.bin", "v-old", "\"etag-old\"", null))
                .thenThrow(new StoragePreconditionFailedException("HTTP 412 PreconditionFailed"));
        when(fileRepository.findByIdAndOwnerId(50L, 1L)).thenReturn(Optional.of(file));
        when(fileVersionRepository.findByS3Key("users/1/replaced.bin")).thenReturn(List.of());
        when(checkpointRepository.findByOwnerIdAndS3KeyAndRecoveryStatusNot(1L, "users/1/replaced.bin", CheckpointRecoveryStatus.EXPIRED))
                .thenReturn(List.of());
        when(incidentRepository.findFirstByDedupKey(any())).thenReturn(Optional.empty());
        when(incidentRepository.saveAndFlush(any(IntegrityIncident.class))).thenAnswer(inv -> {
            IntegrityIncident inc = inv.getArgument(0);
            ReflectionTestUtils.setField(inc, "id", 101L);
            return inc;
        });

        IntegrityViolationException ex = assertThrows(IntegrityViolationException.class,
                () -> service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD"));
        assertEquals("FILE_INTEGRITY_CORRUPTED", ex.getErrorCode());
        assertEquals(IntegrityStatus.CORRUPTED, file.getIntegrityStatus());
        verify(incidentRepository).saveAndFlush(any(IntegrityIncident.class));
    }

    @Test
    void openVerifyingDownloadStream_s3FastPath_withoutPinningValidatorsOrWithBadGetChecksumFailsSafe() throws Exception {
        byte[] payload = "spoofed-fastpath-bytes".getBytes(StandardCharsets.UTF_8);
        String shaHex = FileUtils.sha256Hex(payload);
        String b64 = Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(payload));
        String wrongB64 = Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest("other".getBytes(StandardCharsets.UTF_8)));

        File file = new File();
        file.setId(51L);
        file.setOwner(owner);
        file.setOriginalName("spoof.bin");
        file.setS3Key("users/1/spoof.bin");
        file.setSize((long) payload.length);
        file.setChecksum(shaHex);
        file.setIntegrityStatus(IntegrityStatus.VERIFIED);

        // Case 1: HEAD omits both ETag and VersionId -> fast-path must NOT run; falls back to staging GET
        when(s3Service.isS3Mode()).thenReturn(true);
        when(s3Service.inspectObjectMetadata("users/1/spoof.bin")).thenReturn(Optional.of(
                new S3Service.ObjectInspectionResult(
                        "users/1/spoof.bin", payload.length, null, null, "application/octet-stream",
                        true, Instant.now(), "AES256", b64, "FULL_OBJECT")));
        when(s3Service.getObjectStream("users/1/spoof.bin")).thenReturn(new ByteArrayInputStream(payload));

        try (var stagedStream = service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD")) {
            assertArrayEquals(payload, stagedStream.readAllBytes());
        }
        verify(s3Service, never()).openPinnedObjectStream(any(), any(), any(), any());

        // Case 2: HEAD returns ETag+VersionId, but GET response header checksum contradicts baseline -> fails closed
        when(s3Service.inspectObjectMetadata("users/1/spoof.bin")).thenReturn(Optional.of(
                new S3Service.ObjectInspectionResult(
                        "users/1/spoof.bin", payload.length, "\"etag-spoof\"", "v-spoof", "application/octet-stream",
                        true, Instant.now(), "AES256", b64, "FULL_OBJECT")));
        when(s3Service.openPinnedObjectStream("users/1/spoof.bin", "v-spoof", "\"etag-spoof\"", null))
                .thenReturn(new S3Service.PinnedObjectStream(
                        new ByteArrayInputStream(payload), "\"etag-spoof\"", "v-spoof", payload.length,
                        wrongB64, "FULL_OBJECT", null));
        when(fileRepository.findByIdAndOwnerId(51L, 1L)).thenReturn(Optional.of(file));
        when(fileVersionRepository.findByS3Key("users/1/spoof.bin")).thenReturn(List.of());
        when(checkpointRepository.findByOwnerIdAndS3KeyAndRecoveryStatusNot(1L, "users/1/spoof.bin", CheckpointRecoveryStatus.EXPIRED))
                .thenReturn(List.of());
        when(incidentRepository.findFirstByDedupKey(any())).thenReturn(Optional.empty());
        when(incidentRepository.saveAndFlush(any(IntegrityIncident.class))).thenAnswer(inv -> {
            IntegrityIncident inc = inv.getArgument(0);
            ReflectionTestUtils.setField(inc, "id", 102L);
            return inc;
        });

        IntegrityViolationException ex = assertThrows(IntegrityViolationException.class,
                () -> service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD"));
        assertEquals("FILE_INTEGRITY_CORRUPTED", ex.getErrorCode());
    }

    @Test
    void openVerifyingDownloadStream_preflightTwoGet_unchangedSucceedsAndMidRaceReplacementFails409BeforeServing() throws Exception {
        properties.setDownloadStagingMaxBytes(4L);
        byte[] payload = "preflight-large-object-bytes".getBytes(StandardCharsets.UTF_8);
        String shaHex = FileUtils.sha256Hex(payload);

        File file = new File();
        file.setId(52L);
        file.setOwner(owner);
        file.setOriginalName("big-video.mkv");
        file.setS3Key("users/1/big-video.mkv");
        file.setSize((long) payload.length);
        file.setChecksum(shaHex);
        file.setIntegrityStatus(IntegrityStatus.VERIFIED);

        // Unchanged between GET #1 and GET #2 -> GET #2 pinned with real VersionId + ETag
        when(s3Service.isS3Mode()).thenReturn(true);
        when(s3Service.inspectObjectMetadata("users/1/big-video.mkv")).thenReturn(Optional.empty());
        when(s3Service.openObjectWithIdentity("users/1/big-video.mkv")).thenReturn(
                new S3Service.PinnedObjectStream(
                        new ByteArrayInputStream(payload), "\"etag-big-1\"", "v-big-1", payload.length, null, null, null));
        when(s3Service.openPinnedObjectStream("users/1/big-video.mkv", "v-big-1", "\"etag-big-1\"", null)).thenReturn(
                new S3Service.PinnedObjectStream(
                        new ByteArrayInputStream(payload), "\"etag-big-1\"", "v-big-1", payload.length, null, null, null));

        try (InputStream in = service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD")) {
            assertArrayEquals(payload, in.readAllBytes());
        }

        // Race: replaced between GET #1 and GET #2 -> GET #2 throws 412 / precondition failure
        when(s3Service.openObjectWithIdentity("users/1/big-video.mkv")).thenReturn(
                new S3Service.PinnedObjectStream(
                        new ByteArrayInputStream(payload), "\"etag-big-1\"", "v-big-1", payload.length, null, null, null));
        when(s3Service.openPinnedObjectStream("users/1/big-video.mkv", "v-big-1", "\"etag-big-1\"", null))
                .thenThrow(new StoragePreconditionFailedException("ETag changed before GET #2"));
        when(fileRepository.findByIdAndOwnerId(52L, 1L)).thenReturn(Optional.of(file));
        when(fileVersionRepository.findByS3Key("users/1/big-video.mkv")).thenReturn(List.of());
        when(checkpointRepository.findByOwnerIdAndS3KeyAndRecoveryStatusNot(1L, "users/1/big-video.mkv", CheckpointRecoveryStatus.EXPIRED))
                .thenReturn(List.of());
        when(incidentRepository.findFirstByDedupKey(any())).thenReturn(Optional.empty());
        when(incidentRepository.saveAndFlush(any(IntegrityIncident.class))).thenAnswer(inv -> {
            IntegrityIncident inc = inv.getArgument(0);
            ReflectionTestUtils.setField(inc, "id", 103L);
            return inc;
        });

        IntegrityViolationException raceEx = assertThrows(IntegrityViolationException.class,
                () -> service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD"));
        assertEquals("FILE_INTEGRITY_CORRUPTED", raceEx.getErrorCode());

        // Local mode preflight race also pins by localIdentityToken
        file.setIntegrityStatus(IntegrityStatus.VERIFIED);
        when(s3Service.isS3Mode()).thenReturn(false);
        when(s3Service.openObjectWithIdentity("users/1/big-video.mkv")).thenReturn(
                new S3Service.PinnedObjectStream(
                        new ByteArrayInputStream(payload), null, "local-existing", -1L, null, null, "48:100.0:nonce1"));
        when(s3Service.openPinnedObjectStream("users/1/big-video.mkv", null, null, "48:100.0:nonce1"))
                .thenThrow(new StoragePreconditionFailedException("Local nonce changed"));

        IntegrityViolationException localRaceEx = assertThrows(IntegrityViolationException.class,
                () -> service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD"));
        assertEquals("FILE_INTEGRITY_CORRUPTED", localRaceEx.getErrorCode());
    }

    @Test
    void openVerifyingDownloadStream_stagedSizeMismatchIoFailureAndTempCleanupLeaveZeroTempFiles() throws Exception {
        byte[] expected = "staging-temp-cleanup-bytes".getBytes(StandardCharsets.UTF_8);
        String expectedSha = FileUtils.sha256Hex(expected);

        File file = new File();
        file.setId(53L);
        file.setOwner(owner);
        file.setOriginalName("staged.txt");
        file.setS3Key("users/1/staged.txt");
        file.setSize((long) expected.length);
        file.setChecksum(expectedSha);
        file.setIntegrityStatus(IntegrityStatus.VERIFIED);

        Path sysTemp = Path.of(System.getProperty("java.io.tmpdir"));
        Set<Path> beforeTempFiles = listDLTempFiles(sysTemp);

        // 1. Valid staged download deletes temp file on close
        when(s3Service.isS3Mode()).thenReturn(false);
        when(s3Service.getObjectStream("users/1/staged.txt")).thenReturn(new ByteArrayInputStream(expected));
        try (InputStream okStream = service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD")) {
            assertArrayEquals(expected, okStream.readAllBytes());
        }
        assertEquals(beforeTempFiles, listDLTempFiles(sysTemp));

        // 2. IO error during staging cleans up temp file and maps to StorageException
        InputStream failingStream = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("disk/network drop mid-staging");
            }
        };
        when(s3Service.getObjectStream("users/1/staged.txt")).thenReturn(failingStream);
        assertThrows(StorageException.class,
                () -> service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD"));
        assertEquals(beforeTempFiles, listDLTempFiles(sysTemp));

        // 3. Size mismatch during staging cleans up temp file and rejects 409
        when(s3Service.getObjectStream("users/1/staged.txt")).thenReturn(new ByteArrayInputStream("short".getBytes(StandardCharsets.UTF_8)));
        when(fileRepository.findByIdAndOwnerId(53L, 1L)).thenReturn(Optional.of(file));
        when(fileVersionRepository.findByS3Key("users/1/staged.txt")).thenReturn(List.of());
        when(checkpointRepository.findByOwnerIdAndS3KeyAndRecoveryStatusNot(1L, "users/1/staged.txt", CheckpointRecoveryStatus.EXPIRED))
                .thenReturn(List.of());
        when(incidentRepository.findFirstByDedupKey(any())).thenReturn(Optional.empty());
        when(incidentRepository.saveAndFlush(any(IntegrityIncident.class))).thenAnswer(inv -> {
            IntegrityIncident inc = inv.getArgument(0);
            ReflectionTestUtils.setField(inc, "id", 104L);
            return inc;
        });

        IntegrityViolationException sizeEx = assertThrows(IntegrityViolationException.class,
                () -> service.openVerifyingDownloadStream(file, null, 1L, "DOWNLOAD"));
        assertEquals(IntegrityFailureReason.SIZE_MISMATCH, sizeEx.getFailureReason());
        assertEquals(beforeTempFiles, listDLTempFiles(sysTemp));
    }

    private Set<Path> listDLTempFiles(Path dir) throws IOException {
        try (Stream<Path> walk = Files.list(dir)) {
            return walk.filter(p -> p.getFileName().toString().startsWith("filesphere-dl-"))
                    .collect(Collectors.toSet());
        }
    }
}
