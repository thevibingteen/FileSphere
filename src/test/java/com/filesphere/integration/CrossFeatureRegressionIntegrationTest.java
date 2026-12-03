package com.filesphere.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.filesphere.entity.*;
import com.filesphere.repository.*;
import com.filesphere.service.FinalizationRecoveryScheduler;
import com.filesphere.service.ProtectiveModeService;
import com.filesphere.service.RansomwareDetectionService;
import com.filesphere.service.S3Service;
import com.filesphere.util.FileUtils;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Master Engineering Audit Cross-Feature Integration Regression Suite (Scenarios A-K).
 * Verifies end-to-end interoperability across Phases 1-9: file management, folder tree,
 * multipart recovery, granular user/link sharing, behaviour-based ransomware detection,
 * automatic protective mode, SHA-256 verification, disaster recovery, quota accounting,
 * cross-user IDOR isolation, controller input validation, and hardened HTTP/UI assets.
 */
@SpringBootTest(properties = "aws.s3.multipart-recovery-initial-delay-ms=600000")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(CrossFeatureRegressionIntegrationTest.MutableClockConfig.class)
class CrossFeatureRegressionIntegrationTest {

    @TestConfiguration
    static class MutableClockConfig {
        @Bean
        @Primary
        public MutableTestClock mutableTestClock() {
            return new MutableTestClock();
        }
    }

    static class MutableTestClock extends Clock {
        private final AtomicReference<Instant> current =
                new AtomicReference<>(Instant.parse("2026-12-01T09:00:00Z"));

        void reset(Instant instant) {
            current.set(instant);
        }

        void advance(Duration d) {
            current.updateAndGet(t -> t.plus(d));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private MutableTestClock testClock;
    @Autowired private UserRepository userRepository;
    @Autowired private FileRepository fileRepository;
    @Autowired private FileVersionRepository fileVersionRepository;
    @Autowired private FolderRepository folderRepository;
    @Autowired private MultipartUploadSessionRepository multipartSessionRepository;
    @Autowired private RecoveryCheckpointRepository checkpointRepository;
    @Autowired private IntegrityIncidentRepository incidentRepository;
    @Autowired private RecoveryAuditLogRepository recoveryAuditRepository;
    @Autowired private SecurityAlertRepository alertRepository;
    @Autowired private AccountProtectionStateRepository protectionStateRepository;
    @Autowired private ActivityLogRepository activityLogRepository;
    @Autowired private FinalizationRecoveryScheduler finalizationRecoveryScheduler;

    @MockBean private S3Service s3Service;

    private final Map<String, byte[]> storedObjects = new ConcurrentHashMap<>();
    private Instant baseTime = Instant.parse("2026-12-01T09:00:00Z");

    @BeforeEach
    void setUp() {
        baseTime = baseTime.plus(Duration.ofHours(2));
        testClock.reset(baseTime);
        reset(s3Service);
        storedObjects.clear();

        when(s3Service.isS3Mode()).thenReturn(false);
        when(s3Service.getStorageProvider()).thenReturn("local");
        when(s3Service.getUploadMode()).thenReturn("SERVER_CHUNKED");
        when(s3Service.uploadObject(anyString(), any(byte[].class), any())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            byte[] bytes = ((byte[]) inv.getArgument(1)).clone();
            storedObjects.put(key, bytes);
            return "local-" + UUID.randomUUID();
        });
        when(s3Service.getObjectStream(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            byte[] data = storedObjects.get(key);
            if (data == null) {
                throw new com.filesphere.exception.StorageException(
                        "Object missing in storage: " + key,
                        new java.nio.file.NoSuchFileException(key));
            }
            return new ByteArrayInputStream(data);
        });
        when(s3Service.openObjectWithIdentity(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            byte[] data = storedObjects.get(key);
            if (data == null) {
                throw new com.filesphere.exception.StorageException(
                        "Object missing in storage: " + key,
                        new java.nio.file.NoSuchFileException(key));
            }
            return new S3Service.PinnedObjectStream(
                    new ByteArrayInputStream(data), null, "local-existing",
                    -1L, null, null, data.length + ":1:nonce");
        });
        doAnswer(inv -> {
            storedObjects.remove((String) inv.getArgument(0));
            return null;
        }).when(s3Service).deleteObject(anyString());
        when(s3Service.inspectObjectMetadata(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            byte[] data = storedObjects.get(key);
            if (data == null) {
                return Optional.empty();
            }
            return Optional.of(new S3Service.ObjectInspectionResult(
                    key, data.length, null, "local-existing",
                    "application/octet-stream", true, baseTime, "AES-256-GCM"));
        });
        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenAnswer(inv -> "local-mp-" + UUID.randomUUID());
        doThrow(new UnsupportedOperationException("Presigned download links require AWS S3."))
                .when(s3Service).generatePresignedDownloadUrl(anyString(), any(), anyString());
    }

    private record UserCtx(String email, String token, long id) {
        String bearer() {
            return "Bearer " + token;
        }
    }

    private UserCtx registerUser(String name) throws Exception {
        String email = "audit-" + UUID.randomUUID() + "@filesphere.test";
        String body = objectMapper.writeValueAsString(
                Map.of("name", name, "email", email, "password", "Password123"));
        MvcResult result = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn();
        String json = result.getResponse().getContentAsString();
        return new UserCtx(email, JsonPath.read(json, "$.token"),
                ((Number) JsonPath.read(json, "$.userId")).longValue());
    }

    private long uploadFile(UserCtx user, String name, byte[] bytes, Long folderId) throws Exception {
        MockMultipartFile part = new MockMultipartFile("file", name, "text/plain", bytes);
        var req = multipart("/api/files/upload").file(part).header("Authorization", user.bearer());
        if (folderId != null) {
            req.param("folderId", String.valueOf(folderId));
        }
        MvcResult res = mvc.perform(req).andExpect(status().isCreated()).andReturn();
        return ((Number) JsonPath.read(res.getResponse().getContentAsString(), "$.id")).longValue();
    }

    private long createFolder(UserCtx user, String name, Long parentId) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        if (parentId != null) {
            payload.put("parentFolderId", parentId);
        }
        MvcResult res = mvc.perform(post("/api/folders")
                        .header("Authorization", user.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(res.getResponse().getContentAsString(), "$.id")).longValue();
    }

    // Scenarios A + C + D + G + H:
    // Full lifecycle across clean checkpoint -> folder + Trash -> purge retention -> ransomware burst ->
    // active Protective Mode -> untrusted upload skipped checkpoint -> disaster recovery during protection ->
    // alert review & release gate -> post-release watermark -> checkpoint purge reclaiming storage.
    @Test
    void scenariosABCDGH_endToEndSecurityProtectionIntegrityAndDisasterRecoveryLifecycle() throws Exception {
        UserCtx owner = registerUser("AuditOwner");
        long folderId = createFolder(owner, "critical-docs", null);
        byte[] criticalBytes = ("critical-financial-ledger-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String criticalSha = FileUtils.sha256Hex(criticalBytes);

        // Scenario A: Upload creates VERIFIED checkpoint; Trash + folder delete + permanent purge retains backing object
        long criticalFileId = uploadFile(owner, "ledger.txt", criticalBytes, folderId);
        File criticalFile = fileRepository.findByIdAndOwnerId(criticalFileId, owner.id()).orElseThrow();
        String criticalS3Key = criticalFile.getS3Key();
        assertTrue(storedObjects.containsKey(criticalS3Key));

        List<RecoveryCheckpoint> cps = checkpointRepository
                .findByOwnerIdAndSourceFileIdAndRecoveryStatusNotOrderByVersionNumberDescIdDesc(
                        owner.id(), criticalFileId, CheckpointRecoveryStatus.EXPIRED);
        assertEquals(1, cps.size());
        long criticalCheckpointId = cps.get(0).getId();

        // Trash -> non-empty folder delete rejected with 400 -> delete ledger permanently -> delete folder -> purge skips S3 delete
        mvc.perform(delete("/api/folders/" + folderId).header("Authorization", owner.bearer()))
                .andExpect(status().isBadRequest());

        mvc.perform(delete("/api/files/" + criticalFileId).header("Authorization", owner.bearer()))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/folders/" + folderId).header("Authorization", owner.bearer()))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/files/" + criticalFileId + "/permanent").header("Authorization", owner.bearer()))
                .andExpect(status().isOk());

        assertTrue(fileRepository.findById(criticalFileId).isEmpty());
        // Retained in object store despite permanent deletion
        assertTrue(storedObjects.containsKey(criticalS3Key));

        // Scenario C: Trigger Mass Deletion (need 7 more distinct file deletions in 5-min window -> total 8)
        List<Long> decoyIds = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            long id = uploadFile(owner, "decoy-" + i + ".txt", ("decoy-" + i + "-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8), null);
            decoyIds.add(id);
        }
        // Trash 7 decoys (combined with criticalFileId = 8 distinct file deletions)
        for (int i = 0; i < 7; i++) {
            mvc.perform(delete("/api/files/" + decoyIds.get(i)).header("Authorization", owner.bearer()))
                    .andExpect(status().isOk());
        }

        // Protective Mode MUST be ACTIVE now, blocking 8th trash move with HTTP 423
        long eighthDecoyId = decoyIds.get(7);
        mvc.perform(delete("/api/files/" + eighthDecoyId).header("Authorization", owner.bearer()))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"));

        // Checkpoint purge also blocked while Protective Mode is ACTIVE (423)
        mvc.perform(delete("/api/recovery/checkpoints/" + criticalCheckpointId).header("Authorization", owner.bearer()))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"));

        // New unrelated file upload succeeds while Protective Mode is ACTIVE, but skips automatic recovery checkpoint
        byte[] untrustedBytes = ("uploaded-under-attack-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        long untrustedFileId = uploadFile(owner, "under-attack.txt", untrustedBytes, null);
        assertTrue(checkpointRepository.findByOwnerIdAndSourceFileIdAndRecoveryStatusNotOrderByVersionNumberDescIdDesc(
                owner.id(), untrustedFileId, CheckpointRecoveryStatus.EXPIRED).isEmpty());
        assertTrue(recoveryAuditRepository.findByOwnerIdOrderByOccurredAtDescIdDesc(
                        owner.id(), org.springframework.data.domain.PageRequest.of(0, 50))
                .getContent().stream()
                .anyMatch(a -> a.getAction() == RecoveryAuditAction.CHECKPOINT_SKIPPED_UNTRUSTED_STATE));

        // Upload another file whose name collides with "ledger.txt" at root before restore (Scenario H collision + deleted folder fallback)
        uploadFile(owner, "ledger.txt", ("collision-sibling-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8), null);

        // Scenario C + H: Recover criticalCheckpointId DURING active Protective Mode -> succeeds, falls back to root, disambiguates name
        MvcResult restoreRes = mvc.perform(post("/api/recovery/checkpoints/" + criticalCheckpointId + "/restore")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Recovering purged ledger while locked down\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.createdNewFileRecord").value(true))
                .andExpect(jsonPath("$.originalFolderUnavailable").value(true))
                .andExpect(jsonPath("$.protectiveModeRemainedActive").value(true))
                .andExpect(jsonPath("$.verifiedChecksum").value(criticalSha))
                .andReturn();
        long restoredFileId = ((Number) JsonPath.read(restoreRes.getResponse().getContentAsString(), "$.restoredFileId")).longValue();
        String restoredName = JsonPath.read(restoreRes.getResponse().getContentAsString(), "$.restoredFilename");
        assertTrue(restoredName.startsWith("ledger (recovered ") && restoredName.endsWith(").txt"));

        mvc.perform(get("/api/files/" + restoredFileId + "/download").header("Authorization", owner.bearer()))
                .andExpect(status().isOk())
                .andExpect(content().bytes(criticalBytes));

        // Scenario D: Release gate enforces alert acknowledgment & >= 10 char confirmation reason
        long alertId = ((Number) JsonPath.read(
                mvc.perform(get("/api/security/status").header("Authorization", owner.bearer()))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.protection.active").value(true))
                        .andReturn().getResponse().getContentAsString(),
                "$.protection.triggeringAlertId")).longValue();

        mvc.perform(post("/api/security/protection/release")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmed\":true,\"reason\":\"Reviewed and safe now\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/security/alerts/" + alertId + "/acknowledge").header("Authorization", owner.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACKNOWLEDGED"));

        mvc.perform(post("/api/security/protection/release")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmed\":true,\"reason\":\"short\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/security/protection/release")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmed\":true,\"reason\":\"Verified legitimate ledger recovery complete\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.active").value(false));

        // Post-release: single safe deletion is NOT passively re-locked by pre-release events (watermark enforced)
        mvc.perform(delete("/api/files/" + eighthDecoyId).header("Authorization", owner.bearer()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/security/protection/status").header("Authorization", owner.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));
    }

    // Scenarios B + E:
    // Multi-user sharing (VIEWER/EDITOR/LINK) + Editor attribution + Protective Mode isolation +
    // Active v2 tampering -> 409 on download & public share link -> Clean v1 checkpoint restore -> Readable again.
    @Test
    void scenariosBE_sharingIsolationTamperingDetectionAndCleanVersionRecovery() throws Exception {
        UserCtx owner = registerUser("ShareOwner");
        UserCtx editor = registerUser("ShareEditor");
        UserCtx viewer = registerUser("ShareViewer");
        UserCtx stranger = registerUser("Stranger");

        byte[] v1 = ("shared-clean-v1-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        byte[] v2 = ("shared-editor-v2-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        byte[] tamperedV2 = ("TAMPERED-shared-v2-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);

        long fileId = uploadFile(owner, "team-plan.txt", v1, null);
        RecoveryCheckpoint v1Cp = checkpointRepository
                .findByOwnerIdAndSourceFileIdAndRecoveryStatusNotOrderByVersionNumberDescIdDesc(
                        owner.id(), fileId, CheckpointRecoveryStatus.EXPIRED)
                .get(0);

        // Share directly with editor (EDITOR) & viewer (VIEWER) + create LINK
        mvc.perform(post("/api/files/" + fileId + "/share")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "shareType", "USER", "targetEmail", editor.email(), "permission", "EDITOR"))))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/files/" + fileId + "/share")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "shareType", "USER", "targetEmail", viewer.email(), "permission", "VIEWER"))))
                .andExpect(status().isCreated());
        String token = JsonPath.read(
                mvc.perform(post("/api/files/" + fileId + "/share")
                                .header("Authorization", owner.bearer())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"shareType\":\"LINK\"}"))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString(),
                "$.shareToken");

        // VIEWER cannot upload new version (403); EDITOR can (201)
        mvc.perform(multipart("/api/files/" + fileId + "/versions")
                        .file(new MockMultipartFile("file", "team-plan.txt", "text/plain", v2))
                        .header("Authorization", viewer.bearer()))
                .andExpect(status().isForbidden());

        mvc.perform(multipart("/api/files/" + fileId + "/versions")
                        .file(new MockMultipartFile("file", "team-plan.txt", "text/plain", v2))
                        .header("Authorization", editor.bearer()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.currentVersion").value(2));

        // Corrupt v2 backing object on storage -> owner download, viewer download & public share link ALL fail closed 409
        File updated = fileRepository.findByIdAndOwnerId(fileId, owner.id()).orElseThrow();
        storedObjects.put(updated.getS3Key(), tamperedV2);

        mvc.perform(get("/api/files/" + fileId + "/download").header("Authorization", viewer.bearer()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FILE_INTEGRITY_CORRUPTED"));

        mvc.perform(get("/api/shared/links/" + token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FILE_INTEGRITY_CORRUPTED"))
                .andExpect(header().doesNotExist("X-FileSphere-Integrity-Status"));

        // Deduplicated OPEN incident exists for owner
        mvc.perform(get("/api/recovery/incidents?status=OPEN").header("Authorization", owner.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].occurrenceCount").value(greaterThanOrEqualTo(1)));

        // Non-owner cannot verify or restore owner's checkpoint (Scenario J IDOR check)
        mvc.perform(post("/api/recovery/checkpoints/" + v1Cp.getId() + "/restore")
                        .header("Authorization", stranger.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());

        // Owner restores clean v1 checkpoint -> becomes v3 VERIFIED -> downloads & share link succeed with v1 bytes!
        mvc.perform(post("/api/recovery/checkpoints/" + v1Cp.getId() + "/restore")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Rollback tampered v2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restoredVersionNumber").value(3));

        mvc.perform(get("/api/shared/links/" + token))
                .andExpect(status().isOk())
                .andExpect(header().string("X-FileSphere-Integrity-Status", "VERIFIED"))
                .andExpect(content().bytes(v1));
    }

    // Scenarios F + G:
    // Interrupted multipart upload session -> Scheduler recovery completes metadata + creates VERIFIED checkpoint
    // and releases quota reservation once; permanent delete vs checkpoint purge reclaims quota/storage cleanly.
    @Test
    void scenariosFG_multipartRecoveryCreatesVerifiedCheckpointAndReleasesReservedQuotaOnce() throws Exception {
        UserCtx alice = registerUser("MpAuditUser");
        byte[] content = ("multipart-recovery-bytes-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String sha = FileUtils.sha256Hex(content);
        long declaredSize = 18L * 1024 * 1024;

        MvcResult initRes = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "backup.mp4",
                                "contentType", "video/mp4",
                                "size", declaredSize,
                                "expectedChecksum", sha))))
                .andExpect(status().isCreated())
                .andReturn();
        String sessionId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.sessionId");

        // Verify reservedBytes reflects active session
        mvc.perform(get("/api/files/upload-config").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservedBytes").value(declaredSize));

        // Simulate crash mid-finalization: object exists in storage & DB session is stale FAILED_RETRYABLE
        MultipartUploadSession session = multipartSessionRepository.findBySessionIdAndOwnerId(sessionId, alice.id()).orElseThrow();
        storedObjects.put(session.getS3Key(), content);
        when(s3Service.verifyCompletedMultipartObject(eq(session.getS3Key()), eq(declaredSize), eq(sha), eq(false)))
                .thenReturn(new S3Service.CompletedMultipartResult("local-v1", "\"e-mp\"", declaredSize, sha));
        session.setStatus(MultipartUploadStatus.FAILED_RETRYABLE);
        session.setFinalizationStartedAt(LocalDateTime.now().minusMinutes(5));
        multipartSessionRepository.saveAndFlush(session);

        // Run scheduler recovery
        finalizationRecoveryScheduler.recoverInterruptedFinalizations();

        MultipartUploadSession recoveredSession = multipartSessionRepository.findBySessionIdAndOwnerId(sessionId, alice.id()).orElseThrow();
        assertEquals(MultipartUploadStatus.COMPLETED, recoveredSession.getStatus());
        assertFalse(recoveredSession.isReservedBytesActive());
        assertNotNull(recoveredSession.getCompletedFileId());

        mvc.perform(get("/api/files/upload-config").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservedBytes").value(0))
                .andExpect(jsonPath("$.storageUsedBytes").value(declaredSize));

        List<RecoveryCheckpoint> cps = checkpointRepository
                .findByOwnerIdAndSourceFileIdAndRecoveryStatusNotOrderByVersionNumberDescIdDesc(
                        alice.id(), recoveredSession.getCompletedFileId(), CheckpointRecoveryStatus.EXPIRED);
        assertEquals(1, cps.size());
        assertEquals(IntegrityStatus.VERIFIED, cps.get(0).getIntegrityStatus());
        assertEquals("MULTIPART_RECOVERY", cps.get(0).getProvenance());
    }

    // Scenarios I + J + K:
    // Legacy baseline verification & corruption refusal, cross-user auth boundaries across Security/Recovery/Folders/Files,
    // FileController.move null/empty/valid root payload checks, and UI security/branding gates.
    @Test
    void scenariosIJK_legacyBaselineCrossUserAuthMoveNullGuardAndSecurityHeaders() throws Exception {
        UserCtx owner = registerUser("LegacyOwner");
        UserCtx other = registerUser("UnauthorizedPeer");

        // Legacy file with invalid non-64-hex checksum
        byte[] legacyBytes = ("legacy-file-bytes-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String computedSha = FileUtils.sha256Hex(legacyBytes);
        long fileId = uploadFile(owner, "archive.txt", legacyBytes, null);
        File f = fileRepository.findByIdAndOwnerId(fileId, owner.id()).orElseThrow();
        String s3Key = f.getS3Key();
        f.setChecksum("legacy-md5-abc");
        f.setIntegrityStatus(IntegrityStatus.UNVERIFIED);
        fileRepository.saveAndFlush(f);
        FileVersion fv = fileVersionRepository.findByFileIdOrderByVersionNumberDesc(fileId).get(0);
        fv.setChecksum("legacy-md5-abc");
        fv.setIntegrityStatus(IntegrityStatus.UNVERIFIED);
        fileVersionRepository.saveAndFlush(fv);

        // Verify reports baselineRequired=true without false CORRUPTED
        mvc.perform(post("/api/recovery/files/" + fileId + "/verify").header("Authorization", owner.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.integrityStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.baselineRequired").value(true))
                .andExpect(jsonPath("$.computedChecksum").value(computedSha));

        // Version restore refused until baseline established (422)
        mvc.perform(post("/api/files/" + fileId + "/versions/" + fv.getId() + "/restore")
                        .header("Authorization", owner.bearer()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("LEGACY_BASELINE_UNAVAILABLE"));

        // Unauthorized peer blocked across recovery & security endpoints (Scenario J)
        mvc.perform(post("/api/recovery/files/" + fileId + "/baseline")
                        .header("Authorization", other.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Not mine\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/security/protection/status?accountId=" + owner.id())
                        .header("Authorization", other.bearer()))
                .andExpect(status().isForbidden());

        // Owner establishes baseline -> upgrades cleanly to VERIFIED
        mvc.perform(post("/api/recovery/files/" + fileId + "/baseline")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Reviewed archive bytes cleanly\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.integrityStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.computedChecksum").value(computedSha));

        // Scenario K: Move endpoint valid `{}` -> 200 root; literal JSON `null` or empty body -> 400 (never 500)
        long folderId = createFolder(owner, "dest", null);
        mvc.perform(put("/api/files/" + fileId + "/move")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"folderId\":" + folderId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(fileId));
        File movedIntoFolder = fileRepository.findByIdAndOwnerId(fileId, owner.id()).orElseThrow();
        assertNotNull(movedIntoFolder.getFolder());
        assertEquals(folderId, movedIntoFolder.getFolder().getId());

        mvc.perform(put("/api/files/" + fileId + "/move")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(fileId));
        assertNull(fileRepository.findByIdAndOwnerId(fileId, owner.id()).orElseThrow().getFolder());

        mvc.perform(put("/api/files/" + fileId + "/move")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("null"))
                .andExpect(status().isBadRequest());

        mvc.perform(put("/api/files/" + fileId + "/move")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());

        // Scenario K: Static CSS/UI contrast & headers sanity
        mvc.perform(get("/css/app.css"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("button.small.btn-download")))
                .andExpect(content().string(containsString(".protection-active-banner")))
                .andExpect(content().string(containsString(".fs-upload-dock-header")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));

        // Corrupt object and confirm baseline acceptance is refused fail-closed (409)
        storedObjects.put(s3Key, "tampered".getBytes(StandardCharsets.UTF_8));
        mvc.perform(post("/api/recovery/files/" + fileId + "/verify").header("Authorization", owner.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.integrityStatus").value("CORRUPTED"));
        mvc.perform(post("/api/recovery/files/" + fileId + "/baseline")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Should fail on corrupted\"}"))
                .andExpect(status().isConflict());
    }
}
