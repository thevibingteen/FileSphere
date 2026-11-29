package com.filesphere.integration;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayInputStream;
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

    @BeforeEach
    void stubS3() {
        when(s3Service.uploadObject(anyString(), any(byte[].class), any())).thenReturn("fake-s3-version-id");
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
        verify(s3Service).deleteObject(anyString());
        mvc.perform(get("/api/files/trash").header("Authorization", a)).andExpect(jsonPath("$", hasSize(0)));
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
    void shareLink_redirectsToPresignedUrl_andStopsWorkingAfterRevoke() throws Exception {
        TestUser alice = registerUser("Alice");
        long id = uploadTextFile(alice, "link.txt", uniqueContent());
        when(s3Service.generatePresignedDownloadUrl(anyString(), any(), anyString()))
                .thenReturn("https://example.invalid/presigned-url");

        MvcResult res = mvc.perform(post("/api/files/" + id + "/share").header("Authorization", alice.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shareType\":\"LINK\",\"expiryMinutes\":60}"))
                .andExpect(status().isCreated())
                .andReturn();
        String json = res.getResponse().getContentAsString();
        String token = JsonPath.read(json, "$.shareToken");
        long shareId = ((Number) JsonPath.read(json, "$.id")).longValue();

        // No login needed to open the link.
        mvc.perform(get("/api/shared/links/" + token))
                .andExpect(status().isFound())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("Location", "https://example.invalid/presigned-url"));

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
}
