package com.filesphere.integration;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;

import com.filesphere.entity.*;
import com.filesphere.repository.*;
import com.filesphere.service.FinalizationRecoveryScheduler;
import com.filesphere.service.S3Service;
import org.springframework.beans.factory.annotation.Autowired;
import java.time.Instant;
import java.time.LocalDateTime;
import com.filesphere.util.FileUtils;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end API tests: upload, list, download, duplicates, trash, folders,
 * sharing, versions, and cross-user isolation. S3 is mocked.
 */
class FileApiIntegrationTest extends AbstractIntegrationTest {

    @Autowired private MultipartUploadSessionRepository sessionRepository;
    @Autowired private FileVersionRepository fileVersionRepository;
    @Autowired private ActivityLogRepository activityLogRepository;
    @Autowired private FinalizationRecoveryScheduler recoveryScheduler;

    private final Map<String, byte[]> uploadedObjects = new java.util.concurrent.ConcurrentHashMap<>();

    @BeforeEach
    void stubS3() {
        uploadedObjects.clear();
        when(s3Service.uploadObject(anyString(), any(byte[].class), any())).thenAnswer(inv -> {
            uploadedObjects.put(inv.getArgument(0), ((byte[]) inv.getArgument(1)).clone());
            return "fake-s3-version-id";
        });
        when(s3Service.getObjectStream(anyString())).thenAnswer(inv -> {
            byte[] stored = uploadedObjects.get(inv.getArgument(0));
            return stored != null ? new ByteArrayInputStream(stored) : null;
        });
        when(s3Service.getStorageProvider()).thenReturn("local");
        when(s3Service.getUploadMode()).thenReturn("SERVER_CHUNKED");
    }

    private String uniqueContent() {
        return "content-" + UUID.randomUUID();
    }

    // ---------------- upload / list / download ----------------

    @Test
    void upload_thenList_thenGetMetadata() throws Exception {
        TestUser alice = registerUser("Alice");
        long id = uploadTextFile(alice, "notes.txt", uniqueContent());

        mvc.perform(get("/api/files").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].originalName").value("notes.txt"));

        mvc.perform(get("/api/files/" + id).header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(result -> org.junit.jupiter.api.Assertions.assertEquals(64,
                        ((String) JsonPath.read(result.getResponse().getContentAsString(), "$.checksum")).length()))
                .andExpect(jsonPath("$.currentVersion").value(1));
    }

    @Test
    void upload_sendsObjectUnderTheUsersOwnS3Prefix() throws Exception {
        TestUser alice = registerUser("Alice");
        uploadTextFile(alice, "my file (1).txt", uniqueContent());

        // Key must start with users/<id>/ and must not contain spaces or brackets.
        verify(s3Service).uploadObject(
                org.mockito.ArgumentMatchers.argThat(key ->
                        key.startsWith("users/" + alice.id() + "/") && !key.contains(" ") && !key.contains("(")),
                any(byte[].class), any());
    }

    @Test
    void upload_disallowedFileType_returns400() throws Exception {
        TestUser alice = registerUser("Alice");
        MockMultipartFile exe = new MockMultipartFile("file", "malware.exe", "application/octet-stream", "MZ".getBytes());

        mvc.perform(multipart("/api/files/upload").file(exe).header("Authorization", alice.bearer()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("not allowed")));
    }

    @Test
    void upload_tooLargeFile_returns400() throws Exception {
        TestUser alice = registerUser("Alice");
        // test profile limit = 1 MB
        MockMultipartFile big = new MockMultipartFile("file", "big.txt", "text/plain", new byte[2 * 1024 * 1024]);

        mvc.perform(multipart("/api/files/upload").file(big).header("Authorization", alice.bearer()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("maximum allowed size")));
    }

    @Test
    void upload_duplicateContent_returns409_thisFileAlreadyExists() throws Exception {
        TestUser alice = registerUser("Alice");
        String same = uniqueContent();
        uploadTextFile(alice, "a.txt", same);

        // Different NAME, identical CONTENT -> must still be detected.
        MockMultipartFile copy = new MockMultipartFile("file", "renamed-copy.txt", "text/plain", same.getBytes());
        mvc.perform(multipart("/api/files/upload").file(copy).header("Authorization", alice.bearer()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("This file already exists."));
    }

    @Test
    void upload_sameNameButDifferentContent_isAllowed() throws Exception {
        TestUser alice = registerUser("Alice");
        uploadTextFile(alice, "same-name.txt", uniqueContent());
        uploadTextFile(alice, "same-name.txt", uniqueContent()); // would throw if rejected
    }

    @Test
    void sameContentUploadedByTwoDifferentUsers_isNotADuplicate() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser bob = registerUser("Bob");
        String same = uniqueContent();

        uploadTextFile(alice, "a.txt", same);
        uploadTextFile(bob, "b.txt", same); // duplicate detection is per user
    }

    @Test
    void download_returnsTheFileBytes() throws Exception {
        TestUser alice = registerUser("Alice");
        long id = uploadTextFile(alice, "hello.txt", "hello-world");
        when(s3Service.getObjectStream(anyString())).thenReturn(new ByteArrayInputStream("hello-world".getBytes()));

        mvc.perform(get("/api/files/" + id + "/download").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(content().bytes("hello-world".getBytes()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("X-Content-Type-Options", "nosniff"));
    }

    // ---------------- cross-user isolation (IDOR) ----------------

    @Test
    void anotherUser_cannotReadMetadataOrDownload_byGuessingTheId() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser mallory = registerUser("Mallory");
        long id = uploadTextFile(alice, "secret.txt", uniqueContent());

        mvc.perform(get("/api/files/" + id).header("Authorization", mallory.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/files/" + id + "/download").header("Authorization", mallory.bearer()))
                .andExpect(status().isNotFound());
    }

    @Test
    void anotherUser_cannotDeleteMoveShareOrListVersions() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser mallory = registerUser("Mallory");
        long id = uploadTextFile(alice, "secret.txt", uniqueContent());
        String m = mallory.bearer();

        mvc.perform(delete("/api/files/" + id).header("Authorization", m)).andExpect(status().isNotFound());
        mvc.perform(put("/api/files/" + id + "/move").header("Authorization", m)
                .contentType(MediaType.APPLICATION_JSON).content("{\"folderId\":null}")).andExpect(status().isNotFound());
        mvc.perform(get("/api/files/" + id + "/versions").header("Authorization", m)).andExpect(status().isNotFound());
        mvc.perform(post("/api/files/" + id + "/share").header("Authorization", m)
                .contentType(MediaType.APPLICATION_JSON).content("{\"shareType\":\"LINK\"}")).andExpect(status().isNotFound());

        // Alice's file is still there.
        mvc.perform(get("/api/files/" + id).header("Authorization", alice.bearer())).andExpect(status().isOk());
    }

    @Test
    void listFiles_onlyReturnsTheCallersOwnFiles() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser bob = registerUser("Bob");
        uploadTextFile(alice, "alice-only.txt", uniqueContent());

        mvc.perform(get("/api/files").header("Authorization", bob.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void userCannotUploadIntoSomeoneElsesFolder() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser mallory = registerUser("Mallory");
        long folderId = createFolder(alice, "Private");

        MockMultipartFile f = new MockMultipartFile("file", "x.txt", "text/plain", uniqueContent().getBytes());
        mvc.perform(multipart("/api/files/upload").file(f).param("folderId", String.valueOf(folderId))
                        .header("Authorization", mallory.bearer()))
                .andExpect(status().isNotFound());
    }

    // ---------------- trash ----------------

    @Test
    void trashFlow_delete_restore_permanentDelete() throws Exception {
        TestUser alice = registerUser("Alice");
        long id = uploadTextFile(alice, "temp.txt", uniqueContent());
        String a = alice.bearer();

        mvc.perform(delete("/api/files/" + id).header("Authorization", a)).andExpect(status().isOk());
        mvc.perform(get("/api/files").header("Authorization", a)).andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/files/trash").header("Authorization", a)).andExpect(jsonPath("$", hasSize(1)));
        // A trashed file cannot be downloaded.
        mvc.perform(get("/api/files/" + id + "/download").header("Authorization", a)).andExpect(status().isNotFound());

        mvc.perform(post("/api/files/" + id + "/restore").header("Authorization", a)).andExpect(status().isOk());
        mvc.perform(get("/api/files").header("Authorization", a)).andExpect(jsonPath("$", hasSize(1)));

        // Permanent delete is refused unless the file is in Trash first.
        mvc.perform(delete("/api/files/" + id + "/permanent").header("Authorization", a)).andExpect(status().isBadRequest());

        mvc.perform(delete("/api/files/" + id).header("Authorization", a)).andExpect(status().isOk());
        mvc.perform(delete("/api/files/" + id + "/permanent").header("Authorization", a)).andExpect(status().isOk());
        // Phase 8 checkpoint retention protects the storage object until the checkpoint is explicitly purged.
        verify(s3Service, org.mockito.Mockito.never()).deleteObject(anyString());
        mvc.perform(get("/api/files/trash").header("Authorization", a)).andExpect(jsonPath("$", hasSize(0)));

        MvcResult cpRes = mvc.perform(get("/api/recovery/checkpoints").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andReturn();
        long cpId = ((Number) JsonPath.read(cpRes.getResponse().getContentAsString(), "$.content[0].id")).longValue();
        mvc.perform(delete("/api/recovery/checkpoints/" + cpId).header("Authorization", a))
                .andExpect(status().isOk());
        verify(s3Service).deleteObject(anyString());
    }

    // ---------------- folders ----------------

    @Test
    void folders_createRenameMoveFile_andDeleteOnlyWhenEmpty() throws Exception {
        TestUser alice = registerUser("Alice");
        String a = alice.bearer();
        long folderId = createFolder(alice, "College");
        long fileId = uploadTextFile(alice, "dbms.txt", uniqueContent());

        mvc.perform(put("/api/folders/" + folderId).header("Authorization", a)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"College 2026\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("College 2026"));

        mvc.perform(put("/api/files/" + fileId + "/move").header("Authorization", a)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"folderId\":" + folderId + "}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/files").param("folderId", String.valueOf(folderId)).header("Authorization", a))
                .andExpect(jsonPath("$", hasSize(1)));

        // Non-empty folder cannot be deleted.
        mvc.perform(delete("/api/folders/" + folderId).header("Authorization", a)).andExpect(status().isBadRequest());

        mvc.perform(put("/api/files/" + fileId + "/move").header("Authorization", a)
                .contentType(MediaType.APPLICATION_JSON).content("{\"folderId\":null}")).andExpect(status().isOk());
        mvc.perform(delete("/api/folders/" + folderId).header("Authorization", a)).andExpect(status().isOk());
    }

    @Test
    void createFolder_blankName_returns400() throws Exception {
        TestUser alice = registerUser("Alice");
        mvc.perform(post("/api/folders").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"  \"}"))
                .andExpect(status().isBadRequest());
    }

    // ---------------- search ----------------

    @Test
    void search_findsByPartOfNameIgnoringCase() throws Exception {
        TestUser alice = registerUser("Alice");
        uploadTextFile(alice, "Project-Report.txt", uniqueContent());
        uploadTextFile(alice, "holiday.txt", uniqueContent());

        mvc.perform(get("/api/files").param("search", "report").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].originalName").value("Project-Report.txt"));
    }

    // ---------------- sharing ----------------

    @Test
    void shareWithUser_viewerCanRead_butNotEdit_andRevokeRemovesAccess() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser bob = registerUser("Bob");
        long id = uploadTextFile(alice, "shared.txt", uniqueContent());

        MvcResult shareResult = mvc.perform(post("/api/files/" + id + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("shareType", "USER", "targetEmail", bob.email(), "permission", "VIEWER"))))
                .andExpect(status().isCreated())
                .andReturn();
        long shareId = ((Number) JsonPath.read(shareResult.getResponse().getContentAsString(), "$.id")).longValue();

        // Bob can now see it in "Shared with me" and read its metadata...
        mvc.perform(get("/api/shared").header("Authorization", bob.bearer()))
                .andExpect(jsonPath("$", hasSize(1)));
        mvc.perform(get("/api/files/" + id).header("Authorization", bob.bearer())).andExpect(status().isOk());

        // ...but as a VIEWER he cannot upload a new version (403), and cannot delete or re-share.
        MockMultipartFile newer = new MockMultipartFile("file", "shared.txt", "text/plain", uniqueContent().getBytes());
        mvc.perform(multipart("/api/files/" + id + "/versions").file(newer).header("Authorization", bob.bearer()))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/files/" + id).header("Authorization", bob.bearer())).andExpect(status().isNotFound());

        // Alice revokes -> Bob loses access immediately.
        mvc.perform(delete("/api/shares/" + shareId).header("Authorization", alice.bearer())).andExpect(status().isOk());
        mvc.perform(get("/api/files/" + id).header("Authorization", bob.bearer())).andExpect(status().isNotFound());
    }

    @Test
    void shareWithYourself_isRejected_andUnknownEmail_returns404() throws Exception {
        TestUser alice = registerUser("Alice");
        long id = uploadTextFile(alice, "s.txt", uniqueContent());

        mvc.perform(post("/api/files/" + id + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("shareType", "USER", "targetEmail", alice.email()))))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/files/" + id + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"USER\",\"targetEmail\":\"ghost@nowhere.com\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void shareLink_streamsVerifiedBytes_andStopsWorkingAfterRevoke() throws Exception {
        TestUser alice = registerUser("Alice");
        String payload = uniqueContent();
        long id = uploadTextFile(alice, "link.txt", payload);

        MvcResult res = mvc.perform(post("/api/files/" + id + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"expiryMinutes\":60}"))
                .andExpect(status().isCreated())
                .andReturn();
        String json = res.getResponse().getContentAsString();
        String token = JsonPath.read(json, "$.shareToken");
        long shareId = ((Number) JsonPath.read(json, "$.id")).longValue();

        // No login needed to open the link; streams verified bytes in both local and S3 modes.
        when(s3Service.getObjectStream(anyString()))
                .thenReturn(new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8)));
        mvc.perform(get("/api/shared/links/" + token))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("X-FileSphere-Integrity-Status", "VERIFIED"))
                .andExpect(content().string(payload));

        mvc.perform(delete("/api/shares/" + shareId).header("Authorization", alice.bearer())).andExpect(status().isOk());
        mvc.perform(get("/api/shared/links/" + token)).andExpect(status().isGone());
    }

    // ---------------- versions ----------------

    @Test
    void versions_uploadNewVersion_listAndRestore() throws Exception {
        TestUser alice = registerUser("Alice");
        String a = alice.bearer();
        long id = uploadTextFile(alice, "doc.txt", "version-one-" + UUID.randomUUID());

        MockMultipartFile v2 = new MockMultipartFile("file", "doc.txt", "text/plain", ("v2-" + UUID.randomUUID()).getBytes());
        mvc.perform(multipart("/api/files/" + id + "/versions").file(v2).header("Authorization", a))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.currentVersion").value(2));

        MvcResult list = mvc.perform(get("/api/files/" + id + "/versions").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].versionNumber").value(2)) // newest first
                .andReturn();

        long v1Id = ((Number) JsonPath.read(list.getResponse().getContentAsString(), "$[1].id")).longValue();

        mvc.perform(post("/api/files/" + id + "/versions/" + v1Id + "/restore").header("Authorization", a))
                .andExpect(status().isOk());
    }

    @Test
    void versions_uploadingIdenticalContentAsNewVersion_returns409() throws Exception {
        TestUser alice = registerUser("Alice");
        String content = uniqueContent();
        long id = uploadTextFile(alice, "doc.txt", content);

        MockMultipartFile same = new MockMultipartFile("file", "doc.txt", "text/plain", content.getBytes());
        mvc.perform(multipart("/api/files/" + id + "/versions").file(same).header("Authorization", alice.bearer()))
                .andExpect(status().isConflict());
    }

    // ---------------- dashboard / activity / profile ----------------

    @Test
    void dashboardAndActivity_reflectRealActions() throws Exception {
        TestUser alice = registerUser("Alice");
        String a = alice.bearer();
        uploadTextFile(alice, "one.txt", "abc-" + UUID.randomUUID());
        createFolder(alice, "Docs");

        mvc.perform(get("/api/dashboard").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalFiles").value(1))
                .andExpect(jsonPath("$.totalFolders").value(1))
                .andExpect(jsonPath("$.trashCount").value(0));

        mvc.perform(get("/api/activity").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].action", hasItems("UPLOAD", "FOLDER_CREATE", "REGISTER")));
    }

    @Test
    void activity_onlyShowsTheCallersOwnEntries() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser bob = registerUser("Bob");
        uploadTextFile(alice, "private.txt", uniqueContent());

        mvc.perform(get("/api/activity").header("Authorization", bob.bearer()))
                .andExpect(jsonPath("$[?(@.action=='UPLOAD')]", hasSize(0)));
    }

    @Test
    void profile_changePassword_requiresCorrectCurrentPassword() throws Exception {
        TestUser alice = registerUser("Alice");

        mvc.perform(put("/api/users/me/password").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"WrongOne\",\"newPassword\":\"NewPassword123\"}"))
                .andExpect(status().isUnauthorized());

        mvc.perform(put("/api/users/me/password").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"Password123\",\"newPassword\":\"NewPassword123\"}"))
                .andExpect(status().isOk());
    }

    // ---------------- helper ----------------

    private long createFolder(TestUser user, String name) throws Exception {
        MvcResult r = mvc.perform(post("/api/folders").header("Authorization", user.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", name))))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(r.getResponse().getContentAsString(), "$.id")).longValue();
    }

    // ---------------- Phase 2 reliability regressions ----------------

    @Test
    void permanentDelete_withActiveAndRevokedShares_succeedsAndRemovesShares() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser bob = registerUser("Bob");
        TestUser carol = registerUser("Carol");
        long fileId = uploadTextFile(alice, "shared-perm.txt", uniqueContent());

        // Active USER share with Bob
        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("shareType", "USER", "targetEmail", bob.email(), "permission", "VIEWER"))))
                .andExpect(status().isCreated());

        // Revoked USER share with Carol
        MvcResult carolShare = mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("shareType", "USER", "targetEmail", carol.email(), "permission", "EDITOR"))))
                .andExpect(status().isCreated())
                .andReturn();
        long carolShareId = ((Number) JsonPath.read(carolShare.getResponse().getContentAsString(), "$.id")).longValue();
        mvc.perform(delete("/api/shares/" + carolShareId).header("Authorization", alice.bearer()))
                .andExpect(status().isOk());

        // Active + revoked LINK shares
        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"expiryMinutes\":60}"))
                .andExpect(status().isCreated());

        MvcResult linkShare = mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"expiryMinutes\":30}"))
                .andExpect(status().isCreated())
                .andReturn();
        long linkShareId = ((Number) JsonPath.read(linkShare.getResponse().getContentAsString(), "$.id")).longValue();
        mvc.perform(delete("/api/shares/" + linkShareId).header("Authorization", alice.bearer()))
                .andExpect(status().isOk());

        // Move to Trash and permanently delete without FK constraint failures
        mvc.perform(delete("/api/files/" + fileId).header("Authorization", alice.bearer()))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/files/" + fileId + "/permanent").header("Authorization", alice.bearer()))
                .andExpect(status().isOk());

        verify(s3Service, org.mockito.Mockito.never()).deleteObject(anyString());
        MvcResult cpRes = mvc.perform(get("/api/recovery/checkpoints").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andReturn();
        long cpId = ((Number) JsonPath.read(cpRes.getResponse().getContentAsString(), "$.content[0].id")).longValue();
        mvc.perform(delete("/api/recovery/checkpoints/" + cpId).header("Authorization", alice.bearer()))
                .andExpect(status().isOk());
        verify(s3Service).deleteObject(anyString());
        mvc.perform(get("/api/files/trash").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/shared").header("Authorization", bob.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void deletedFolders_rejectAllOperations_andRestoringFileInDeletedFolderRestoresToRoot() throws Exception {
        TestUser alice = registerUser("Alice");
        String a = alice.bearer();

        long deletedFolder = createFolder(alice, "OldFolder");
        long existingFile = uploadTextFile(alice, "loose.txt", uniqueContent());
        mvc.perform(delete("/api/folders/" + deletedFolder).header("Authorization", a))
                .andExpect(status().isOk());

        // Creating subfolder, uploading, moving, getting, renaming, deleting, listing inside deleted folder all return 404
        mvc.perform(post("/api/folders").header("Authorization", a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Child\",\"parentFolderId\":" + deletedFolder + "}"))
                .andExpect(status().isNotFound());

        MockMultipartFile inDeleted = new MockMultipartFile("file", "blocked.txt", "text/plain", uniqueContent().getBytes());
        mvc.perform(multipart("/api/files/upload").file(inDeleted)
                        .param("folderId", String.valueOf(deletedFolder))
                        .header("Authorization", a))
                .andExpect(status().isNotFound());

        mvc.perform(put("/api/files/" + existingFile + "/move").header("Authorization", a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"folderId\":" + deletedFolder + "}"))
                .andExpect(status().isNotFound());

        mvc.perform(get("/api/folders/" + deletedFolder).header("Authorization", a))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/folders/" + deletedFolder).header("Authorization", a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Resurrected\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/folders/" + deletedFolder).header("Authorization", a))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/folders").param("parentId", String.valueOf(deletedFolder)).header("Authorization", a))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/files").param("folderId", String.valueOf(deletedFolder)).header("Authorization", a))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/folders/all").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Upload file into active folder -> trash file -> delete folder -> restore file -> lands in root (folder == null)
        long tempFolder = createFolder(alice, "TempFolder");
        MockMultipartFile inside = new MockMultipartFile("file", "orphan-candidate.txt", "text/plain", uniqueContent().getBytes());
        MvcResult uploaded = mvc.perform(multipart("/api/files/upload").file(inside)
                        .param("folderId", String.valueOf(tempFolder))
                        .header("Authorization", a))
                .andExpect(status().isCreated())
                .andReturn();
        long fileInFolderId = ((Number) JsonPath.read(uploaded.getResponse().getContentAsString(), "$.id")).longValue();

        mvc.perform(delete("/api/files/" + fileInFolderId).header("Authorization", a))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/folders/" + tempFolder).header("Authorization", a))
                .andExpect(status().isOk());

        mvc.perform(post("/api/files/" + fileInFolderId + "/restore").header("Authorization", a))
                .andExpect(status().isOk());

        com.filesphere.entity.File restored = fileRepository.findById(fileInFolderId).orElseThrow();
        org.junit.jupiter.api.Assertions.assertNull(restored.getFolder());
        org.junit.jupiter.api.Assertions.assertFalse(restored.isDeleted());

        mvc.perform(get("/api/files").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));
    }

    @Test
    void versionHistory_savesAndRestoresContentType_andConcurrentUploadsProduceUniqueVersions() throws Exception {
        TestUser alice = registerUser("Alice");
        String a = alice.bearer();

        byte[] v1Bytes = "plain text v1".getBytes();
        long fileId = uploadTextFile(alice, "doc.txt", "plain text v1");

        byte[] v2Bytes = "%PDF-1.4 fake pdf bytes".getBytes();
        MockMultipartFile v2Part = new MockMultipartFile("file", "doc.pdf", "application/pdf", v2Bytes);
        mvc.perform(multipart("/api/files/" + fileId + "/versions").file(v2Part).header("Authorization", a))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.currentVersion").value(2))
                .andExpect(jsonPath("$.contentType").value("application/pdf"));

        when(s3Service.getObjectStream(anyString())).thenAnswer(inv -> new ByteArrayInputStream(v2Bytes));
        mvc.perform(get("/api/files/" + fileId + "/download").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Content-Type", containsString("application/pdf")));

        MvcResult versionsRes = mvc.perform(get("/api/files/" + fileId + "/versions").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].versionNumber").value(2))
                .andExpect(jsonPath("$[0].contentType").value("application/pdf"))
                .andExpect(jsonPath("$[1].versionNumber").value(1))
                .andExpect(jsonPath("$[1].contentType").value("text/plain"))
                .andReturn();

        long v1Id = ((Number) JsonPath.read(versionsRes.getResponse().getContentAsString(), "$[1].id")).longValue();

        // Restore v1 (ensure storage stream mock returns v1Bytes for verify-before-restore check)
        when(s3Service.getObjectStream(anyString())).thenAnswer(inv -> new ByteArrayInputStream(v1Bytes));
        mvc.perform(post("/api/files/" + fileId + "/versions/" + v1Id + "/restore").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(3))
                .andExpect(jsonPath("$.contentType").value("text/plain"));

        mvc.perform(get("/api/files/" + fileId).header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contentType").value("text/plain"));

        mvc.perform(get("/api/files/" + fileId + "/download").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Content-Type", containsString("text/plain")));

        // Concurrent version uploads should serialize cleanly into distinct version numbers 4..7
        int threads = 4;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<Integer>> futures = new java.util.ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                startGate.await();
                MockMultipartFile ver = new MockMultipartFile(
                        "file", "doc.txt", "text/plain", ("concurrent-ver-" + idx + "-" + System.nanoTime()).getBytes());
                return mvc.perform(multipart("/api/files/" + fileId + "/versions").file(ver).header("Authorization", a))
                        .andReturn().getResponse().getStatus();
            }));
        }
        startGate.countDown();
        for (java.util.concurrent.Future<Integer> f : futures) {
            org.junit.jupiter.api.Assertions.assertEquals(201, f.get(15, java.util.concurrent.TimeUnit.SECONDS));
        }
        pool.shutdown();

        MvcResult finalVersions = mvc.perform(get("/api/files/" + fileId + "/versions").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(7)))
                .andReturn();

        java.util.List<Integer> nums = JsonPath.read(finalVersions.getResponse().getContentAsString(), "$[*].versionNumber");
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(7, 6, 5, 4, 3, 2, 1), nums);
    }

    @Test
    void restoreFile_whenIdenticalActiveFileExists_returns409Conflict() throws Exception {
        TestUser alice = registerUser("Alice");
        String a = alice.bearer();
        String sameContent = uniqueContent();

        long firstId = uploadTextFile(alice, "first.txt", sameContent);
        mvc.perform(delete("/api/files/" + firstId).header("Authorization", a))
                .andExpect(status().isOk());

        // Uploading identical bytes while first copy is in Trash is allowed
        uploadTextFile(alice, "second.txt", sameContent);

        // Restoring the trashed duplicate must now conflict (409)
        mvc.perform(post("/api/files/" + firstId + "/restore").header("Authorization", a))
                .andExpect(status().isConflict());
    }

    @Test
    void storageQuota_enforcedAcrossVersionsTrashDeduplicationDeleteDashboardAndConcurrency() throws Exception {
        TestUser alice = registerUser("Alice");
        String a = alice.bearer();
        com.filesphere.entity.User aliceEntity = userRepository.findById(alice.id()).orElseThrow();
        aliceEntity.setStorageQuotaBytes(100L);
        userRepository.save(aliceEntity);

        // 1) Upload 40 bytes -> retained = 40
        byte[] v1Data = "1".repeat(40).getBytes();
        MockMultipartFile f1 = new MockMultipartFile("file", "f1.txt", "text/plain", v1Data);
        MvcResult up1 = mvc.perform(multipart("/api/files/upload").file(f1).header("Authorization", a))
                .andExpect(status().isCreated())
                .andReturn();
        long fileId = ((Number) JsonPath.read(up1.getResponse().getContentAsString(), "$.id")).longValue();

        // 2) Upload 30-byte v2 -> retained = 70
        MockMultipartFile v2 = new MockMultipartFile("file", "f1.txt", "text/plain", "2".repeat(30).getBytes());
        mvc.perform(multipart("/api/files/" + fileId + "/versions").file(v2).header("Authorization", a))
                .andExpect(status().isCreated());

        // 3) Restore v1 (creates v3 referencing v1's s3Key) -> retained must stay 70 (no double-counting)
        MvcResult verList = mvc.perform(get("/api/files/" + fileId + "/versions").header("Authorization", a))
                .andExpect(status().isOk())
                .andReturn();
        long v1Id = ((Number) JsonPath.read(verList.getResponse().getContentAsString(), "$[1].id")).longValue();
        mvc.perform(post("/api/files/" + fileId + "/versions/" + v1Id + "/restore").header("Authorization", a))
                .andExpect(status().isOk());

        mvc.perform(get("/api/dashboard").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageUsedBytes").value(70))
                .andExpect(jsonPath("$.storageQuotaBytes").value(100));

        // 4) 35-byte upload (70 + 35 > 100) and 35-byte version upload both return 413
        MockMultipartFile tooMuch = new MockMultipartFile("file", "over.txt", "text/plain", "3".repeat(35).getBytes());
        mvc.perform(multipart("/api/files/upload").file(tooMuch).header("Authorization", a))
                .andExpect(status().isPayloadTooLarge());
        mvc.perform(multipart("/api/files/" + fileId + "/versions").file(tooMuch).header("Authorization", a))
                .andExpect(status().isPayloadTooLarge());

        // 5) Moving to Trash still counts retained storage against quota (still 70 bytes used -> 413)
        mvc.perform(delete("/api/files/" + fileId).header("Authorization", a))
                .andExpect(status().isOk());
        mvc.perform(multipart("/api/files/upload").file(tooMuch).header("Authorization", a))
                .andExpect(status().isPayloadTooLarge());
        mvc.perform(get("/api/dashboard").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageUsedBytes").value(70));

        // 6) Permanent delete frees storage -> 90-byte upload succeeds and dashboard reflects 90 bytes
        mvc.perform(delete("/api/files/" + fileId + "/permanent").header("Authorization", a))
                .andExpect(status().isOk());
        MockMultipartFile f90 = new MockMultipartFile("file", "big90.txt", "text/plain", "9".repeat(90).getBytes());
        mvc.perform(multipart("/api/files/upload").file(f90).header("Authorization", a))
                .andExpect(status().isCreated());
        mvc.perform(get("/api/dashboard").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageUsedBytes").value(90));

        // 7) Concurrent uploads respect quota atomically (3 concurrent 60-byte uploads vs 100-byte quota)
        TestUser bob = registerUser("Bob");
        com.filesphere.entity.User bobEntity = userRepository.findById(bob.id()).orElseThrow();
        bobEntity.setStorageQuotaBytes(100L);
        userRepository.save(bobEntity);

        int threads = 3;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<Integer>> statuses = new java.util.ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            statuses.add(pool.submit(() -> {
                startGate.await();
                byte[] payload = (idx + "x".repeat(59)).getBytes();
                MockMultipartFile part = new MockMultipartFile("file", "c" + idx + ".txt", "text/plain", payload);
                return mvc.perform(multipart("/api/files/upload").file(part).header("Authorization", bob.bearer()))
                        .andReturn().getResponse().getStatus();
            }));
        }
        startGate.countDown();
        int created = 0;
        int rejected = 0;
        for (java.util.concurrent.Future<Integer> s : statuses) {
            int code = s.get(15, java.util.concurrent.TimeUnit.SECONDS);
            if (code == 201) {
                created++;
            } else if (code == 413) {
                rejected++;
            }
        }
        pool.shutdown();

        org.junit.jupiter.api.Assertions.assertEquals(1, created);
        org.junit.jupiter.api.Assertions.assertEquals(2, rejected);
        mvc.perform(get("/api/dashboard").header("Authorization", bob.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageUsedBytes").value(60));
    }

    @Test
    void activityPagination_validatesParamsAndPreservesResponseList() throws Exception {
        TestUser alice = registerUser("Alice");
        String a = alice.bearer();
        uploadTextFile(alice, "act1.txt", uniqueContent());
        uploadTextFile(alice, "act2.txt", uniqueContent());

        mvc.perform(get("/api/activity").param("page", "-1").param("size", "10").header("Authorization", a))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/activity").param("page", "0").param("size", "0").header("Authorization", a))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/activity").param("page", "0").param("size", "101").header("Authorization", a))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/activity").param("page", "abc").param("size", "10").header("Authorization", a))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/activity").param("page", "0").param("size", "1").header("Authorization", a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)));
    }

    @Test
    void shareValidation_rejectsInvalidPayloads_andEditorPermissionAllowsVersionUpload() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser bob = registerUser("Bob");
        long fileId = uploadTextFile(alice, "collab.txt", uniqueContent());

        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"   \"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"USER\",\"targetEmail\":\"not-an-email\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"expiryMinutes\":0}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"expiryMinutes\":-1}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"expiryMinutes\":43201}"))
                .andExpect(status().isBadRequest());

        // Grant EDITOR permission -> Bob can upload a new version
        mvc.perform(post("/api/files/" + fileId + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("shareType", "USER", "targetEmail", bob.email(), "permission", "EDITOR"))))
                .andExpect(status().isCreated());

        MockMultipartFile bobEdit = new MockMultipartFile("file", "collab.txt", "text/plain", uniqueContent().getBytes());
        mvc.perform(multipart("/api/files/" + fileId + "/versions").file(bobEdit).header("Authorization", bob.bearer()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.currentVersion").value(2));
    }

    // ---------------- Phase 4: Real S3 & Large-File Multipart Upload Engine ----------------

    @Test
    void uploadConfig_returnsConfiguredModeLimitsAndVideoExtensions() throws Exception {
        TestUser alice = registerUser("Alice");
        mvc.perform(get("/api/files/upload-config").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageProvider").value("local"))
                .andExpect(jsonPath("$.uploadMode").value("SERVER_CHUNKED"))
                .andExpect(jsonPath("$.maxProxyUploadBytes").value(1048576L))
                .andExpect(jsonPath("$.maxMultipartFileSizeBytes").value(5368709120L))
                .andExpect(jsonPath("$.allowedExtensions", hasItems("pdf", "zip", "mkv", "mp4", "mov", "avi", "webm")));
    }

    @Test
    void multipartUpload_s3PresignedMode_threeGigabyteVideoLifecycleAndOwnershipChecks() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser bob = registerUser("Bob");

        long threeGb = 3L * 1024L * 1024L * 1024L;
        String expectedSha = FileUtils.sha256Hex("simulated-3gb-video".getBytes(StandardCharsets.UTF_8));

        when(s3Service.getStorageProvider()).thenReturn("s3");
        when(s3Service.getUploadMode()).thenReturn("S3_PRESIGNED");
        when(s3Service.isS3Mode()).thenReturn(true);
        when(s3Service.initiateMultipartUpload(anyString(), org.mockito.ArgumentMatchers.eq("video/x-matroska"))).thenReturn("aws-mp-3gb-1");
        when(s3Service.generatePresignedPartUploadUrl(anyString(), org.mockito.ArgumentMatchers.eq("aws-mp-3gb-1"), org.mockito.ArgumentMatchers.anyInt(), any(Duration.class)))
                .thenAnswer(inv -> "https://bucket.s3.amazonaws.com/part-" + inv.getArgument(2));
        when(s3Service.completeMultipartUpload(anyString(), org.mockito.ArgumentMatchers.eq("aws-mp-3gb-1"), org.mockito.ArgumentMatchers.eq(threeGb), org.mockito.ArgumentMatchers.anyList(), any()))
                .thenReturn(new S3Service.CompletedMultipartResult("s3-ver-3gb", threeGb, expectedSha));

        String initBody = objectMapper.writeValueAsString(Map.of(
                "filename", "movie-4k.mkv",
                "contentType", "",
                "size", threeGb));
        MvcResult initRes = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(initBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.uploadMode").value("S3_PRESIGNED"))
                .andExpect(jsonPath("$.partSizeBytes").value(16L * 1024 * 1024))
                .andExpect(jsonPath("$.totalParts").value(192))
                .andReturn();

        String sessionId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.sessionId");
        int totalParts = ((Number) JsonPath.read(initRes.getResponse().getContentAsString(), "$.totalParts")).intValue();

        // Foreign user cannot fetch part URLs or abort Alice's upload session (returns 404)
        mvc.perform(post("/api/files/multipart/" + sessionId + "/parts")
                        .header("Authorization", bob.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"partNumbers\":[1,2]}"))
                .andExpect(status().isNotFound());

        // Alice fetches part URLs
        mvc.perform(post("/api/files/multipart/" + sessionId + "/parts")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"partNumbers\":[1,2,192]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.urls", hasSize(3)))
                .andExpect(jsonPath("$.urls[0].url").value("https://bucket.s3.amazonaws.com/part-1"));

        // Alice completes all 192 parts
        List<Map<String, Object>> partsPayload = new ArrayList<>();
        for (int p = 1; p <= totalParts; p++) {
            partsPayload.add(Map.of("partNumber", p, "eTag", "\"etag-" + p + "\""));
        }
        String completeJson = objectMapper.writeValueAsString(Map.of("parts", partsPayload));

        mvc.perform(post("/api/files/multipart/" + sessionId + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(completeJson))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.originalName").value("movie-4k.mkv"))
                .andExpect(jsonPath("$.contentType").value("video/x-matroska"))
                .andExpect(jsonPath("$.size").value(threeGb))
                .andExpect(jsonPath("$.checksum").value(expectedSha));

        mvc.perform(get("/api/dashboard").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageUsedBytes").value(threeGb));
    }

    @Test
    void multipartUpload_concurrentQuotaReservation_preventsOversell_andAbortFreesQuota() throws Exception {
        TestUser alice = registerUser("Alice");
        User userEntity = userRepository.findById(alice.id()).orElseThrow();
        long hundredMb = 100L * 1024 * 1024;
        long sixtyMb = 60L * 1024 * 1024;
        userEntity.setStorageQuotaBytes(hundredMb);
        userRepository.save(userEntity);

        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenReturn("local-mp-conc-1", "local-mp-conc-2", "local-mp-conc-3");

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<MvcResult> initCall = () -> {
            ready.countDown();
            go.await();
            String payload = objectMapper.writeValueAsString(Map.of(
                    "filename", "vid-" + UUID.randomUUID() + ".mp4",
                    "contentType", "video/mp4",
                    "size", sixtyMb));
            return mvc.perform(post("/api/files/multipart/init")
                            .header("Authorization", alice.bearer())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andReturn();
        };

        Future<MvcResult> f1 = pool.submit(initCall);
        Future<MvcResult> f2 = pool.submit(initCall);
        ready.await();
        go.countDown();

        MvcResult r1 = f1.get();
        MvcResult r2 = f2.get();
        pool.shutdown();

        int s1 = r1.getResponse().getStatus();
        int s2 = r2.getResponse().getStatus();
        org.junit.jupiter.api.Assertions.assertTrue((s1 == 201 && s2 == 413) || (s1 == 413 && s2 == 201),
                "Expected 1 created and 1 quota rejection, got " + s1 + " and " + s2);

        String winnerJson = (s1 == 201 ? r1 : r2).getResponse().getContentAsString();
        String sessionId = JsonPath.read(winnerJson, "$.sessionId");

        // Aborting the winning session releases the 60 MB reservation immediately
        mvc.perform(delete("/api/files/multipart/" + sessionId).header("Authorization", alice.bearer()))
                .andExpect(status().isOk());

        String retryPayload = objectMapper.writeValueAsString(Map.of(
                "filename", "after-abort.mp4",
                "contentType", "video/mp4",
                "size", sixtyMb));
        mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(retryPayload))
                .andExpect(status().isCreated());
    }

    @Test
    void multipartUpload_localChunkedMode_andNewVersionAndVideosFilterWorkEndToEnd() throws Exception {
        TestUser alice = registerUser("Alice");

        // 1. Videos filter check alongside normal uploads
        uploadTextFile(alice, "notes.txt", uniqueContent());
        byte[] clipBytes = ("fake-webm-bytes-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        MockMultipartFile smallClip = new MockMultipartFile("file", "teaser.webm", "video/webm", clipBytes);
        MvcResult clipRes = mvc.perform(multipart("/api/files/upload").file(smallClip).header("Authorization", alice.bearer()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.contentType").value("video/webm"))
                .andReturn();
        long clipId = ((Number) JsonPath.read(clipRes.getResponse().getContentAsString(), "$.id")).longValue();
        String v1Key = fileRepository.findById(clipId).orElseThrow().getS3Key();

        mvc.perform(get("/api/files").param("type", "videos").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].originalName").value("teaser.webm"));

        // 2. Local server-chunked multipart upload for a 2-part new version (18 MB declared at 16 MB/part = 2 parts)
        long eighteenMb = 18L * 1024 * 1024;
        String newVerSha = FileUtils.sha256Hex(("v2-stream-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
        when(s3Service.initiateMultipartUpload(anyString(), org.mockito.ArgumentMatchers.eq("video/mp4"))).thenReturn("local-mp-v2");
        when(s3Service.uploadLocalMultipartPart(org.mockito.ArgumentMatchers.eq("local-mp-v2"), org.mockito.ArgumentMatchers.eq(1), any()))
                .thenReturn(new S3Service.LocalPartUploadResult("\"m1\"", 16L * 1024 * 1024));
        when(s3Service.uploadLocalMultipartPart(org.mockito.ArgumentMatchers.eq("local-mp-v2"), org.mockito.ArgumentMatchers.eq(2), any()))
                .thenReturn(new S3Service.LocalPartUploadResult("\"m2\"", 2L * 1024 * 1024));
        when(s3Service.completeMultipartUpload(anyString(), org.mockito.ArgumentMatchers.eq("local-mp-v2"), org.mockito.ArgumentMatchers.eq(eighteenMb), org.mockito.ArgumentMatchers.anyList(), any()))
                .thenReturn(new S3Service.CompletedMultipartResult("local-v2-enc", eighteenMb, newVerSha));

        MvcResult verInit = mvc.perform(post("/api/files/" + clipId + "/versions/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "teaser-v2.mp4",
                                "contentType", "video/mp4",
                                "size", eighteenMb))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.uploadMode").value("SERVER_CHUNKED"))
                .andExpect(jsonPath("$.totalParts").value(2))
                .andReturn();

        String sessionId = JsonPath.read(verInit.getResponse().getContentAsString(), "$.sessionId");

        mvc.perform(put("/api/files/multipart/" + sessionId + "/parts/1")
                        .header("Authorization", alice.bearer())
                        .content("chunk-one".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.partNumber").value(1))
                .andExpect(jsonPath("$.eTag").value("\"m1\""));

        mvc.perform(put("/api/files/multipart/" + sessionId + "/parts/2")
                        .header("Authorization", alice.bearer())
                        .content("chunk-two".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.partNumber").value(2))
                .andExpect(jsonPath("$.eTag").value("\"m2\""));

        String completeBody = objectMapper.writeValueAsString(Map.of("parts", List.of(
                Map.of("partNumber", 1, "eTag", "\"m1\""),
                Map.of("partNumber", 2, "eTag", "\"m2\""))));
        mvc.perform(post("/api/files/multipart/" + sessionId + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(completeBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.currentVersion").value(2))
                .andExpect(jsonPath("$.contentType").value("video/mp4"))
                .andExpect(jsonPath("$.size").value(eighteenMb));

        String v2Key = fileRepository.findById(clipId).orElseThrow().getS3Key();
        org.junit.jupiter.api.Assertions.assertNotEquals(v1Key, v2Key);

        mvc.perform(get("/api/files/" + clipId + "/versions").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));
    }

    @Test
    void resumableMultipart_survivesSimulatedReloadPauseListPartsReconciliationUrlRenewalAndIdempotentComplete() throws Exception {
        TestUser alice = registerUser("Alice");
        TestUser bob = registerUser("Bob");

        long totalSize = 40L * 1024 * 1024; // 3 parts at 16 MB partSize (16 + 16 + 8)
        String expectedSha = FileUtils.sha256Hex(("resumable-movie-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));

        when(s3Service.getStorageProvider()).thenReturn("s3");
        when(s3Service.getUploadMode()).thenReturn("S3_PRESIGNED");
        when(s3Service.isS3Mode()).thenReturn(true);
        when(s3Service.initiateMultipartUpload(anyString(), org.mockito.ArgumentMatchers.eq("video/x-matroska")))
                .thenReturn("aws-mp-resume-1");
        when(s3Service.generatePresignedPartUploadUrl(anyString(), org.mockito.ArgumentMatchers.eq("aws-mp-resume-1"), org.mockito.ArgumentMatchers.anyInt(), any(Duration.class)))
                .thenAnswer(inv -> "https://bucket.s3.amazonaws.com/url-" + inv.getArgument(2) + "-" + UUID.randomUUID());

        // 1. Init with fileLastModified
        MvcResult initRes = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "movie-resume.mkv",
                                "contentType", "video/x-matroska",
                                "size", totalSize,
                                "fileLastModified", 1700000001234L))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.totalParts").value(3))
                .andReturn();
        String sessionId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.sessionId");
        String uploadId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.uploadId");
        String objectKey = JsonPath.read(initRes.getResponse().getContentAsString(), "$.objectKey");

        // 2. Confirm part 1 (+ idempotent duplicate confirm)
        mvc.perform(post("/api/files/multipart/" + sessionId + "/parts/1/confirm")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("eTag", "\"p1-etag\"", "sizeBytes", 16L * 1024 * 1024))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.completedParts", hasSize(1)))
                .andExpect(jsonPath("$.missingPartNumbers", contains(2, 3)));

        mvc.perform(post("/api/files/multipart/" + sessionId + "/parts/1/confirm")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("eTag", "\"p1-etag\"", "sizeBytes", 16L * 1024 * 1024))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.completedParts", hasSize(1)));

        // Foreign user cannot access/pause/resume/confirm Alice's session
        mvc.perform(get("/api/files/multipart/" + sessionId).header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/files/multipart/" + sessionId + "/pause").header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/files/multipart/" + sessionId + "/resume").header("Authorization", bob.bearer()))
                .andExpect(status().isNotFound());

        // 3. Explicit Pause -> must NOT abort S3 upload & must still appear in active sessions
        mvc.perform(post("/api/files/multipart/" + sessionId + "/pause").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));
        verify(s3Service, org.mockito.Mockito.never()).abortMultipartUpload(anyString(), anyString());

        // 4. Simulate browser crash after part 2 reached S3 before browser confirmed part 2
        List<S3Service.UploadedPartInfo> s3PartsAtResume = List.of(
                new S3Service.UploadedPartInfo(1, "\"p1-etag\"", 16L * 1024 * 1024),
                new S3Service.UploadedPartInfo(2, "\"p2-etag\"", 16L * 1024 * 1024)
        );
        when(s3Service.listUploadedParts(objectKey, uploadId)).thenReturn(s3PartsAtResume);

        // Simulate reload / dashboard return: active list & resume reconcile S3 ListParts and keep same uploadId/objectKey
        mvc.perform(get("/api/files/multipart/active").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].sessionId").value(sessionId))
                .andExpect(jsonPath("$[0].fileLastModified").value(1700000001234L))
                .andExpect(jsonPath("$[0].completedParts", hasSize(2)))
                .andExpect(jsonPath("$[0].missingPartNumbers", contains(3)));

        mvc.perform(post("/api/files/multipart/" + sessionId + "/resume").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploadId").value(uploadId))
                .andExpect(jsonPath("$.objectKey").value(objectKey))
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.completedParts", hasSize(2)))
                .andExpect(jsonPath("$.missingPartNumbers", contains(3)));

        // 5. Regenerate missing URL for part 3 only (replaces expired presigned URLs)
        mvc.perform(post("/api/files/multipart/" + sessionId + "/parts")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"partNumbers\":[3]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.urls", hasSize(1)))
                .andExpect(jsonPath("$.urls[0].partNumber").value(3));

        // Now S3 holds all 3 parts
        when(s3Service.listUploadedParts(objectKey, uploadId)).thenReturn(List.of(
                new S3Service.UploadedPartInfo(1, "\"p1-etag\"", 16L * 1024 * 1024),
                new S3Service.UploadedPartInfo(2, "\"p2-etag\"", 16L * 1024 * 1024),
                new S3Service.UploadedPartInfo(3, "\"p3-etag\"", 8L * 1024 * 1024)
        ));
        when(s3Service.completeMultipartUpload(
                org.mockito.ArgumentMatchers.eq(objectKey),
                org.mockito.ArgumentMatchers.eq(uploadId),
                org.mockito.ArgumentMatchers.eq(totalSize),
                org.mockito.ArgumentMatchers.anyList(),
                any()))
                .thenReturn(new S3Service.CompletedMultipartResult("ver-resumed", totalSize, expectedSha));

        // Tampered ETag rejected against authoritative S3 ListParts!
        String badCompleteBody = objectMapper.writeValueAsString(Map.of("parts", List.of(
                Map.of("partNumber", 1, "eTag", "\"p1-etag\""),
                Map.of("partNumber", 2, "eTag", "\"wrong-etag\""),
                Map.of("partNumber", 3, "eTag", "\"p3-etag\""))));
        mvc.perform(post("/api/files/multipart/" + sessionId + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badCompleteBody))
                .andExpect(status().isBadRequest());

        // Authoritative server-driven completion + idempotent second call
        MvcResult comp1 = mvc.perform(post("/api/files/multipart/" + sessionId + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.originalName").value("movie-resume.mkv"))
                .andExpect(jsonPath("$.checksum").value(expectedSha))
                .andReturn();
        long completedFileId = ((Number) JsonPath.read(comp1.getResponse().getContentAsString(), "$.id")).longValue();

        mvc.perform(post("/api/files/multipart/" + sessionId + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(completedFileId))
                .andExpect(jsonPath("$.checksum").value(expectedSha));
    }

    @Test
    void resumableMultipart_pausedSessionPreservesQuotaReservationUntilExplicitCancel() throws Exception {
        TestUser alice = registerUser("Alice");
        User userEntity = userRepository.findById(alice.id()).orElseThrow();
        userEntity.setStorageQuotaBytes(100L * 1024 * 1024);
        userRepository.save(userEntity);

        long sixtyMb = 60L * 1024 * 1024;
        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenReturn("up-q1", "up-q2");

        MvcResult initRes = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "paused-video.mp4",
                                "contentType", "video/mp4",
                                "size", sixtyMb))))
                .andExpect(status().isCreated())
                .andReturn();
        String sessionId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.sessionId");

        // Pausing must NOT free the 60 MB quota reservation
        mvc.perform(post("/api/files/multipart/" + sessionId + "/pause").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));

        mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "blocked-second.mp4",
                                "contentType", "video/mp4",
                                "size", sixtyMb))))
                .andExpect(status().isPayloadTooLarge());

        // Cancelling explicitly aborts S3 and frees the 60 MB quota
        mvc.perform(delete("/api/files/multipart/" + sessionId).header("Authorization", alice.bearer()))
                .andExpect(status().isOk());

        mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "allowed-after-cancel.mp4",
                                "contentType", "video/mp4",
                                "size", sixtyMb))))
                .andExpect(status().isCreated());
    }

    @Test
    void phase4e_asyncFinalizeAndNavigationPolling_createsFileVersionActivityAndUpdatesDashboard() throws Exception {
        TestUser alice = registerUser("Alice");
        long totalSize = 18L * 1024 * 1024;
        String payloadSha = FileUtils.sha256Hex("async-finalize-movie".getBytes(StandardCharsets.UTF_8));
        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenReturn("up-async-1");
        when(s3Service.generatePresignedPartUploadUrl(anyString(), anyString(), org.mockito.ArgumentMatchers.anyInt(), any()))
                .thenReturn("https://filesphere-test.s3.amazonaws.com/presigned");

        MvcResult initRes = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "nav-surviving-movie.mkv",
                                "contentType", "video/x-matroska",
                                "size", totalSize))))
                .andExpect(status().isCreated())
                .andReturn();
        String sessionId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.sessionId");
        String objectKey = JsonPath.read(initRes.getResponse().getContentAsString(), "$.objectKey");

        when(s3Service.listUploadedParts(objectKey, "up-async-1")).thenReturn(List.of(
                new S3Service.UploadedPartInfo(1, "\"e1\"", 16L * 1024 * 1024),
                new S3Service.UploadedPartInfo(2, "\"e2\"", 2L * 1024 * 1024)));
        when(s3Service.completeMultipartUpload(
                org.mockito.ArgumentMatchers.eq(objectKey),
                org.mockito.ArgumentMatchers.eq("up-async-1"),
                org.mockito.ArgumentMatchers.eq(totalSize),
                org.mockito.ArgumentMatchers.anyList(),
                any()))
                .thenAnswer(inv -> {
                    Thread.sleep(200);
                    return new S3Service.CompletedMultipartResult("ver-async-1", "\"etag-async\"", totalSize, payloadSha);
                });

        // Browser initiates async finalization and simulates immediate page navigation (never waiting for /complete response)
        mvc.perform(post("/api/files/multipart/" + sessionId + "/finalize")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(result -> {
                    int st = result.getResponse().getStatus();
                    org.junit.jupiter.api.Assertions.assertTrue(st == 202 || st == 200);
                });

        // New page polls status API until backend persistence commits COMPLETED + completedFileId
        Long completedFileId = null;
        for (int i = 0; i < 40; i++) {
            MvcResult stRes = mvc.perform(get("/api/files/multipart/" + sessionId)
                            .header("Authorization", alice.bearer()))
                    .andExpect(status().isOk())
                    .andReturn();
            String status = JsonPath.read(stRes.getResponse().getContentAsString(), "$.status");
            if ("COMPLETED".equals(status)) {
                completedFileId = ((Number) JsonPath.read(stRes.getResponse().getContentAsString(), "$.completedFileId")).longValue();
                break;
            }
            Thread.sleep(100);
        }
        org.junit.jupiter.api.Assertions.assertNotNull(completedFileId, "Async finalization should complete cleanly in background");

        // Database is authoritative source: My Files, Dashboard stats, FileVersion, and Activity reflect completed file
        mvc.perform(get("/api/files").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(completedFileId))
                .andExpect(jsonPath("$[0].checksum").value(payloadSha));

        mvc.perform(get("/api/dashboard").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalFiles").value(1))
                .andExpect(jsonPath("$.storageUsedBytes").value(totalSize));

        mvc.perform(get("/api/activity").header("Authorization", alice.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].action").value("UPLOAD"))
                .andExpect(jsonPath("$[0].description", containsString("nav-surviving-movie.mkv")));

        org.junit.jupiter.api.Assertions.assertEquals(1,
                fileVersionRepository.findByFileIdOrderByVersionNumberDesc(completedFileId).size());
        org.junit.jupiter.api.Assertions.assertEquals(0L,
                sessionRepository.sumActiveReservedBytesByOwner(alice.id(), LocalDateTime.now()));
    }

    @Test
    void phase4e_lostResponseOrDbFailureAfterS3Complete_recoversCleanlyViaSchedulerWithoutDuplicatesAndReleasesQuotaOnce() throws Exception {
        TestUser alice = registerUser("Alice");
        long totalSize = 18L * 1024 * 1024;
        String payloadSha = FileUtils.sha256Hex("post-s3-db-recovery".getBytes(StandardCharsets.UTF_8));
        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenReturn("up-crash-rec");

        MvcResult initRes = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "crash-after-s3.mkv",
                                "contentType", "video/x-matroska",
                                "size", totalSize))))
                .andExpect(status().isCreated())
                .andReturn();
        String sessionId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.sessionId");
        String objectKey = JsonPath.read(initRes.getResponse().getContentAsString(), "$.objectKey");

        when(s3Service.listUploadedParts(objectKey, "up-crash-rec")).thenReturn(List.of(
                new S3Service.UploadedPartInfo(1, "\"c1\"", 16L * 1024 * 1024),
                new S3Service.UploadedPartInfo(2, "\"c2\"", 2L * 1024 * 1024)));

        // Simulate transient failure right after S3 completes (first verification/save attempt)
        when(s3Service.completeMultipartUpload(
                org.mockito.ArgumentMatchers.eq(objectKey),
                org.mockito.ArgumentMatchers.eq("up-crash-rec"),
                org.mockito.ArgumentMatchers.eq(totalSize),
                org.mockito.ArgumentMatchers.anyList(),
                any()))
                .thenThrow(new com.filesphere.exception.StorageException("Simulated transient glitch during verify read"));

        mvc.perform(post("/api/files/multipart/" + sessionId + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadGateway());

        MultipartUploadSession retryable = sessionRepository.findBySessionIdAndOwnerId(sessionId, alice.id()).orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals(MultipartUploadStatus.FAILED_RETRYABLE, retryable.getStatus());
        org.junit.jupiter.api.Assertions.assertTrue(retryable.isReservedBytesActive());

        // Now S3 already assembled object (completed S3 object exists via HeadObject); client lost HTTP response
        retryable.setStatus(MultipartUploadStatus.COMPLETING);
        retryable.setFinalizationStartedAt(LocalDateTime.now().minusMinutes(5));
        sessionRepository.saveAndFlush(retryable);

        when(s3Service.inspectObjectMetadata(objectKey)).thenReturn(java.util.Optional.of(
                new S3Service.ObjectInspectionResult(objectKey, totalSize, "\"etag-crash\"", "ver-crash", "video/x-matroska", true, Instant.now(), "AES256")));
        when(s3Service.verifyCompletedMultipartObject(objectKey, totalSize, null, false))
                .thenReturn(new S3Service.CompletedMultipartResult("ver-crash", "\"etag-crash\"", totalSize, payloadSha));

        // Scheduled recovery runs!
        recoveryScheduler.recoverInterruptedFinalizations();

        com.filesphere.entity.File savedFile = fileRepository.findByS3Key(objectKey).orElseThrow();
        MultipartUploadSession recovered = sessionRepository.findBySessionIdAndOwnerId(sessionId, alice.id()).orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals(MultipartUploadStatus.COMPLETED, recovered.getStatus());
        org.junit.jupiter.api.Assertions.assertEquals(savedFile.getId(), recovered.getCompletedFileId());
        org.junit.jupiter.api.Assertions.assertFalse(recovered.isReservedBytesActive());
        org.junit.jupiter.api.Assertions.assertEquals(0L,
                sessionRepository.sumActiveReservedBytesByOwner(alice.id(), LocalDateTime.now()));

        // Re-running completion + scheduler again produces ZERO duplicate Files, FileVersions, or ActivityLogs!
        mvc.perform(post("/api/files/multipart/" + sessionId + "/complete")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(savedFile.getId()));
        recoveryScheduler.recoverInterruptedFinalizations();

        org.junit.jupiter.api.Assertions.assertEquals(1,
                fileRepository.findByOwnerIdAndDeletedFalse(alice.id()).size());
        org.junit.jupiter.api.Assertions.assertEquals(1,
                fileVersionRepository.findByFileIdOrderByVersionNumberDesc(savedFile.getId()).size());
        long uploadLogs = activityLogRepository.findByUserIdOrderByCreatedAtDesc(
                        alice.id(), org.springframework.data.domain.PageRequest.of(0, 20))
                .stream().filter(a -> a.getAction() == ActivityAction.UPLOAD).count();
        org.junit.jupiter.api.Assertions.assertEquals(1L, uploadLogs);
        verify(s3Service, org.mockito.Mockito.never()).deleteObject(objectKey);
    }

    @Test
    void phase4e_concurrentFinalizationCalls_neverDuplicateFileOrVersionRecords() throws Exception {
        TestUser alice = registerUser("Alice");
        long totalSize = 18L * 1024 * 1024;
        String payloadSha = FileUtils.sha256Hex("concurrent-complete-movie".getBytes(StandardCharsets.UTF_8));
        when(s3Service.initiateMultipartUpload(anyString(), anyString())).thenReturn("up-conc-fin");

        MvcResult initRes = mvc.perform(post("/api/files/multipart/init")
                        .header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "filename", "concurrent-final.mp4",
                                "contentType", "video/mp4",
                                "size", totalSize))))
                .andExpect(status().isCreated())
                .andReturn();
        String sessionId = JsonPath.read(initRes.getResponse().getContentAsString(), "$.sessionId");
        String objectKey = JsonPath.read(initRes.getResponse().getContentAsString(), "$.objectKey");

        when(s3Service.listUploadedParts(objectKey, "up-conc-fin")).thenReturn(List.of(
                new S3Service.UploadedPartInfo(1, "\"k1\"", 16L * 1024 * 1024),
                new S3Service.UploadedPartInfo(2, "\"k2\"", 2L * 1024 * 1024)));
        when(s3Service.completeMultipartUpload(
                org.mockito.ArgumentMatchers.eq(objectKey),
                org.mockito.ArgumentMatchers.eq("up-conc-fin"),
                org.mockito.ArgumentMatchers.eq(totalSize),
                org.mockito.ArgumentMatchers.anyList(),
                any()))
                .thenReturn(new S3Service.CompletedMultipartResult("ver-conc", "\"etag-conc\"", totalSize, payloadSha));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Long>> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            tasks.add(() -> {
                ready.countDown();
                start.await();
                MvcResult res = mvc.perform(post("/api/files/multipart/" + sessionId + "/complete")
                                .header("Authorization", alice.bearer())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                        .andExpect(status().isCreated())
                        .andReturn();
                return ((Number) JsonPath.read(res.getResponse().getContentAsString(), "$.id")).longValue();
            });
        }
        List<Future<Long>> futures = new ArrayList<>();
        for (Callable<Long> t : tasks) {
            futures.add(pool.submit(t));
        }
        ready.await();
        start.countDown();

        List<Long> returnedIds = new ArrayList<>();
        for (Future<Long> f : futures) {
            returnedIds.add(f.get());
        }
        pool.shutdown();

        long firstId = returnedIds.get(0);
        for (Long id : returnedIds) {
            org.junit.jupiter.api.Assertions.assertEquals(firstId, id);
        }
        org.junit.jupiter.api.Assertions.assertEquals(1, fileRepository.findByOwnerIdAndDeletedFalse(alice.id()).size());
        org.junit.jupiter.api.Assertions.assertEquals(1, fileVersionRepository.findByFileIdOrderByVersionNumberDesc(firstId).size());
        org.junit.jupiter.api.Assertions.assertEquals(1L,
                activityLogRepository.findByUserIdOrderByCreatedAtDesc(
                        alice.id(), org.springframework.data.domain.PageRequest.of(0, 20))
                        .stream().filter(a -> a.getAction() == ActivityAction.UPLOAD).count());
    }
}