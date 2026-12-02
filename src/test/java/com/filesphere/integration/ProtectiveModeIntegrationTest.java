package com.filesphere.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.filesphere.entity.AccountProtectionState;
import com.filesphere.entity.ProtectionAuditEventType;
import com.filesphere.entity.ProtectionStatus;
import com.filesphere.entity.Role;
import com.filesphere.entity.User;
import com.filesphere.repository.AccountProtectionStateRepository;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FolderRepository;
import com.filesphere.repository.ProtectionAuditLogRepository;
import com.filesphere.repository.UserRepository;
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
import org.springframework.data.domain.PageRequest;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Comprehensive integration test suite verifying Phase 7 Automatic Protective Mode:
 * threshold activation, service-layer blocking (HTTP 423 PROTECTIVE_MODE_ACTIVE),
 * recovery & safe operation preservation, cross-user & shared-file isolation,
 * alert-reviewed release workflow, post-release reactivation watermark rules,
 * concurrency safety, and frontend asset integration.
 */
@SpringBootTest(properties = "aws.s3.multipart-recovery-initial-delay-ms=600000")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(ProtectiveModeIntegrationTest.MutableClockConfig.class)
class ProtectiveModeIntegrationTest {

    @TestConfiguration
    static class MutableClockConfig {
        @Bean
        @Primary
        public MutableTestClock mutableTestClock() {
            return new MutableTestClock();
        }
    }

    static class MutableTestClock extends Clock {
        private final AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-11-30T12:00:00Z"));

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
    @Autowired private UserRepository userRepository;
    @Autowired private FileRepository fileRepository;
    @Autowired private FolderRepository folderRepository;
    @Autowired private AccountProtectionStateRepository protectionStateRepository;
    @Autowired private ProtectionAuditLogRepository protectionAuditLogRepository;

    @MockBean private S3Service s3Service;

    private final java.util.Map<String, byte[]> storedObjects = new java.util.concurrent.ConcurrentHashMap<>();
    private Instant baseTime = Instant.parse("2026-11-30T12:00:00Z");

    @BeforeEach
    void setUp() {
        baseTime = baseTime.plus(Duration.ofHours(2));
        testClock.reset(baseTime);
        reset(s3Service);
        storedObjects.clear();
        when(s3Service.uploadObject(anyString(), any(byte[].class), any())).thenAnswer(inv -> {
            storedObjects.put(inv.getArgument(0), ((byte[]) inv.getArgument(1)).clone());
            return "v-mock";
        });
        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenAnswer(inv -> "up-" + UUID.randomUUID());
        when(s3Service.getObjectStream(anyString())).thenAnswer(inv -> {
            byte[] data = storedObjects.get(inv.getArgument(0));
            return new ByteArrayInputStream(data != null ? data : "safe-content".getBytes(StandardCharsets.UTF_8));
        });
        when(s3Service.getStorageProvider()).thenReturn("local");
        when(s3Service.getUploadMode()).thenReturn("SERVER_CHUNKED");
    }

    private record UserCtx(String email, String token, long id) {
        String bearer() {
            return "Bearer " + token;
        }
    }

    private UserCtx registerUser(String name) throws Exception {
        String email = "prot-" + UUID.randomUUID() + "@test.com";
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

    private UserCtx registerAdmin(String name) throws Exception {
        UserCtx base = registerUser(name);
        User entity = userRepository.findById(base.id()).orElseThrow();
        entity.setRole(Role.ADMIN);
        userRepository.saveAndFlush(entity);

        String loginBody = objectMapper.writeValueAsString(
                Map.of("email", base.email(), "password", "Password123"));
        MvcResult res = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(loginBody))
                .andExpect(status().isOk())
                .andReturn();
        return new UserCtx(base.email(), JsonPath.read(res.getResponse().getContentAsString(), "$.token"), base.id());
    }

    private long uploadTextFile(UserCtx user, String filename, String content) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", filename, "text/plain", content.getBytes(StandardCharsets.UTF_8));
        MvcResult result = mvc.perform(multipart("/api/files/upload").file(file)
                        .header("Authorization", user.bearer()))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.id")).longValue();
    }

    private long createFolder(UserCtx user, String name) throws Exception {
        MvcResult result = mvc.perform(post("/api/folders")
                        .header("Authorization", user.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", name))))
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

        List<S3Service.UploadedPartInfo> parts = new ArrayList<>(totalParts);
        long rem = sizeBytes;
        for (int p = 1; p <= totalParts; p++) {
            long sz = Math.min(partSizeBytes, rem);
            parts.add(new S3Service.UploadedPartInfo(p, "\"e" + p + "\"", sz));
            rem -= sz;
        }
        when(s3Service.listUploadedParts(objectKey, uploadId)).thenReturn(parts);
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

    @Test
    void scoreBelowThreshold_doesNotActivateProtection_whileCombinedThresholdDoes() throws Exception {
        UserCtx modUser = registerUser("MedMod");
        mvc.perform(get("/api/security/protection/status").header("Authorization", modUser.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INACTIVE"))
                .andExpect(jsonPath("$.active").value(false));

        // 10 file versions -> 45 pts MEDIUM (< 50 activationRiskThreshold) -> Alert created, protection remains INACTIVE
        List<Long> fids = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            long id = uploadTextFile(modUser, "mod-" + i + ".txt", "v1-" + i + "-" + UUID.randomUUID());
            fids.add(id);
            uploadVersion(modUser, id, "mod-" + i + ".txt", "v2-" + i + "-" + UUID.randomUUID());
        }

        mvc.perform(get("/api/security/status").header("Authorization", modUser.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskScore").value(45))
                .andExpect(jsonPath("$.riskLevel").value("MEDIUM"))
                .andExpect(jsonPath("$.protection.status").value("INACTIVE"))
                .andExpect(jsonPath("$.protection.active").value(false));

        // Destructive delete is still allowed while score = 45 < 50
        trashFile(modUser, fids.get(0));

        // Add upload burst (+25 + 20 bonus -> 90 >= 50) -> Protective Mode activates automatically!
        long mb30 = 30L * 1024 * 1024;
        for (int i = 1; i <= 20; i++) {
            completeMultipartFile(modUser, "burst-" + i + ".mp4", mb30);
        }

        mvc.perform(get("/api/security/protection/status").header("Authorization", modUser.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.riskScoreAtActivation").value(90));

        // Destructive operations are now blocked with 423 LOCKED
        mvc.perform(delete("/api/files/" + fids.get(1)).header("Authorization", modUser.bearer()))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"))
                .andExpect(jsonPath("$.restrictedOperation").value("MOVE_TO_TRASH"));
    }

    @Test
    void massDeletionActivatesProtection_enforcesAllDestructiveGuards_andPreservesSafeRecoveryOps() throws Exception {
        UserCtx alice = registerUser("AliceFull");
        long keepFolderId = createFolder(alice, "EmptyFolderToProtect");

        // Upload versioned file first so we also test version history restore while protected
        long versionedId = uploadTextFile(alice, "report.txt", "clean-v1-" + UUID.randomUUID());
        uploadVersion(alice, versionedId, "report.txt", "modified-v2-" + UUID.randomUUID());

        // Start a multipart new-version upload session BEFORE protection activates
        MockMultipartFile dummyPreInit = new MockMultipartFile("file", "report.txt", "text/plain", "dummy".getBytes());
        assertNotNull(dummyPreInit);
        String mpSha = FileUtils.sha256Hex(("in-flight-mp-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
        MvcResult preInitRes = mvc.perform(post("/api/files/" + versionedId + "/versions/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "report.txt",
                                "contentType", "text/plain",
                                "size", 2048))))
                .andExpect(status().isCreated())
                .andReturn();
        String inFlightSessionId = JsonPath.read(preInitRes.getResponse().getContentAsString(), "$.sessionId");
        String inFlightKey = JsonPath.read(preInitRes.getResponse().getContentAsString(), "$.objectKey");
        String inFlightUploadId = JsonPath.read(preInitRes.getResponse().getContentAsString(), "$.uploadId");
        when(s3Service.listUploadedParts(inFlightKey, inFlightUploadId))
                .thenReturn(List.of(new S3Service.UploadedPartInfo(1, "\"e-inflight\"", 2048L)));
        when(s3Service.completeMultipartUpload(eq(inFlightKey), eq(inFlightUploadId), eq(2048L), anyList(), any()))
                .thenReturn(new S3Service.CompletedMultipartResult("ver-inflight", "\"etag-inflight\"", 2048L, mpSha));

        // Upload 9 more files (1..8 to trigger mass deletion, #9 survives active)
        List<Long> targetIds = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            targetIds.add(uploadTextFile(alice, "batch-" + i + ".txt", "b-" + i + "-" + UUID.randomUUID()));
        }
        long survivingFileId = targetIds.get(8);

        // Deletions 1..7 keep protection INACTIVE; 8th succeeds (200) and activates ACTIVE
        for (int i = 0; i < 7; i++) {
            trashFile(alice, targetIds.get(i));
        }
        mvc.perform(get("/api/security/protection/status").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INACTIVE"));

        trashFile(alice, targetIds.get(7));

        MvcResult activeStatusRes = mvc.perform(get("/api/security/protection/status").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.riskScoreAtActivation").value(55))
                .andExpect(jsonPath("$.triggeringAlertId").isNumber())
                .andExpect(jsonPath("$.triggeringAlertStatus").value("OPEN"))
                .andExpect(jsonPath("$.alertReviewedForRelease").value(false))
                .andExpect(jsonPath("$.canRelease").value(false))
                .andReturn();
        long triggerAlertId = ((Number) JsonPath.read(activeStatusRes.getResponse().getContentAsString(), "$.triggeringAlertId")).longValue();

        // Reset invocation counts on s3Service so we prove blocked ops do NOT call S3 upload/delete/initiate
        clearInvocations(s3Service);

        // 1. 9th Move to Trash -> 423 LOCKED, file stays undeleted
        mvc.perform(delete("/api/files/" + survivingFileId).header("Authorization", alice.bearer()))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.status").value(423))
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"))
                .andExpect(jsonPath("$.restrictedOperation").value("MOVE_TO_TRASH"))
                .andExpect(jsonPath("$.triggeringAlertId").value(triggerAlertId))
                .andExpect(jsonPath("$.riskScoreAtActivation").value(55));
        assertFalse(fileRepository.findById(survivingFileId).orElseThrow().isDeleted());

        // 2. Permanent Delete -> 423 LOCKED, trashed file & S3 remain intact
        mvc.perform(delete("/api/files/" + targetIds.get(0) + "/permanent").header("Authorization", alice.bearer()))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"))
                .andExpect(jsonPath("$.restrictedOperation").value("PERMANENT_DELETE"));
        assertTrue(fileRepository.findById(targetIds.get(0)).isPresent());
        verify(s3Service, never()).deleteObject(anyString());

        // 3. Delete Folder -> 423 LOCKED, folder remains intact
        mvc.perform(delete("/api/folders/" + keepFolderId).header("Authorization", alice.bearer()))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"))
                .andExpect(jsonPath("$.restrictedOperation").value("DELETE_FOLDER"));
        assertFalse(folderRepository.findById(keepFolderId).orElseThrow().isDeleted());

        // 4. Upload New Version -> 423 LOCKED, no S3 object written, version remains v2
        MockMultipartFile blockedVersion = new MockMultipartFile(
                "file", "report.txt", "text/plain", ("blocked-v3-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/files/" + versionedId + "/versions").file(blockedVersion)
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"))
                .andExpect(jsonPath("$.restrictedOperation").value("UPLOAD_NEW_VERSION"));
        assertEquals(2, fileRepository.findById(versionedId).orElseThrow().getCurrentVersion());
        verify(s3Service, never()).uploadObject(anyString(), any(byte[].class), any());

        // 5. Multipart new-version init -> 423 LOCKED, S3 initiate NOT called
        mvc.perform(post("/api/files/" + versionedId + "/versions/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "report.txt",
                                "contentType", "text/plain",
                                "size", 2048))))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"))
                .andExpect(jsonPath("$.restrictedOperation").value("UPLOAD_NEW_VERSION"));
        verify(s3Service, never()).initiateMultipartUpload(anyString(), anyString());

        // 6. Pre-initiated in-flight multipart new-version completion -> 423 LOCKED, file stays at v2
        mvc.perform(post("/api/files/multipart/" + inFlightSessionId + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"))
                .andExpect(jsonPath("$.restrictedOperation").value("UPLOAD_NEW_VERSION"));
        mvc.perform(post("/api/files/multipart/" + inFlightSessionId + "/finalize")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"));
        assertEquals(2, fileRepository.findById(versionedId).orElseThrow().getCurrentVersion());
        verify(s3Service, never()).completeMultipartUpload(eq(inFlightKey), eq(inFlightUploadId), anyLong(), anyList(), any());

        // 7. Recovery & safe operations remain 100% functional while ACTIVE
        mvc.perform(get("/api/files").header("Authorization", alice.bearer())).andExpect(status().isOk());
        mvc.perform(get("/api/files/" + survivingFileId + "/download").header("Authorization", alice.bearer())).andExpect(status().isOk());
        mvc.perform(get("/api/files/trash").header("Authorization", alice.bearer())).andExpect(status().isOk());
        mvc.perform(get("/api/shared").header("Authorization", alice.bearer())).andExpect(status().isOk());
        mvc.perform(get("/api/security/alerts").header("Authorization", alice.bearer())).andExpect(status().isOk());

        // Trash restore succeeds cleanly
        mvc.perform(post("/api/files/" + targetIds.get(0) + "/restore").header("Authorization", alice.bearer()))
                .andExpect(status().isOk());
        assertFalse(fileRepository.findById(targetIds.get(0)).orElseThrow().isDeleted());

        // Version history restore succeeds cleanly
        MvcResult verListRes = mvc.perform(get("/api/files/" + versionedId + "/versions")
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andReturn();
        List<Map<String, Object>> verList = JsonPath.read(verListRes.getResponse().getContentAsString(), "$");
        long v1Id = verList.stream()
                .filter(m -> ((Number) m.get("versionNumber")).intValue() == 1)
                .map(m -> ((Number) m.get("id")).longValue())
                .findFirst().orElseThrow();
        mvc.perform(post("/api/files/" + versionedId + "/versions/" + v1Id + "/restore")
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(3));

        // Uploading a new unrelated file succeeds (restrictNewFileUpload=false default)
        long newFileId = uploadTextFile(alice, "brand-new.txt", "safe-new-upload-" + UUID.randomUUID());
        assertTrue(newFileId > 0);

        // Verify blocked attempts counter + audit log recorded accurately
        mvc.perform(get("/api/security/protection/status").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.blockedOperationsCount").value(7));
        mvc.perform(get("/api/security/protection/history")
                        .param("page", "0").param("size", "20")
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(8)) // 1 ACTIVATED + 7 BLOCKED
                .andExpect(jsonPath("$.content[?(@.eventType == 'PROTECTION_ACTIVATED')]").isNotEmpty())
                .andExpect(jsonPath("$.content[?(@.eventType == 'PROTECTION_OPERATION_BLOCKED')]").isNotEmpty());
    }

    @Test
    void releaseLifecycle_postReleaseReactivation_sharedIsolation_andAdminCrossAccountRelease() throws Exception {
        UserCtx alice = registerUser("AliceRel");
        UserCtx bob = registerUser("BobPeer");
        UserCtx admin = registerAdmin("AdminUser");

        // Trigger protection on Alice (8 deletions)
        List<Long> aFiles = new ArrayList<>();
        for (int i = 1; i <= 18; i++) {
            aFiles.add(uploadTextFile(alice, "ar-" + i + ".txt", "ar-" + i + "-" + UUID.randomUUID()));
        }
        long sharedWithBobFileId = aFiles.get(8);
        mvc.perform(post("/api/files/" + sharedWithBobFileId + "/share")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "shareType", "USER",
                                "targetEmail", bob.email(),
                                "permission", "EDITOR"))))
                .andExpect(status().isCreated());

        for (int i = 0; i < 8; i++) {
            trashFile(alice, aFiles.get(i));
        }

        // Cross-user isolation: Bob can manage Bob's own files, download Alice's shared file,
        // CANNOT view or release Alice's protection (403), and cannot overwrite Alice's protected file (423 sanitized).
        long bobOwnId = uploadTextFile(bob, "bob-own.txt", "bob-data-" + UUID.randomUUID());
        long bobFolderId = createFolder(bob, "BobEmpty");
        trashFile(bob, bobOwnId);
        mvc.perform(delete("/api/folders/" + bobFolderId).header("Authorization", bob.bearer())).andExpect(status().isOk());
        mvc.perform(get("/api/files/" + sharedWithBobFileId + "/download").header("Authorization", bob.bearer()))
                .andExpect(status().isOk());

        mvc.perform(get("/api/security/protection/status")
                        .param("accountId", String.valueOf(alice.id()))
                        .header("Authorization", bob.bearer()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/security/protection/history")
                        .param("accountId", String.valueOf(alice.id()))
                        .header("Authorization", bob.bearer()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/security/protection/release")
                        .header("Authorization", bob.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetAccountId", alice.id(),
                                "confirmed", true,
                                "reason", "Bob attempting unauthorized unlock"))))
                .andExpect(status().isForbidden());

        MockMultipartFile bobSharedOverwrite = new MockMultipartFile(
                "file", "ar-9.txt", "text/plain", ("bob-overwrite-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/files/" + sharedWithBobFileId + "/versions").file(bobSharedOverwrite)
                        .header("Authorization", bob.bearer()))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.errorCode").value("PROTECTIVE_MODE_ACTIVE"))
                .andExpect(jsonPath("$.triggeringAlertId").doesNotExist())
                .andExpect(jsonPath("$.riskScoreAtActivation").doesNotExist());

        // Release validation checks:
        long alertId = ((Number) JsonPath.read(
                mvc.perform(get("/api/security/protection/status").header("Authorization", alice.bearer()))
                        .andReturn().getResponse().getContentAsString(),
                "$.triggeringAlertId")).longValue();

        // Fails without confirmation, short reason, or OPEN alert
        mvc.perform(post("/api/security/protection/release")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "confirmed", false,
                                "reason", "Valid length reason text"))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/security/protection/release")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "confirmed", true,
                                "reason", "short"))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/security/protection/release")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "confirmed", true,
                                "reason", "Trying to release while alert is still OPEN"))))
                .andExpect(status().isBadRequest());

        // Acknowledge alert (keeping it ACKNOWLEDGED, not yet RESOLVED) then release as owner Alice
        mvc.perform(post("/api/security/alerts/" + alertId + "/acknowledge")
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isOk());

        mvc.perform(post("/api/security/protection/release")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "confirmed", true,
                                "reason", "Reviewed alert #1; verified legitimate workspace cleanup."))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.releasedByEmail").value(alice.email()));

        // Post-release: single benign deletion does NOT falsely re-activate protective mode (even while alert is ACKNOWLEDGED!)
        trashFile(alice, aFiles.get(9));
        mvc.perform(get("/api/security/protection/status").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.active").value(false));

        // 7 more NEW post-release deletions (total 8 after release watermark) -> MUST re-activate protective mode
        for (int i = 10; i < 17; i++) {
            trashFile(alice, aFiles.get(i));
        }

        mvc.perform(get("/api/security/protection/status").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.active").value(true));

        // Triggering alert was reopened to OPEN upon new post-release incident -> Admin reviews/resolves -> Admin releases Alice!
        mvc.perform(get("/api/security/alerts/" + alertId).header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"));

        mvc.perform(post("/api/security/alerts/" + alertId + "/resolve")
                        .header("Authorization", alice.bearer()))
                .andExpect(status().isOk());

        mvc.perform(post("/api/security/protection/release")
                        .header("Authorization", admin.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetAccountId", alice.id(),
                                "confirmed", true,
                                "reason", "Admin verified account recovery and resolved incident."))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.releasedByEmail").value(admin.email()));

        // Alice can now perform destructive operations again
        trashFile(alice, aFiles.get(17));

        List<AccountProtectionState> episodes = protectionStateRepository.findByUserIdOrderByActivatedAtDescIdDesc(alice.id());
        assertEquals(2, episodes.size());
        assertTrue(episodes.stream().allMatch(e -> e.getStatus() == ProtectionStatus.RELEASED));

        assertTrue(protectionAuditLogRepository.countByAccountIdAndEventType(
                alice.id(), ProtectionAuditEventType.PROTECTION_ACTIVATED) == 2);
        assertTrue(protectionAuditLogRepository.countByAccountIdAndEventType(
                alice.id(), ProtectionAuditEventType.PROTECTION_RELEASED) == 2);
    }

    @Test
    void concurrentDestructiveDeletions_cannotCreateDuplicateStates_andConcurrentPostActivationRequestsAreBlocked() throws Exception {
        UserCtx actor = registerUser("ConcurrentProt");
        List<Long> ids = new ArrayList<>();
        for (int i = 1; i <= 13; i++) {
            ids.add(uploadTextFile(actor, "cp-" + i + ".txt", "cp-" + i + "-" + UUID.randomUUID()));
        }
        long survivingFileId = ids.get(12);

        // Phase A: 12 simultaneous deletions cross high-risk threshold concurrently without 500s or duplicate active states
        ExecutorService pool = Executors.newFixedThreadPool(12);
        CountDownLatch ready = new CountDownLatch(12);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger locked423 = new AtomicInteger();
        AtomicInteger unexpected = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < 12; i++) {
            long fid = ids.get(i);
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                int st = mvc.perform(delete("/api/files/" + fid)
                                .header("Authorization", actor.bearer()))
                        .andReturn().getResponse().getStatus();
                if (st == 200) {
                    succeeded.incrementAndGet();
                } else if (st == 423) {
                    locked423.incrementAndGet();
                } else {
                    unexpected.incrementAndGet();
                }
                return null;
            }));
        }

        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        for (Future<?> f : futures) {
            f.get(25, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertEquals(0, unexpected.get());
        assertTrue(succeeded.get() >= 8 && succeeded.get() <= 12);
        assertEquals(12, succeeded.get() + locked423.get());

        List<AccountProtectionState> activeList = protectionStateRepository.findByUserIdOrderByActivatedAtDescIdDesc(actor.id());
        assertEquals(1, activeList.size());
        assertEquals(ProtectionStatus.ACTIVE, activeList.get(0).getStatus());
        assertEquals((long) locked423.get(), activeList.get(0).getBlockedOperationsCount());

        long deletedCount = ids.subList(0, 12).stream()
                .filter(id -> fileRepository.findById(id).orElseThrow().isDeleted())
                .count();
        assertEquals((long) succeeded.get(), deletedCount);

        // Phase B: 10 concurrent destructive requests AFTER protective mode is ACTIVE must ALL return 423
        long trashedFileId = ids.stream()
                .filter(id -> fileRepository.findById(id).orElseThrow().isDeleted())
                .findFirst().orElseThrow();
        ExecutorService postPool = Executors.newFixedThreadPool(10);
        CountDownLatch postReady = new CountDownLatch(10);
        CountDownLatch postStart = new CountDownLatch(1);
        AtomicInteger postLocked423 = new AtomicInteger();
        AtomicInteger postUnexpected = new AtomicInteger();
        List<String> postUnexpectedDetails = Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> postFutures = new ArrayList<>();

        for (int i = 0; i < 10; i++) {
            final int opKind = i % 3;
            final int attemptIdx = i;
            postFutures.add(postPool.submit(() -> {
                postReady.countDown();
                postStart.await();
                org.springframework.test.web.servlet.MvcResult res;
                if (opKind == 0) {
                    res = mvc.perform(delete("/api/files/" + survivingFileId)
                                    .header("Authorization", actor.bearer()))
                            .andReturn();
                } else if (opKind == 1) {
                    res = mvc.perform(delete("/api/files/" + trashedFileId + "/permanent")
                                    .header("Authorization", actor.bearer()))
                            .andReturn();
                } else {
                    MockMultipartFile ver = new MockMultipartFile(
                            "file", "cp-13.txt", "text/plain",
                            ("blocked-conc-v-" + attemptIdx + "-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
                    res = mvc.perform(multipart("/api/files/" + survivingFileId + "/versions").file(ver)
                                    .header("Authorization", actor.bearer()))
                            .andReturn();
                }
                int st = res.getResponse().getStatus();
                if (st == 423) {
                    postLocked423.incrementAndGet();
                } else {
                    postUnexpected.incrementAndGet();
                    postUnexpectedDetails.add("i=" + attemptIdx + " op=" + opKind + " st=" + st + " body=" + res.getResponse().getContentAsString());
                }
                return null;
            }));
        }

        assertTrue(postReady.await(10, TimeUnit.SECONDS));
        postStart.countDown();
        for (Future<?> f : postFutures) {
            f.get(25, TimeUnit.SECONDS);
        }
        postPool.shutdown();

        assertEquals(0, postUnexpected.get(), () -> "Unexpected responses: " + postUnexpectedDetails);
        assertEquals(10, postLocked423.get());

        List<AccountProtectionState> afterPostList = protectionStateRepository.findByUserIdOrderByActivatedAtDescIdDesc(actor.id());
        assertEquals(1, afterPostList.size());
        assertEquals(ProtectionStatus.ACTIVE, afterPostList.get(0).getStatus());
        assertEquals((long) (locked423.get() + 10), afterPostList.get(0).getBlockedOperationsCount());
        assertFalse(fileRepository.findById(survivingFileId).orElseThrow().isDeleted());
        assertEquals(1, fileRepository.findById(survivingFileId).orElseThrow().getCurrentVersion());
        assertTrue(fileRepository.findById(trashedFileId).isPresent());
    }

    @Test
    void frontendProtectionAssets_areServedAndWiredProperly() throws Exception {
        mvc.perform(get("/files.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("protection-banner-slot")));
        mvc.perform(get("/trash.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("protection-banner-slot")));
        mvc.perform(get("/shared.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("protection-banner-slot")));
        mvc.perform(get("/js/nav.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/api/security/protection/status")))
                .andExpect(content().string(containsString("PROTECTIVE_MODE_ACTIVE")));
        mvc.perform(get("/js/security-monitor.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/api/security/protection/release")))
                .andExpect(content().string(containsString("/api/security/protection/history")));
        mvc.perform(get("/js/files.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("MOVE_TO_TRASH")))
                .andExpect(content().string(containsString("DELETE_FOLDER")))
                .andExpect(content().string(containsString("UPLOAD_NEW_VERSION")));
        mvc.perform(get("/js/trash.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("PERMANENT_DELETE")));
        mvc.perform(get("/js/shared.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("UPLOAD_NEW_VERSION")));
    }
}
