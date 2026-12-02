package com.filesphere.integration;

import com.filesphere.entity.ActivityAction;
import com.filesphere.entity.FileShare;
import com.filesphere.entity.User;
import com.filesphere.repository.ActivityLogRepository;
import com.filesphere.repository.FileShareRepository;
import com.filesphere.repository.FileVersionRepository;
import com.filesphere.service.S3Service;
import com.filesphere.util.FileUtils;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class Phase4FBulkUploadAndSharingIntegrationTest extends AbstractIntegrationTest {

    @Autowired private FileShareRepository fileShareRepository;
    @Autowired private FileVersionRepository fileVersionRepository;
    @Autowired private ActivityLogRepository activityLogRepository;

    @BeforeEach
    void stubS3Defaults() {
        when(s3Service.uploadObject(anyString(), any(byte[].class), any())).thenReturn("ver-phase4f");
        when(s3Service.getStorageProvider()).thenReturn("local");
        when(s3Service.getUploadMode()).thenReturn("SERVER_CHUNKED");
    }

    @Test
    void uploadConfig_returnsLiveCallerQuotaReservedBytesAndConcurrencyBounds() throws Exception {
        TestUser alice = registerUser("Alice");
        uploadTextFile(alice, "baseline.txt", "baseline-content-" + UUID.randomUUID());

        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenReturn("up-cfg-quota");
        mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "reserved.mp4",
                                "contentType", "video/mp4",
                                "size", 8L * 1024 * 1024,
                                "clientUploadId", "cfg-q-1"))))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/files/upload-config").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageQuotaBytes").value(10L * 1024 * 1024 * 1024))
                .andExpect(jsonPath("$.storageUsedBytes").value(greaterThan(0)))
                .andExpect(jsonPath("$.reservedBytes").value(8L * 1024 * 1024))
                .andExpect(jsonPath("$.remainingQuotaBytes").value(lessThan(10L * 1024 * 1024 * 1024)))
                .andExpect(jsonPath("$.maxConcurrentSmallUploads").value(2))
                .andExpect(jsonPath("$.maxConcurrentLargeUploads").value(1))
                .andExpect(jsonPath("$.multipartPartConcurrency").value(3))
                .andExpect(jsonPath("$.allowedExtensions", hasItems("pdf", "txt", "mkv", "mp4")));
    }

    @Test
    void multiFileIndependentSessions_duplicateClientId_pauseResumeCancelAndCombinedQuota() throws Exception {
        TestUser alice = registerUser("Alice");
        User aliceEntity = userRepository.findById(alice.id()).orElseThrow();
        aliceEntity.setStorageQuotaBytes(14L * 1024 * 1024); // Tight 14 MB quota for combined reservation test
        userRepository.saveAndFlush(aliceEntity);

        // 1. Pre-existing completed file must never be auto-deleted when later queue items hit quota
        long completedSmallId = uploadTextFile(alice, "completed-keep.txt", "keep-this-file-" + UUID.randomUUID());

        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenReturn("up-q-1", "up-q-2");

        // 2. Init File A with clientUploadId; repeating same clientUploadId reuses session without double reservation!
        MvcResult initA1 = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "clip-a.mp4",
                                "contentType", "video/mp4",
                                "size", 6L * 1024 * 1024,
                                "clientUploadId", "queue-a-1"))))
                .andExpect(status().isCreated())
                .andReturn();
        String sessionA = JsonPath.read(initA1.getResponse().getContentAsString(), "$.sessionId");
        String objectKeyA = JsonPath.read(initA1.getResponse().getContentAsString(), "$.objectKey");

        MvcResult initA2 = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "clip-a.mp4",
                                "contentType", "video/mp4",
                                "size", 6L * 1024 * 1024,
                                "clientUploadId", "queue-a-1"))))
                .andExpect(status().isCreated())
                .andReturn();
        assertEquals(sessionA, (String) JsonPath.read(initA2.getResponse().getContentAsString(), "$.sessionId"));

        // 3. Init File B independently (6 + 5 < 14 MB)
        MvcResult initB = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "clip-b.mkv",
                                "contentType", "video/x-matroska",
                                "size", 5L * 1024 * 1024,
                                "clientUploadId", "queue-b-1"))))
                .andExpect(status().isCreated())
                .andReturn();
        String sessionB = JsonPath.read(initB.getResponse().getContentAsString(), "$.sessionId");

        // 4. File C (4 MB) exceeds remaining quota (~3 MB left) -> rejected (413) without harming File A, File B, or completed file!
        mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "too-big.mp4",
                                "contentType", "video/mp4",
                                "size", 4L * 1024 * 1024,
                                "clientUploadId", "queue-c-1"))))
                .andExpect(status().isPayloadTooLarge());

        // 5. Pause A, cancel B individually -> A stays PAUSED while B releases its 5 MB reservation
        mvc.perform(post("/api/files/multipart/" + sessionA + "/pause").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));

        mvc.perform(delete("/api/files/multipart/" + sessionB).header("Authorization", alice.bearer()))
                .andExpect(status().isOk());

        // Now File C (4 MB) fits within freed quota and completes cleanly!
        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenReturn("up-q-3");
        MvcResult initC = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "clip-c-fits.mp4",
                                "contentType", "video/mp4",
                                "size", 4L * 1024 * 1024,
                                "clientUploadId", "queue-c-2"))))
                .andExpect(status().isCreated())
                .andReturn();
        String sessionC = JsonPath.read(initC.getResponse().getContentAsString(), "$.sessionId");
        String objectKeyC = JsonPath.read(initC.getResponse().getContentAsString(), "$.objectKey");

        // Resume A independently and finalize both A & C to DB records!
        when(s3Service.listUploadedParts(objectKeyA, "up-q-1")).thenReturn(List.of(
                new S3Service.UploadedPartInfo(1, "\"ea1\"", 6L * 1024 * 1024)));
        when(s3Service.listUploadedParts(objectKeyC, "up-q-3")).thenReturn(List.of(
                new S3Service.UploadedPartInfo(1, "\"ec1\"", 4L * 1024 * 1024)));
        when(s3Service.completeMultipartUpload(anyString(), anyString(), anyLong(), any(), any()))
                .thenAnswer(inv -> {
                    String key = inv.getArgument(0);
                    long sz = inv.getArgument(2);
                    return new S3Service.CompletedMultipartResult("ver-" + key, "\"etag\"", sz,
                            FileUtils.sha256Hex(("payload-" + key).getBytes(StandardCharsets.UTF_8)));
                });

        mvc.perform(post("/api/files/multipart/" + sessionA + "/resume").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"));

        mvc.perform(post("/api/files/multipart/" + sessionA + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.originalName").value("clip-a.mp4"));

        mvc.perform(post("/api/files/multipart/" + sessionC + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.originalName").value("clip-c-fits.mp4"));

        // Verify original completed file was preserved & 3 active files exist in DB!
        mvc.perform(get("/api/files/" + completedSmallId).header("Authorization", alice.bearer()))
                .andExpect(status().isOk());
        assertEquals(3, fileRepository.findByOwnerIdAndDeletedFalse(alice.id()).size());
    }

    @Test
    void sharingEndToEnd_lookupViewerEditorPermissionsLocalAndS3LinksRevokeAndExpiry() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser bob = registerUser("Bob");
        TestUser stranger = registerUser("Stranger");

        String initialPayload = "shared-document-payload-" + UUID.randomUUID();
        long fileId = uploadTextFile(alice, "architecture.txt", initialPayload);

        // 1. Recipient email verification endpoint enforces auth and detects valid / unknown / self emails
        mvc.perform(get("/api/users/lookup").param("email", bob.email()))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/api/users/lookup").param("email", bob.email()).header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exists").value(true))
                .andExpect(jsonPath("$.selfShare").value(false))
                .andExpect(jsonPath("$.name").value("Bob"))
                .andExpect(jsonPath("$.email").value(bob.email()));

        mvc.perform(get("/api/users/lookup").param("email", alice.email()).header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exists").value(true))
                .andExpect(jsonPath("$.selfShare").value(true));

        mvc.perform(get("/api/users/lookup").param("email", "nobody@filesphere.dev").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exists").value(false));

        // 2. Unshared user cannot read/download/modify/share
        mvc.perform(get("/api/files/" + fileId + "/download").header("Authorization", stranger.bearer()))
                .andExpect(status().isNotFound());

        // 3. Grant VIEWER -> appears on Shared with me, downloads exact bytes cleanly without public S3
        MvcResult viewerShare = mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "shareType", "USER", "targetEmail", bob.email(), "permission", "VIEWER"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.permission").value("VIEWER"))
                .andExpect(jsonPath("$.sharedByEmail").value(alice.email()))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andReturn();
        long shareId = ((Number) JsonPath.read(viewerShare.getResponse().getContentAsString(), "$.id")).longValue();

        mvc.perform(get("/api/shared").header("Authorization", bob.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].fileId").value(fileId))
                .andExpect(jsonPath("$[0].sharedByEmail").value(alice.email()))
                .andExpect(jsonPath("$[0].permission").value("VIEWER"))
                .andExpect(jsonPath("$[0].status").value("ACTIVE"));

        when(s3Service.getObjectStream(anyString())).thenReturn(new ByteArrayInputStream(initialPayload.getBytes(StandardCharsets.UTF_8)));
        mvc.perform(get("/api/files/" + fileId + "/download").header("Authorization", bob.bearer()))
                .andExpect(status().isOk())
                .andExpect(content().string(initialPayload));

        // VIEWER cannot edit (version upload -> 403), trash, perm delete, move, or manage shares
        MockMultipartFile viewerEdit = new MockMultipartFile("file", "architecture.txt", "text/plain", "denied".getBytes());
        mvc.perform(multipart("/api/files/" + fileId + "/versions").file(viewerEdit).header("Authorization", bob.bearer()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/files/" + fileId + "/versions/multipart/init")
                        .header("Authorization", bob.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filename\":\"architecture.txt\",\"contentType\":\"text/plain\",\"size\":64}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/files/" + fileId).header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/files/" + fileId + "/permanent").header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/files/" + fileId + "/move").header("Authorization", bob.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"folderId\":null}"))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/shares/" + shareId).header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());

        // 4. Upgrade Bob to EDITOR -> can upload new version (v2), STILL cannot delete, perm delete, move, or re-share
        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "shareType", "USER", "targetEmail", bob.email(), "permission", "EDITOR"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(shareId))
                .andExpect(jsonPath("$.permission").value("EDITOR"));

        String editedPayload = "edited-by-bob-" + UUID.randomUUID();
        MockMultipartFile bobEdit = new MockMultipartFile("file", "architecture.txt", "text/plain", editedPayload.getBytes());
        mvc.perform(multipart("/api/files/" + fileId + "/versions").file(bobEdit).header("Authorization", bob.bearer()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.currentVersion").value(2));

        when(s3Service.getObjectStream(anyString())).thenReturn(new ByteArrayInputStream(editedPayload.getBytes(StandardCharsets.UTF_8)));
        mvc.perform(get("/api/files/" + fileId + "/download").header("Authorization", bob.bearer()))
                .andExpect(status().isOk())
                .andExpect(content().string(editedPayload));

        mvc.perform(delete("/api/files/" + fileId).header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/files/" + fileId + "/permanent").header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", bob.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"expiryMinutes\":60}"))
                .andExpect(status().isNotFound());

        // Owner still controls versions and share revocation
        assertEquals(2, fileVersionRepository.findByFileIdOrderByVersionNumberDesc(fileId).size());
        assertTrue(activityLogRepository.findByUserIdOrderByCreatedAtDesc(
                        bob.id(), org.springframework.data.domain.PageRequest.of(0, 10))
                .stream().anyMatch(a -> a.getAction() == ActivityAction.UPLOAD));

        // 5. Public LINK share enforces VIEWER-only, works via local fallback AND S3 302 redirect, and enforces expiration & revocation
        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"permission\":\"EDITOR\",\"expiryMinutes\":60}"))
                .andExpect(status().isBadRequest());

        MvcResult linkRes = mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"expiryMinutes\":60}"))
                .andExpect(status().isCreated())
                .andReturn();
        String linkToken = JsonPath.read(linkRes.getResponse().getContentAsString(), "$.shareToken");
        long linkShareId = ((Number) JsonPath.read(linkRes.getResponse().getContentAsString(), "$.id")).longValue();

        // Local encrypted fallback stream
        when(s3Service.isS3Mode()).thenReturn(false);
        when(s3Service.getObjectStream(anyString())).thenReturn(new ByteArrayInputStream(editedPayload.getBytes(StandardCharsets.UTF_8)));
        mvc.perform(get("/api/shared/links/" + linkToken))
                .andExpect(status().isOk())
                .andExpect(header().string("X-FileSphere-Integrity-Status", "VERIFIED"))
                .andExpect(content().string(editedPayload));

        // S3 mode MUST ALSO stream verified bytes through backend (no unverified 302 presigned redirect)
        when(s3Service.isS3Mode()).thenReturn(true);
        when(s3Service.inspectObjectMetadata(anyString())).thenReturn(Optional.empty());
        when(s3Service.getObjectStream(anyString())).thenReturn(new ByteArrayInputStream(editedPayload.getBytes(StandardCharsets.UTF_8)));
        mvc.perform(get("/api/shared/links/" + linkToken))
                .andExpect(status().isOk())
                .andExpect(header().string("X-FileSphere-Integrity-Status", "VERIFIED"))
                .andExpect(content().string(editedPayload));
        when(s3Service.isS3Mode()).thenReturn(false);

        // Revoked link -> 410 Gone
        mvc.perform(delete("/api/shares/" + linkShareId).header("Authorization", alice.bearer()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/shared/links/" + linkToken))
                .andExpect(status().isGone());

        // Expired link -> 410 Gone
        MvcResult link2Res = mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"expiryMinutes\":60}"))
                .andExpect(status().isCreated())
                .andReturn();
        String expiredToken = JsonPath.read(link2Res.getResponse().getContentAsString(), "$.shareToken");
        FileShare savedLink = fileShareRepository.findByShareTokenAndRevokedFalse(expiredToken).orElseThrow();
        savedLink.setExpiresAt(LocalDateTime.now().minusMinutes(5));
        fileShareRepository.saveAndFlush(savedLink);
        mvc.perform(get("/api/shared/links/" + expiredToken))
                .andExpect(status().isGone());
    }
}
