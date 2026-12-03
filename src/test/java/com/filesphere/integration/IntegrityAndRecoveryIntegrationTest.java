package com.filesphere.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.filesphere.entity.*;
import com.filesphere.exception.StorageException;
import com.filesphere.exception.StoragePreconditionFailedException;
import com.filesphere.repository.*;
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
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;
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
 * End-to-end integration test suite for Phase 8 (SHA-256 Verified Disaster Recovery):
 *  - Upload/version/multipart SHA-256 checkpoint creation & risk/protection trust guards
 *  - Streaming SHA-256 download & version download verification, mismatch detection, fail-closed refusal
 *  - Incomplete stream safety & deduplicated persistent incidents
 *  - Trash/permanent delete checkpoint retention & non-destructive verify-before-restore recovery
 *  - Preserved good checkpoints when newer versions are corrupted
 *  - Protective Mode interoperability (restores allowed, purges blocked, no false alerts)
 *  - Legacy UNVERIFIED baseline acceptance & S3 presigned link safety
 *  - Cross-user authorization boundaries
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(IntegrityAndRecoveryIntegrationTest.MutableClockConfig.class)
class IntegrityAndRecoveryIntegrationTest {

    @TestConfiguration
    static class MutableClockConfig {
        @Bean
        @Primary
        public MutableTestClock mutableTestClock() {
            return new MutableTestClock();
        }
    }

    static class MutableTestClock extends Clock {
        private final AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-11-30T14:00:00Z"));

        void reset(Instant instant) {
            current.set(instant);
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
    @Autowired private FileRepository fileRepository;
    @Autowired private FileVersionRepository fileVersionRepository;
    @Autowired private RecoveryCheckpointRepository checkpointRepository;
    @Autowired private IntegrityIncidentRepository incidentRepository;
    @Autowired private RecoveryAuditLogRepository auditLogRepository;
    @Autowired private SecurityAlertRepository alertRepository;
    @Autowired private ActivityLogRepository activityLogRepository;

    @MockBean private S3Service s3Service;

    private final Map<String, byte[]> storedObjects = new ConcurrentHashMap<>();
    private Instant baseTime = Instant.parse("2026-11-30T14:00:00Z");

    @BeforeEach
    void setUp() {
        baseTime = baseTime.plus(Duration.ofHours(3));
        testClock.reset(baseTime);
        reset(s3Service);
        storedObjects.clear();
        when(s3Service.uploadObject(anyString(), any(byte[].class), any())).thenAnswer(inv -> {
            storedObjects.put(inv.getArgument(0), ((byte[]) inv.getArgument(1)).clone());
            return "s3-ver-" + UUID.randomUUID();
        });
        when(s3Service.getObjectStream(anyString())).thenAnswer(inv -> {
            byte[] data = storedObjects.get(inv.getArgument(0));
            if (data == null) {
                throw new com.filesphere.exception.StorageException("Requested object was not found in AWS S3 during download.",
                        new java.nio.file.NoSuchFileException(inv.getArgument(0)));
            }
            return new ByteArrayInputStream(data);
        });
        when(s3Service.inspectObjectMetadata(anyString())).thenAnswer(inv -> {
            byte[] data = storedObjects.get(inv.getArgument(0));
            if (data == null) return Optional.empty();
            return Optional.of(new S3Service.ObjectInspectionResult(
                    inv.getArgument(0), data.length, "\"etag-" + data.length + "\"",
                    "v1", "application/octet-stream", true, baseTime, "AES256"));
        });
        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenAnswer(inv -> "up-" + UUID.randomUUID());
        doThrow(new UnsupportedOperationException("Presigned download links require AWS S3."))
                .when(s3Service).generatePresignedDownloadUrl(anyString(), any(), anyString());
        when(s3Service.getStorageProvider()).thenReturn("local");
        when(s3Service.getUploadMode()).thenReturn("SERVER_CHUNKED");
    }

    private record UserCtx(String email, String token, long id) {
        String bearer() {
            return "Bearer " + token;
        }
    }

    private UserCtx registerUser(String name) throws Exception {
        String email = "rec-" + UUID.randomUUID() + "@test.com";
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
        if (folderId != null) req.param("folderId", String.valueOf(folderId));
        MvcResult res = mvc.perform(req).andExpect(status().isCreated()).andReturn();
        return ((Number) JsonPath.read(res.getResponse().getContentAsString(), "$.id")).longValue();
    }

    private long createFolder(UserCtx user, String name) throws Exception {
        MvcResult res = mvc.perform(post("/api/folders")
                        .header("Authorization", user.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", name))))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(res.getResponse().getContentAsString(), "$.id")).longValue();
    }

    // ---------------- 1. Upload & Multipart Checkpoints ----------------

    @Test
    void uploadAndMultipartCommit_persistSha256VerifiedStatusAndRecoveryPoint() throws Exception {
        UserCtx alice = registerUser("CleanUploader");
        byte[] content = ("verified-document-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String expectedSha = FileUtils.sha256Hex(content);

        long fileId = uploadFile(alice, "contract.pdf", content, null);

        mvc.perform(get("/api/files/" + fileId).header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checksum").value(expectedSha))
                .andExpect(jsonPath("$.checksumAlgorithm").value("SHA-256"))
                .andExpect(jsonPath("$.integrityStatus").value("VERIFIED"));

        mvc.perform(get("/api/recovery/checkpoints").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].sourceFileId").value(fileId))
                .andExpect(jsonPath("$.content[0].expectedChecksum").value(expectedSha))
                .andExpect(jsonPath("$.content[0].trustLabel").value("VERIFIED RECOVERY POINT"))
                .andExpect(jsonPath("$.content[0].integrityStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.content[0].creationRiskScore").value(0));

        // Multipart commit should also verify & create checkpoint automatically
        byte[] mpBytes = ("multipart-verified-video-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String mpSha = FileUtils.sha256Hex(mpBytes);
        long mpSize = 18L * 1024 * 1024;
        when(s3Service.uploadLocalMultipartPart(anyString(), anyInt(), any()))
                .thenReturn(new S3Service.LocalPartUploadResult("\"e1\"", 16L * 1024 * 1024))
                .thenReturn(new S3Service.LocalPartUploadResult("\"e2\"", 2L * 1024 * 1024));
        when(s3Service.completeMultipartUpload(anyString(), anyString(), eq(mpSize), anyList(), eq(mpSha)))
                .thenAnswer(inv -> {
                    storedObjects.put(inv.getArgument(0), mpBytes);
                    return new S3Service.CompletedMultipartResult("local-mp-v1", mpSize, mpSha);
                });

        MvcResult initRes = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "capture.mp4",
                                "contentType", "video/mp4",
                                "size", mpSize,
                                "expectedChecksum", mpSha))))
                .andExpect(status().isCreated())
                .andReturn();
        String sessionId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.sessionId");

        mvc.perform(put("/api/files/multipart/" + sessionId + "/parts/1")
                        .content("chunk-1".getBytes(StandardCharsets.UTF_8))
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isOk());
        mvc.perform(put("/api/files/multipart/" + sessionId + "/parts/2")
                        .content("chunk-2".getBytes(StandardCharsets.UTF_8))
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isOk());

        mvc.perform(post("/api/files/multipart/" + sessionId + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"parts\":[{\"partNumber\":1,\"eTag\":\"\\\"e1\\\"\"},{\"partNumber\":2,\"eTag\":\"\\\"e2\\\"\"}]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.checksum").value(mpSha))
                .andExpect(jsonPath("$.integrityStatus").value("VERIFIED"));

        mvc.perform(get("/api/recovery/summary").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verifiedCheckpoints").value(2));
    }

    // ---------------- 2. Streaming Download, Tampering Detection & Fail-Closed Refusal ----------------

    @Test
    void downloadAndShareLinkAndVersionDownload_detectTampering_createDeduplicatedIncident_andRefuseFutureReads() throws Exception {
        UserCtx alice = registerUser("IntegrityAlice");
        byte[] v1Clean = ("v1-original-clean-bytes-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        byte[] v2Clean = ("v2-updated-bytes-will-tamper-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        byte[] tamperedV2 = ("v2-CORRUPTED-bytes-injected!!" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);

        long fileId = uploadFile(alice, "doc.txt", v1Clean, null);
        mvc.perform(multipart("/api/files/" + fileId + "/versions")
                        .file(new MockMultipartFile("file", "doc.txt", "text/plain", v2Clean))
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isCreated());

        // Clean current & version downloads succeed
        mvc.perform(get("/api/files/" + fileId + "/download").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(content().bytes(v2Clean));

        MvcResult versRes = mvc.perform(get("/api/files/" + fileId + "/versions").header("Authorization", alice.bearer()))
                .andExpect(status().isOk()).andReturn();
        long v1Id = ((Number) JsonPath.read(versRes.getResponse().getContentAsString(), "$[1].id")).longValue();
        long v2Id = ((Number) JsonPath.read(versRes.getResponse().getContentAsString(), "$[0].id")).longValue();

        mvc.perform(get("/api/files/" + fileId + "/versions/" + v1Id + "/download").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(content().bytes(v1Clean));

        // Create a share link while clean -> works cleanly
        MvcResult linkRes = mvc.perform(post("/api/files/" + fileId + "/share")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\"}"))
                .andExpect(status().isCreated()).andReturn();
        String shareToken = JsonPath.read(linkRes.getResponse().getContentAsString(), "$.shareToken");

        mvc.perform(get("/api/shared/links/" + shareToken))
                .andExpect(status().isOk())
                .andExpect(header().string("X-FileSphere-Integrity-Status", "VERIFIED"))
                .andExpect(content().bytes(v2Clean));

        // Silently corrupt v2's storage object ONLY!
        File fileRow = fileRepository.findByIdAndOwnerId(fileId, alice.id()).orElseThrow();
        storedObjects.put(fileRow.getS3Key(), tamperedV2);

        // Next download detects SHA-256 mismatch -> 409 Conflict + CORRUPTED + IntegrityIncident!
        mvc.perform(get("/api/files/" + fileId + "/download").header("Authorization", alice.bearer()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FILE_INTEGRITY_CORRUPTED"));

        // Future file download, version download, and share-link access ALL fail closed immediately without re-reading storage!
        mvc.perform(get("/api/files/" + fileId + "/download").header("Authorization", alice.bearer()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FILE_INTEGRITY_CORRUPTED"));
        mvc.perform(get("/api/files/" + fileId + "/versions/" + v2Id + "/download").header("Authorization", alice.bearer()))
                .andExpect(status().isConflict());
        mvc.perform(get("/api/shared/links/" + shareToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FILE_INTEGRITY_CORRUPTED"));

        // Manual verify re-runs on tampered object -> increments occurrenceCount cleanly without duplicate incident rows!
        mvc.perform(post("/api/recovery/files/" + fileId + "/verify").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verified").value(false))
                .andExpect(jsonPath("$.integrityStatus").value("CORRUPTED"))
                .andExpect(jsonPath("$.failureReason").value("CHECKSUM_MISMATCH"));

        MvcResult incList = mvc.perform(get("/api/recovery/incidents").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].occurrenceCount").value(2))
                .andExpect(jsonPath("$.content[0].status").value("OPEN"))
                .andReturn();
        long incId = ((Number) JsonPath.read(incList.getResponse().getContentAsString(), "$.content[0].id")).longValue();

        // Meanwhile v1's checkpoint remained VERIFIED and unaffected! Restore v1 -> creates v3!
        List<RecoveryCheckpoint> allCps = checkpointRepository.findByOwnerIdOrderByCreatedAtDescIdDesc(
                alice.id(), org.springframework.data.domain.PageRequest.of(0, 10)).getContent();
        RecoveryCheckpoint v1Cp = allCps.stream().filter(c -> c.getVersionNumber() == 1).findFirst().orElseThrow();
        RecoveryCheckpoint v2Cp = allCps.stream().filter(c -> c.getVersionNumber() == 2).findFirst().orElseThrow();
        assertEquals(IntegrityStatus.VERIFIED, v1Cp.getIntegrityStatus());
        assertEquals(IntegrityStatus.CORRUPTED, v2Cp.getIntegrityStatus());

        // Attempting to restore corrupted v2 checkpoint or corrupted v2 FileVersion is refused BEFORE commit!
        mvc.perform(post("/api/recovery/checkpoints/" + v2Cp.getId() + "/restore")
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FILE_INTEGRITY_CORRUPTED"));
        mvc.perform(post("/api/files/" + fileId + "/versions/" + v2Id + "/restore")
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isConflict());

        // Restoring v1 checkpoint verifies v1 bytes cleanly -> creates v3, preserves v2 CORRUPTED record!
        mvc.perform(post("/api/recovery/checkpoints/" + v1Cp.getId() + "/restore")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Recovering verified v1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restoredVersionNumber").value(3))
                .andExpect(jsonPath("$.integrityStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.verifiedChecksum").value(FileUtils.sha256Hex(v1Clean)));

        // Resolve the incident cleanly in Recovery Center
        mvc.perform(post("/api/recovery/incidents/" + incId + "/resolve")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"notes\":\"Restored clean v1 as v3\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"));
    }

    // ---------------- 3. Missing Object Detection & Early Stream Abort Safety ----------------

    @Test
    void missingStorageObject_isMarkedCorrupted_andEarlyIoFailureIsNotFalselyMarkedVerified() throws Exception {
        UserCtx bob = registerUser("StreamBob");
        byte[] data = ("missing-or-cut-bytes-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        long fId = uploadFile(bob, "gone.txt", data, null);

        // Simulate missing object on manual verify
        File row = fileRepository.findByIdAndOwnerId(fId, bob.id()).orElseThrow();
        storedObjects.remove(row.getS3Key());

        mvc.perform(post("/api/recovery/files/" + fId + "/verify").header("Authorization", bob.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verified").value(false))
                .andExpect(jsonPath("$.storageObjectExists").value(false))
                .andExpect(jsonPath("$.failureReason").value("MISSING_OBJECT"))
                .andExpect(jsonPath("$.integrityStatus").value("CORRUPTED"));

        // Now upload an UNVERIFIED legacy-flagged file where stream drops partway -> must stay UNVERIFIED!
        byte[] uncut = ("legacy-io-abort-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        long f2 = uploadFile(bob, "cut.txt", uncut, null);
        File row2 = fileRepository.findByIdAndOwnerId(f2, bob.id()).orElseThrow();
        row2.setIntegrityStatus(IntegrityStatus.UNVERIFIED);
        fileRepository.saveAndFlush(row2);

        when(s3Service.getObjectStream(row2.getS3Key())).thenAnswer(inv -> new InputStream() {
            int sent = 0;

            @Override
            public int read() throws IOException {
                if (sent++ < 5) return uncut[sent - 1] & 0xFF;
                throw new IOException("Simulated network drop mid-transfer");
            }
        });

        mvc.perform(post("/api/recovery/files/" + f2 + "/verify").header("Authorization", bob.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verified").value(false))
                .andExpect(jsonPath("$.failureReason").value("STORAGE_READ_FAILURE"))
                .andExpect(jsonPath("$.integrityStatus").value("UNVERIFIED"));
    }

    // ---------------- 4. Permanent Delete Retention, Folder Fallback & Filename Collision ----------------

    @Test
    void permanentDelete_retainsCheckpointObject_recreatesOnRestoreWithDeletedFolderFallbackAndCollisionSafeName() throws Exception {
        UserCtx carol = registerUser("RetentionCarol");
        long folderId = createFolder(carol, "ArchiveFolder");
        byte[] important = ("irreplaceable-data-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        long fileId = uploadFile(carol, "budget.pdf", important, folderId);

        // Trash, delete parent folder too, and permanently delete file
        mvc.perform(delete("/api/files/" + fileId).header("Authorization", carol.bearer())).andExpect(status().isOk());
        mvc.perform(delete("/api/folders/" + folderId).header("Authorization", carol.bearer())).andExpect(status().isOk());
        mvc.perform(delete("/api/files/" + fileId + "/permanent").header("Authorization", carol.bearer()))
                .andExpect(status().isOk());

        verify(s3Service, never()).deleteObject(anyString());
        assertTrue(fileRepository.findByIdAndOwnerId(fileId, carol.id()).isEmpty());

        MvcResult cpRes = mvc.perform(get("/api/recovery/checkpoints").header("Authorization", carol.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].sourceFileDeleted").value(true))
                .andReturn();
        long cpId = ((Number) JsonPath.read(cpRes.getResponse().getContentAsString(), "$.content[0].id")).longValue();

        // Also upload an unrelated file named "budget.pdf" in root so restore triggers filename disambiguation!
        uploadFile(carol, "budget.pdf", ("other-root-budget-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8), null);

        // Restore permanently deleted checkpoint -> verifies bytes, falls back to root, disambiguates filename!
        mvc.perform(post("/api/recovery/checkpoints/" + cpId + "/restore").header("Authorization", carol.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.createdNewFileRecord").value(true))
                .andExpect(jsonPath("$.originalFolderUnavailable").value(true))
                .andExpect(jsonPath("$.restoredFilename", startsWith("budget (recovered ")))
                .andExpect(jsonPath("$.verifiedChecksum").value(FileUtils.sha256Hex(important)));
    }

    // ---------------- 5. Protective Mode + Risk Threshold Rules & No False Ransomware Signals ----------------

    @Test
    void highRiskAndProtectiveMode_blockAutomaticCheckpoints_blockPurge_yetPermitSafeRecoveryWithoutAlerts() throws Exception {
        UserCtx dave = registerUser("ProtectedDave");
        // Upload clean file BEFORE attack -> receives trusted VERIFIED RECOVERY POINT
        byte[] crownJewel = ("clean-crown-jewel-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        long cleanId = uploadFile(dave, "crown.txt", crownJewel, null);
        long cleanCpId = checkpointRepository.findByOwnerIdOrderByCreatedAtDescIdDesc(
                dave.id(), org.springframework.data.domain.PageRequest.of(0, 10)).getContent().get(0).getId();

        // Trigger mass deletion (8 trashed files -> risk >= 55 -> Protective Mode ACTIVE!)
        for (int i = 1; i <= 8; i++) {
            long fid = uploadFile(dave, "bait-" + i + ".txt", ("bait-" + i + "-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8), null);
            mvc.perform(delete("/api/files/" + fid).header("Authorization", dave.bearer())).andExpect(status().isOk());
        }

        mvc.perform(get("/api/security/status").header("Authorization", dave.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.protection.status").value("ACTIVE"));

        long checkpointsBeforeAttackUpload = checkpointRepository.countByOwnerIdAndRecoveryStatusNot(
                dave.id(), CheckpointRecoveryStatus.EXPIRED);
        long alertsBeforeRecovery = alertRepository.count();

        // Upload new file WHILE Protective Mode is ACTIVE (and risk >= 25) -> MUST NOT receive automatic trusted checkpoint!
        uploadFile(dave, "suspect-upload.txt", ("during-attack-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8), null);
        assertEquals(checkpointsBeforeAttackUpload,
                checkpointRepository.countByOwnerIdAndRecoveryStatusNot(dave.id(), CheckpointRecoveryStatus.EXPIRED));

        // Purging checkpoint while Protective Mode is ACTIVE -> blocked with 423 Locked
        mvc.perform(delete("/api/recovery/checkpoints/" + cleanCpId).header("Authorization", dave.bearer()))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"));

        // Trash the crown jewel BEFORE? Move-to-trash is blocked, or tamper its storage / simulate recovery restore!
        // Restoring the clean checkpoint SUCCEEDS during ACTIVE Protective Mode, leaves Protective Mode ACTIVE,
        // and creates ZERO new ransomware alerts!
        mvc.perform(post("/api/recovery/checkpoints/" + cleanCpId + "/restore")
                        .header("Authorization", dave.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Restore during incident\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.protectiveModeRemainedActive").value(true))
                .andExpect(jsonPath("$.integrityStatus").value("VERIFIED"));

        assertEquals(alertsBeforeRecovery, alertRepository.count());
        mvc.perform(get("/api/security/status").header("Authorization", dave.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.protection.status").value("ACTIVE"));

        // Verify audit trail captured skipped untrusted checkpoint creation & successful restore
        mvc.perform(get("/api/recovery/history").header("Authorization", dave.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[*].action", hasItems("CHECKPOINT_SKIPPED_UNTRUSTED_STATE", "RESTORE_SUCCEEDED")));
    }

    // ---------------- 6. Legacy Baseline, S3 Presigned Link Safety, Cross-User Isolation ----------------

    @Test
    void legacyBaseline_s3ShareLinkSafety_andCrossUserAuthorizationBoundariesWorkCorrectly() throws Exception {
        UserCtx owner = registerUser("OwnerUser");
        UserCtx intruder = registerUser("IntruderUser");

        byte[] legacyBytes = ("legacy-file-bytes-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String realSha = FileUtils.sha256Hex(legacyBytes);
        long legacyId = uploadFile(owner, "legacy-notes.txt", legacyBytes, null);
        File row = fileRepository.findByIdAndOwnerId(legacyId, owner.id()).orElseThrow();
        row.setChecksum("legacy-placeholder");
        row.setIntegrityStatus(IntegrityStatus.UNVERIFIED);
        fileRepository.saveAndFlush(row);

        // Verify returns LEGACY_CHECKSUM_UNAVAILABLE + baselineRequired=true
        mvc.perform(post("/api/recovery/files/" + legacyId + "/verify").header("Authorization", owner.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verified").value(false))
                .andExpect(jsonPath("$.baselineRequired").value(true))
                .andExpect(jsonPath("$.failureReason").value("LEGACY_CHECKSUM_UNAVAILABLE"))
                .andExpect(jsonPath("$.computedChecksum").value(realSha));

        // Blank confirmation reason rejected
        mvc.perform(post("/api/recovery/files/" + legacyId + "/baseline")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());

        // Valid confirmation establishes baseline
        mvc.perform(post("/api/recovery/files/" + legacyId + "/baseline")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Verified offline archive hash\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verified").value(true))
                .andExpect(jsonPath("$.expectedChecksum").value(realSha))
                .andExpect(jsonPath("$.integrityStatus").value("VERIFIED"));

        // Cross-user isolation on every Recovery API endpoint
        long cpId = checkpointRepository.findByOwnerIdOrderByCreatedAtDescIdDesc(
                owner.id(), org.springframework.data.domain.PageRequest.of(0, 5)).getContent().get(0).getId();

        mvc.perform(get("/api/recovery/checkpoints/" + cpId).header("Authorization", intruder.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/recovery/checkpoints/" + cpId + "/verify").header("Authorization", intruder.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/recovery/checkpoints/" + cpId + "/restore").header("Authorization", intruder.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/recovery/checkpoints/" + cpId).header("Authorization", intruder.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/recovery/files/" + legacyId + "/verify").header("Authorization", intruder.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/recovery/files/" + legacyId + "/baseline")
                        .header("Authorization", intruder.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"spoof\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/recovery/checkpoints").header("Authorization", intruder.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(0)));

        // S3 share link safety: verifies actual bytes via backend streaming (no unverified 302 redirect) & refuses when CORRUPTED
        doReturn(true).when(s3Service).isS3Mode();
        doReturn(java.util.Optional.empty()).when(s3Service).inspectObjectMetadata(anyString());
        doReturn(new ByteArrayInputStream(legacyBytes)).when(s3Service).getObjectStream(anyString());
        MvcResult linkRes = mvc.perform(post("/api/files/" + legacyId + "/share")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\"}"))
                .andExpect(status().isCreated()).andReturn();
        String token = JsonPath.read(linkRes.getResponse().getContentAsString(), "$.shareToken");

        mvc.perform(get("/api/shared/links/" + token))
                .andExpect(status().isOk())
                .andExpect(header().string("X-FileSphere-Integrity-Status", "VERIFIED"))
                .andExpect(content().bytes(legacyBytes));
        doReturn(false).when(s3Service).isS3Mode();

        // Mark corrupted -> share link download is refused (409)
        File corruptedRow = fileRepository.findByIdAndOwnerId(legacyId, owner.id()).orElseThrow();
        corruptedRow.setIntegrityStatus(IntegrityStatus.CORRUPTED);
        fileRepository.saveAndFlush(corruptedRow);
        mvc.perform(get("/api/shared/links/" + token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FILE_INTEGRITY_CORRUPTED"));
    }

    @Test
    void s3FastPathAndShareLink_objectReplacementMidVerificationReturns409BeforeHeadersAndDoesNotLogDownload() throws Exception {
        UserCtx owner = registerUser("PinnedUser");
        byte[] content = ("pinned-s3-integrity-payload-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        long fileId = uploadFile(owner, "pinned.txt", content, null);
        File row = fileRepository.findByIdAndOwnerId(fileId, owner.id()).orElseThrow();
        String b64 = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(content));

        MvcResult linkRes = mvc.perform(post("/api/files/" + fileId + "/share")
                        .header("Authorization", owner.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\"}"))
                .andExpect(status().isCreated()).andReturn();
        String token = JsonPath.read(linkRes.getResponse().getContentAsString(), "$.shareToken");

        long downloadsBefore = activityLogRepository.findByUserIdOrderByCreatedAtDesc(
                        owner.id(), org.springframework.data.domain.PageRequest.of(0, 100))
                .getContent().stream()
                .filter(a -> a.getAction() == ActivityAction.DOWNLOAD)
                .count();

        // 1. S3 FULL_OBJECT fast-path detects 412 / object replacement BEFORE sending download headers or logging DOWNLOAD
        doReturn(true).when(s3Service).isS3Mode();
        doReturn(Optional.of(new S3Service.ObjectInspectionResult(
                row.getS3Key(), content.length, "\"etag-head-1\"", "v-head-1",
                "text/plain", true, baseTime, "AES256", b64, "FULL_OBJECT")))
                .when(s3Service).inspectObjectMetadata(row.getS3Key());
        doThrow(new StoragePreconditionFailedException("HTTP 412 PreconditionFailed"))
                .when(s3Service).openPinnedObjectStream(row.getS3Key(), "v-head-1", "\"etag-head-1\"", null);

        mvc.perform(get("/api/files/" + fileId + "/download").header("Authorization", owner.bearer()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("FILE_INTEGRITY_CORRUPTED"))
                .andExpect(header().doesNotExist("X-FileSphere-Integrity-Status"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));

        long downloadsAfterRace = activityLogRepository.findByUserIdOrderByCreatedAtDesc(
                        owner.id(), org.springframework.data.domain.PageRequest.of(0, 100))
                .getContent().stream()
                .filter(a -> a.getAction() == ActivityAction.DOWNLOAD)
                .count();
        assertEquals(downloadsBefore, downloadsAfterRace);

        // 2. Public share link returns sanitized 409 JSON when object is missing and does NOT log DOWNLOAD or leak internals
        row = fileRepository.findByIdAndOwnerId(fileId, owner.id()).orElseThrow();
        assertEquals(IntegrityStatus.CORRUPTED, row.getIntegrityStatus());
        row.setIntegrityStatus(IntegrityStatus.VERIFIED);
        fileRepository.saveAndFlush(row);
        doThrow(new StorageException("NoSuchKey", new NoSuchFileException(row.getS3Key())))
                .when(s3Service).openPinnedObjectStream(row.getS3Key(), "v-head-1", "\"etag-head-1\"", null);

        MvcResult shareErr = mvc.perform(get("/api/shared/links/" + token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("MISSING_STORAGE_OBJECT"))
                .andExpect(header().doesNotExist("X-FileSphere-Integrity-Status"))
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andReturn();
        assertFalse(shareErr.getResponse().getContentAsString().contains(row.getS3Key()));

        long downloadsAfterMissing = activityLogRepository.findByUserIdOrderByCreatedAtDesc(
                        owner.id(), org.springframework.data.domain.PageRequest.of(0, 100))
                .getContent().stream()
                .filter(a -> a.getAction() == ActivityAction.DOWNLOAD)
                .count();
        assertEquals(downloadsBefore, downloadsAfterMissing);

        // 3. Valid pinned delivery on share link succeeds cleanly and logs 1 DOWNLOAD activity
        row = fileRepository.findByIdAndOwnerId(fileId, owner.id()).orElseThrow();
        assertEquals(IntegrityStatus.CORRUPTED, row.getIntegrityStatus());
        row.setIntegrityStatus(IntegrityStatus.VERIFIED);
        fileRepository.saveAndFlush(row);
        doReturn(new S3Service.PinnedObjectStream(
                new ByteArrayInputStream(content), "\"etag-head-1\"", "v-head-1",
                content.length, b64, "FULL_OBJECT", null))
                .when(s3Service).openPinnedObjectStream(row.getS3Key(), "v-head-1", "\"etag-head-1\"", null);

        mvc.perform(get("/api/shared/links/" + token))
                .andExpect(status().isOk())
                .andExpect(header().string("X-FileSphere-Integrity-Status", "VERIFIED"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(content().bytes(content));

        long downloadsAfterOk = activityLogRepository.findByUserIdOrderByCreatedAtDesc(
                        owner.id(), org.springframework.data.domain.PageRequest.of(0, 100))
                .getContent().stream()
                .filter(a -> a.getAction() == ActivityAction.DOWNLOAD)
                .count();
        assertEquals(downloadsBefore + 1, downloadsAfterOk);
    }
}
