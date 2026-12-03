package com.filesphere.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.filesphere.entity.AlertSeverity;
import com.filesphere.entity.AlertStatus;
import com.filesphere.entity.SecurityAlert;
import com.filesphere.entity.SecurityEventCategory;
import com.filesphere.repository.SecurityAlertRepository;
import com.filesphere.repository.SecurityBehaviorEventRepository;
import com.filesphere.service.FileService;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Comprehensive integration tests covering all Phase 6 mandatory acceptance criteria,
 * including deterministic Clock rolling-window evaluation, false-positive control,
 * rolled-back transactions, shared-file editor attribution, concurrency safety,
 * security alert API authorization, and frontend asset integration.
 */
@SpringBootTest(properties = {
        "aws.s3.multipart-recovery-initial-delay-ms=600000",
        "app.security.protection.enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(RansomwareDetectionIntegrationTest.MutableClockConfig.class)
class RansomwareDetectionIntegrationTest {

    @TestConfiguration
    static class MutableClockConfig {
        @Bean
        @Primary
        public MutableTestClock mutableTestClock() {
            return new MutableTestClock();
        }
    }

    static class MutableTestClock extends Clock {
        private final AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-11-30T10:00:00Z"));

        void reset(Instant instant) {
            current.set(instant);
        }

        void advance(Duration duration) {
            current.updateAndGet(t -> t.plus(duration));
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
    @Autowired private FileService fileService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private SecurityBehaviorEventRepository eventRepository;
    @Autowired private SecurityAlertRepository alertRepository;
    @Autowired private RansomwareDetectionService detectionService;

    @MockBean private S3Service s3Service;

    private Instant baseTime = Instant.parse("2026-11-30T10:00:00Z");

    @BeforeEach
    void setUp() {
        baseTime = baseTime.plus(Duration.ofHours(1));
        testClock.reset(baseTime);
        when(s3Service.uploadObject(anyString(), any(byte[].class), any())).thenReturn("v1");
        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenAnswer(inv -> "up-" + UUID.randomUUID());
        when(s3Service.getStorageProvider()).thenReturn("local");
        when(s3Service.getUploadMode()).thenReturn("SERVER_CHUNKED");
    }

    private record UserCtx(String email, String token, long id) {
        String bearer() {
            return "Bearer " + token;
        }
    }

    private UserCtx registerUser(String name) throws Exception {
        String email = "sec-" + UUID.randomUUID() + "@test.com";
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

    private long uploadTextFile(UserCtx user, String filename, String content) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", filename, "text/plain", content.getBytes(StandardCharsets.UTF_8));
        MvcResult result = mvc.perform(multipart("/api/files/upload").file(file)
                        .header("Authorization", user.bearer()))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.id")).longValue();
    }

    private void trashFile(UserCtx user, long fileId) throws Exception {
        mvc.perform(delete("/api/files/" + fileId)
                        .header("Authorization", user.bearer()))
                .andExpect(status().isOk());
    }

    private void uploadVersion(UserCtx user, long fileId, String filename, String content) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", filename, "text/plain", content.getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/files/" + fileId + "/versions").file(file)
                        .header("Authorization", user.bearer()))
                .andExpect(status().isCreated());
    }

    private long completeMultipartFile(UserCtx user, String filename, long sizeBytes) throws Exception {
        String sha = FileUtils.sha256Hex(("mp-" + filename + "-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
        MvcResult initRes = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", user.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", filename,
                                "contentType", "video/mp4",
                                "size", sizeBytes))))
                .andExpect(status().isCreated())
                .andReturn();

        String sessionId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.sessionId");
        String objectKey = JsonPath.read(initRes.getResponse().getContentAsString(), "$.objectKey");
        String uploadId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.uploadId");
        long partSizeBytes = ((Number) JsonPath.read(initRes.getResponse().getContentAsString(), "$.partSizeBytes")).longValue();
        int totalParts = ((Number) JsonPath.read(initRes.getResponse().getContentAsString(), "$.totalParts")).intValue();

        List<S3Service.UploadedPartInfo> uploadedParts = new ArrayList<>(totalParts);
        long remaining = sizeBytes;
        for (int p = 1; p <= totalParts; p++) {
            long thisSize = Math.min(partSizeBytes, remaining);
            uploadedParts.add(new S3Service.UploadedPartInfo(p, "\"e" + p + "\"", thisSize));
            remaining -= thisSize;
        }

        when(s3Service.listUploadedParts(objectKey, uploadId)).thenReturn(uploadedParts);
        when(s3Service.completeMultipartUpload(eq(objectKey), eq(uploadId), eq(sizeBytes), anyList(), any()))
                .thenReturn(new S3Service.CompletedMultipartResult("ver-1", "\"etag-1\"", sizeBytes, sha));

        MvcResult compRes = mvc.perform(post("/api/files/multipart/" + sessionId + "/complete")
                        .header("Authorization", user.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(compRes.getResponse().getContentAsString(), "$.id")).longValue();
    }

    // ---------------- Criteria 1, 2, 3, 11, 12 ----------------

    @Test
    void singleAndSevenDeletionsCreateNoAlert_whileEighthTriggersHighAlertAndDeduplicatesBurst() throws Exception {
        UserCtx alice = registerUser("Alice");
        List<Long> fileIds = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            fileIds.add(uploadTextFile(alice, "doc" + i + ".txt", "payload-" + i + "-" + UUID.randomUUID()));
        }

        // Deletion #1 -> no alert
        trashFile(alice, fileIds.get(0));
        mvc.perform(get("/api/security/status").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(0))
                .andExpect(jsonPath("$.riskLevel").value("LOW"))
                .andExpect(jsonPath("$.activeAlertsCount").value(0))
                .andExpect(jsonPath("$.windowMetrics.deletedFilesCount").value(1));

        // Deletions #2..#7 -> still no alert
        for (int i = 1; i < 7; i++) {
            trashFile(alice, fileIds.get(i));
        }
        mvc.perform(get("/api/security/alerts").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));

        // Deletion #8 -> triggers MASS_DELETION (55 pts, HIGH)
        trashFile(alice, fileIds.get(7));
        mvc.perform(get("/api/security/status").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(55))
                .andExpect(jsonPath("$.riskLevel").value("HIGH"))
                .andExpect(jsonPath("$.activeAlertsCount").value(1))
                .andExpect(jsonPath("$.openAlertsCount").value(1));

        // Deletions #9 & #10 -> update existing alert cleanly (zero duplicate alerts)
        trashFile(alice, fileIds.get(8));
        trashFile(alice, fileIds.get(9));

        mvc.perform(get("/api/security/alerts").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].severity").value("HIGH"))
                .andExpect(jsonPath("$.content[0].riskScore").value(55))
                .andExpect(jsonPath("$.content[0].status").value("OPEN"))
                .andExpect(jsonPath("$.content[0].suspiciousOperationCount").value(10))
                .andExpect(jsonPath("$.content[0].deletedFilesCount").value(10))
                .andExpect(jsonPath("$.content[0].occurrenceCount").value(3))
                .andExpect(jsonPath("$.content[0].detectionCategories", hasItem("MASS_DELETION")));
    }

    // ---------------- Criteria 4, 14 (Shared-file Editor) ----------------

    @Test
    void rapidModificationTriggersAtTenDistinctFiles_andSharedEditorActivityAttributesToEditor() throws Exception {
        UserCtx owner = registerUser("OwnerAlice");
        UserCtx editor = registerUser("EditorBob");

        List<Long> sharedFiles = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            long fid = uploadTextFile(owner, "shared-" + i + ".txt", "v1-" + i + "-" + UUID.randomUUID());
            sharedFiles.add(fid);
            mvc.perform(post("/api/files/" + fid + "/share")
                            .header("Authorization", owner.bearer())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "shareType", "USER",
                                    "targetEmail", editor.email(),
                                    "permission", "EDITOR"))))
                    .andExpect(status().isCreated());
        }

        // Bob modifies 9 distinct files -> no alert yet
        for (int i = 0; i < 9; i++) {
            uploadVersion(editor, sharedFiles.get(i), "shared-" + (i + 1) + ".txt", "v2-" + i + "-" + UUID.randomUUID());
        }
        mvc.perform(get("/api/security/status").header("Authorization", editor.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activeAlertsCount").value(0))
                .andExpect(jsonPath("$.windowMetrics.modifiedFilesCount").value(9));

        // 10th distinct file modified via multipart new-version endpoint as Bob -> triggers alert for Bob!
        String mpSha = FileUtils.sha256Hex(("mp-v2-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
        MvcResult initRes = mvc.perform(post("/api/files/" + sharedFiles.get(9) + "/versions/multipart/init")
                        .header("Authorization", editor.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "shared-10.txt",
                                "contentType", "text/plain",
                                "size", 1024))))
                .andExpect(status().isCreated())
                .andReturn();
        String mpSid = JsonPath.read(initRes.getResponse().getContentAsString(), "$.sessionId");
        String mpKey = JsonPath.read(initRes.getResponse().getContentAsString(), "$.objectKey");
        String mpUid = JsonPath.read(initRes.getResponse().getContentAsString(), "$.uploadId");
        when(s3Service.listUploadedParts(mpKey, mpUid)).thenReturn(List.of(new S3Service.UploadedPartInfo(1, "\"mv1\"", 1024L)));
        when(s3Service.completeMultipartUpload(eq(mpKey), eq(mpUid), eq(1024L), anyList(), any()))
                .thenReturn(new S3Service.CompletedMultipartResult("ver-mp", "\"etag-mp\"", 1024L, mpSha));

        mvc.perform(post("/api/files/multipart/" + mpSid + "/complete")
                        .header("Authorization", editor.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated());

        // Editor Bob has MEDIUM alert (45 pts, RAPID_MODIFICATION)
        mvc.perform(get("/api/security/status").header("Authorization", editor.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(45))
                .andExpect(jsonPath("$.riskLevel").value("MEDIUM"))
                .andExpect(jsonPath("$.activeAlertsCount").value(1));

        // Owner Alice was NOT modifying files -> stays LOW (0) with 0 alerts!
        mvc.perform(get("/api/security/status").header("Authorization", owner.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(0))
                .andExpect(jsonPath("$.riskLevel").value("LOW"))
                .andExpect(jsonPath("$.activeAlertsCount").value(0))
                .andExpect(jsonPath("$.windowMetrics.modifiedFilesCount").value(0));
    }

    // ---------------- Criteria 5, 6, 7, 8 ----------------

    @Test
    void uploadBurstThresholds_preventFalsePositivesOnSingle3GbAndSmallBatchesAndTriggerOnConfiguredBurst() throws Exception {
        UserCtx singleLargeUser = registerUser("MovieUploader");
        completeMultipartFile(singleLargeUser, "Ramayana-3GB.mkv", 3L * 1024 * 1024 * 1024);

        mvc.perform(get("/api/security/status").header("Authorization", singleLargeUser.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(0))
                .andExpect(jsonPath("$.activeAlertsCount").value(0))
                .andExpect(jsonPath("$.windowMetrics.uploadedFilesCount").value(1));

        // Normal small batch of 6 files
        UserCtx normalUser = registerUser("NormalBatch");
        for (int i = 1; i <= 6; i++) {
            uploadTextFile(normalUser, "note" + i + ".txt", "normal-batch-" + i + "-" + UUID.randomUUID());
        }
        mvc.perform(get("/api/security/status").header("Authorization", normalUser.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(0))
                .andExpect(jsonPath("$.activeAlertsCount").value(0));

        // 20 uploads with total size below 512 MiB -> NO alert
        UserCtx belowSizeUser = registerUser("TwentySmall");
        for (int i = 1; i <= 20; i++) {
            completeMultipartFile(belowSizeUser, "small-" + i + ".txt", 1024L * 1024L); // 20 MiB total
        }
        mvc.perform(get("/api/security/status").header("Authorization", belowSizeUser.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(0))
                .andExpect(jsonPath("$.activeAlertsCount").value(0))
                .andExpect(jsonPath("$.windowMetrics.uploadedFilesCount").value(20));

        // High-volume upload burst (35 uploads) triggers UNUSUAL_UPLOAD_BURST (25 pts, MEDIUM)
        UserCtx burstUser = registerUser("HighVolume");
        for (int i = 1; i <= 35; i++) {
            uploadTextFile(burstUser, "burst-" + i + ".txt", "burst-data-" + i + "-" + UUID.randomUUID());
        }
        mvc.perform(get("/api/security/status").header("Authorization", burstUser.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(25))
                .andExpect(jsonPath("$.riskLevel").value("MEDIUM"))
                .andExpect(jsonPath("$.activeAlertsCount").value(1))
                .andExpect(jsonPath("$.activeCategories", hasItem("UNUSUAL_UPLOAD_BURST")));
    }

    // ---------------- Criteria 9, 10 ----------------

    @Test
    void combinedSignals_computeCorrectScoreAndClampAt100() throws Exception {
        UserCtx u1 = registerUser("Combo90");
        long fid = uploadTextFile(u1, "seed.txt", "seed-" + UUID.randomUUID());
        // 10 distinct modified files -> 45 pts
        for (int i = 0; i < 9; i++) {
            long id = uploadTextFile(u1, "m-" + i + ".txt", "init-" + i + "-" + UUID.randomUUID());
            uploadVersion(u1, id, "m-" + i + ".txt", "ver-" + i + "-" + UUID.randomUUID());
        }
        uploadVersion(u1, fid, "seed.txt", "seed-v2-" + UUID.randomUUID());

        // + 20 uploads totaling >= 512 MiB (using 30 MiB each -> 600 MiB) -> +25 + 20 bonus = 90!
        long mb30 = 30L * 1024 * 1024;
        for (int i = 1; i <= 20; i++) {
            completeMultipartFile(u1, "combo-" + i + ".mp4", mb30);
        }

        mvc.perform(get("/api/security/status").header("Authorization", u1.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(90))
                .andExpect(jsonPath("$.riskLevel").value("CRITICAL"))
                .andExpect(jsonPath("$.activeCategories", hasItems(
                        "RAPID_MODIFICATION", "UNUSUAL_UPLOAD_BURST", "COMBINED_SUSPICIOUS_BEHAVIOUR")));

        // Also trigger MASS_DELETION (+55) -> raw 145 clamped cleanly to 100!
        List<Long> delIds = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            delIds.add(uploadTextFile(u1, "d-" + i + ".txt", "dcontent-" + i + "-" + UUID.randomUUID()));
        }
        for (long dId : delIds) {
            trashFile(u1, dId);
        }

        mvc.perform(get("/api/security/status").header("Authorization", u1.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(100))
                .andExpect(jsonPath("$.riskLevel").value("CRITICAL"))
                .andExpect(jsonPath("$.activeAlertsCount").value(1));
    }

    // ---------------- Criteria 13, Pagination, Lifecycle, Ownership ----------------

    @Test
    void alertLifecycleOwnershipPaginationAndValidation_enforcedStrictly() throws Exception {
        UserCtx alice = registerUser("AliceSec");
        UserCtx bob = registerUser("BobSec");

        // Trigger Alert #1 for Alice
        for (int i = 1; i <= 8; i++) {
            long id = uploadTextFile(alice, "a1-" + i + ".txt", "a1-" + i + "-" + UUID.randomUUID());
            trashFile(alice, id);
        }

        MvcResult listRes = mvc.perform(get("/api/security/alerts")
                        .param("page", "0").param("size", "10")
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andReturn();
        long alert1Id = ((Number) JsonPath.read(listRes.getResponse().getContentAsString(), "$.content[0].id")).longValue();

        // Bob cannot inspect, acknowledge, or resolve Alice's alert -> 404
        mvc.perform(get("/api/security/alerts/" + alert1Id).header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/security/alerts/" + alert1Id + "/acknowledge").header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/security/alerts/" + alert1Id + "/resolve").header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());

        // Bob's status and alerts are completely isolated
        mvc.perform(get("/api/security/status").header("Authorization", bob.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activeAlertsCount").value(0));

        // Alice inspects & acknowledges Alert #1
        mvc.perform(get("/api/security/alerts/" + alert1Id).header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"));

        mvc.perform(post("/api/security/alerts/" + alert1Id + "/acknowledge").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACKNOWLEDGED"))
                .andExpect(jsonPath("$.acknowledgedAt").isNotEmpty());

        // Resolve Alert #1 -> risk resets cleanly & single further delete does NOT re-trigger!
        mvc.perform(post("/api/security/alerts/" + alert1Id + "/resolve").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.resolvedAt").isNotEmpty());

        // Cannot acknowledge a RESOLVED alert -> 400
        mvc.perform(post("/api/security/alerts/" + alert1Id + "/acknowledge").header("Authorization", alice.bearer()))
                .andExpect(status().isBadRequest());

        // Single delete right after resolve creates no new alert
        long benignId = uploadTextFile(alice, "post-resolve.txt", "benign-" + UUID.randomUUID());
        trashFile(alice, benignId);
        mvc.perform(get("/api/security/status").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(0))
                .andExpect(jsonPath("$.activeAlertsCount").value(0));

        // Trigger Alert #2 & Alert #3 cleanly across dedup windows to verify pagination
        for (int i = 1; i <= 8; i++) {
            long id = uploadTextFile(alice, "a2-" + i + ".txt", "a2-" + i + "-" + UUID.randomUUID());
            trashFile(alice, id);
        }
        testClock.advance(Duration.ofMinutes(7));
        for (int i = 1; i <= 8; i++) {
            long id = uploadTextFile(alice, "a3-" + i + ".txt", "a3-" + i + "-" + UUID.randomUUID());
            trashFile(alice, id);
        }

        mvc.perform(get("/api/security/alerts")
                        .param("page", "0").param("size", "2")
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(2)))
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.hasNext").value(true));

        mvc.perform(get("/api/security/alerts")
                        .param("page", "0").param("size", "10").param("status", "RESOLVED")
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));

        // Validation checks -> 400
        mvc.perform(get("/api/security/alerts").param("page", "-1").header("Authorization", alice.bearer()))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/security/alerts").param("size", "101").header("Authorization", alice.bearer()))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/security/alerts").param("status", "BOGUS").header("Authorization", alice.bearer()))
                .andExpect(status().isBadRequest());
    }

    // ---------------- Criteria 15 & 16 (Rollback, Failed ops, Downloads, Restore) ----------------

    @Test
    void rolledBackFailedDownloadsAndTrashRestore_neverTriggerDetectionEventsOrAlerts() throws Exception {
        UserCtx alice = registerUser("RollbackAlice");
        long eventsBefore = eventRepository.count();

        // 1. Rolled-back transaction calling FileService.uploadFile & trashFile
        String stayContent = "stay-" + UUID.randomUUID();
        long committedFile = uploadTextFile(alice, "stay.txt", stayContent);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            fileService.trashFile(committedFile, alice.id());
            status.setRollbackOnly();
        });
        assertEquals(eventsBefore + 1, eventRepository.count()); // Only the committed upload above, NOT the rolled-back trash!

        // 2. Failed upload (disallowed .exe) & failed deletion (non-existent file)
        MockMultipartFile exe = new MockMultipartFile("file", "bad.exe", "application/octet-stream", "x".getBytes());
        mvc.perform(multipart("/api/files/upload").file(exe).header("Authorization", alice.bearer()))
                .andExpect(status().isBadRequest());
        mvc.perform(delete("/api/files/9999999").header("Authorization", alice.bearer()))
                .andExpect(status().isNotFound());
        assertEquals(eventsBefore + 1, eventRepository.count());

        // 3. Downloads (15 times) + Trash/Restore cycles -> zero alerts!
        for (int i = 0; i < 15; i++) {
            when(s3Service.getObjectStream(anyString())).thenAnswer(inv -> new java.io.ByteArrayInputStream(stayContent.getBytes()));
            mvc.perform(get("/api/files/" + committedFile + "/download").header("Authorization", alice.bearer()))
                    .andExpect(status().isOk());
        }
        trashFile(alice, committedFile);
        mvc.perform(post("/api/files/" + committedFile + "/restore").header("Authorization", alice.bearer()))
                .andExpect(status().isOk());

        mvc.perform(get("/api/security/status").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(0))
                .andExpect(jsonPath("$.activeAlertsCount").value(0));
    }

    // ---------------- Criteria 17 (Concurrency Safety) + Rolling Window Boundary ----------------

    @Test
    void concurrentDeletions_neverCorruptOrDuplicateAlerts_andRollingWindowExpiresCleanly() throws Exception {
        UserCtx actor = registerUser("ConcurrentUser");
        List<Long> ids = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            ids.add(uploadTextFile(actor, "conc-" + i + ".txt", "conc-" + i + "-" + UUID.randomUUID()));
        }

        ExecutorService pool = Executors.newFixedThreadPool(ids.size());
        CountDownLatch ready = new CountDownLatch(ids.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>();

        for (long fid : ids) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                trashFile(actor, fid);
                return null;
            }));
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        for (Future<Void> f : futures) {
            f.get(20, TimeUnit.SECONDS);
        }
        pool.shutdown();

        List<SecurityAlert> alerts = alertRepository.findByUserIdOrderByLastDetectedAtDescIdDesc(
                actor.id(), org.springframework.data.domain.PageRequest.of(0, 10)).getContent();
        assertEquals(1, alerts.size());
        SecurityAlert alert = alerts.get(0);
        assertEquals(AlertStatus.OPEN, alert.getStatus());
        assertEquals(AlertSeverity.HIGH, alert.getSeverity());
        assertEquals(55, alert.getRiskScore());
        assertEquals(12, alert.getDeletedFilesCount());

        // Rolling window expires after > 300s (windowRiskScore returns to 0 while OPEN alert stays visible)
        testClock.advance(Duration.ofSeconds(305));
        mvc.perform(get("/api/security/status").header("Authorization", actor.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.windowRiskScore").value(0))
                .andExpect(jsonPath("$.activeAlertsCount").value(1));
    }

    // ---------------- Frontend Integration Verification ----------------

    @Test
    void frontendSecurityAssets_areServedAndWiredProperly() throws Exception {
        mvc.perform(get("/security.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("js/security-monitor.js")))
                .andExpect(content().string(containsString("renderSidebar('security')")));

        mvc.perform(get("/dashboard.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("security-monitoring-section")))
                .andExpect(content().string(containsString("js/security-monitor.js")));

        mvc.perform(get("/js/security-monitor.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/api/security/status")))
                .andExpect(content().string(containsString("/api/security/alerts")));

        mvc.perform(get("/js/nav.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("security.html")));
    }
}
