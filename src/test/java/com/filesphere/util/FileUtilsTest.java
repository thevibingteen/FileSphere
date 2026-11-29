package com.filesphere.util;

import com.filesphere.exception.InvalidRequestException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** Pure unit tests: no Spring, no database, no AWS. They run in milliseconds. */
class FileUtilsTest {

    // ---------- sanitizeFilename ----------

    @Test
    void sanitize_removesPathTraversalCharacters() {
        String result = FileUtils.sanitizeFilename("../../etc/passwd");
        assertFalse(result.contains("/"));
        assertFalse(result.contains("\\"));
    }

    @Test
    void sanitize_replacesSpacesAndBracketsWithUnderscore() {
        assertEquals("my_resume__final_.pdf", FileUtils.sanitizeFilename("my resume (final).pdf"));
    }

    @Test
    void sanitize_nullOrBlankGivesDefaultName() {
        assertEquals("file", FileUtils.sanitizeFilename(null));
        assertEquals("file", FileUtils.sanitizeFilename("   "));
    }

    @Test
    void sanitize_limitsLength() {
        String longName = "a".repeat(400) + ".pdf";
        assertEquals(150, FileUtils.sanitizeFilename(longName).length());
    }

    // ---------- buildS3Key ----------

    @Test
    void buildKey_rootFolderLayout() {
        String key = FileUtils.buildS3Key(5L, null, "a.pdf");
        assertTrue(key.startsWith("users/5/folders/root/"));
        assertTrue(key.endsWith("-a.pdf"));
    }

    @Test
    void buildKey_specificFolderLayout() {
        assertTrue(FileUtils.buildS3Key(5L, 9L, "a.pdf").startsWith("users/5/folders/9/"));
    }

    @Test
    void buildKey_isUniqueEvenForSameName() {
        assertNotEquals(FileUtils.buildS3Key(5L, null, "a.pdf"), FileUtils.buildS3Key(5L, null, "a.pdf"));
    }

    // ---------- extractExtension ----------

    @Test
    void extension_isLowercased() {
        assertEquals("pdf", FileUtils.extractExtension("Report.PDF"));
    }

    @Test
    void extension_missingGivesEmptyString() {
        assertEquals("", FileUtils.extractExtension("noextension"));
        assertEquals("", FileUtils.extractExtension(null));
    }

    @Test
    void extension_usesLastDot() {
        assertEquals("zip", FileUtils.extractExtension("backup.tar.zip"));
    }

    // ---------- sha256Hex (duplicate detection) ----------

    @Test
    void sha256_matchesKnownTestVector() {
        // Well-known SHA-256 value for the ASCII text "abc"
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                FileUtils.sha256Hex("abc".getBytes()));
    }

    @Test
    void sha256_sameContentSameHash_differentContentDifferentHash() {
        String h1 = FileUtils.sha256Hex("hello".getBytes());
        String h2 = FileUtils.sha256Hex("hello".getBytes());
        String h3 = FileUtils.sha256Hex("hellO".getBytes());
        assertEquals(h1, h2);
        assertNotEquals(h1, h3);
        assertEquals(64, h1.length());
    }

    // ---------- cleanDisplayName ----------

    @Test
    void displayName_stripsWindowsFakePath() {
        assertEquals("resume.pdf", FileUtils.cleanDisplayName("C:\\fakepath\\resume.pdf"));
    }

    @Test
    void displayName_stripsUnixPath() {
        assertEquals("c.txt", FileUtils.cleanDisplayName("a/b/c.txt"));
    }

    @Test
    void displayName_nullGivesDefault() {
        assertEquals("file", FileUtils.cleanDisplayName(null));
    }

    // ---------- generateShareToken ----------

    @Test
    void shareToken_isLongAndUnique() {
        String t1 = FileUtils.generateShareToken();
        String t2 = FileUtils.generateShareToken();
        assertEquals(64, t1.length());
        assertNotEquals(t1, t2);
    }

    @Test
    void normalizeContentType_trimsHandlesBlankAndTruncatesAt150() {
        org.junit.jupiter.api.Assertions.assertNull(FileUtils.normalizeContentType(null));
        org.junit.jupiter.api.Assertions.assertNull(FileUtils.normalizeContentType("   "));
        assertEquals("application/pdf", FileUtils.normalizeContentType("  application/pdf  "));

        String oversized = "a".repeat(200);
        String normalized = FileUtils.normalizeContentType(oversized);
        assertEquals(150, normalized.length());
        assertEquals("a".repeat(150), normalized);
    }

    @Test
    void sha256Stream_matchesByteArrayVectorAndEmptyStream() throws Exception {
        String abcHash = FileUtils.sha256Hex(new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", abcHash);
        String emptyHash = FileUtils.sha256Hex(new ByteArrayInputStream(new byte[0]));
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", emptyHash);
    }

    @Test
    void resolveSafeContentType_sanitizesVideosCanonicalizesAndBlocksDangerousMimes() {
        assertEquals("video/x-matroska", FileUtils.resolveSafeContentType("movie.mkv", ""));
        assertEquals("video/x-matroska", FileUtils.resolveSafeContentType("movie.mkv", "application/octet-stream"));
        assertEquals("video/mp4", FileUtils.resolveSafeContentType("clip.mp4", "video/mp4"));
        assertEquals("application/pdf", FileUtils.resolveSafeContentType("doc.pdf", "image/png"));
        assertEquals("application/pdf", FileUtils.resolveSafeContentType("doc.pdf", "application/pdf; charset=utf-8"));
        assertThrows(InvalidRequestException.class, () ->
                FileUtils.resolveSafeContentType("evil.txt", "text/html"));
        assertThrows(InvalidRequestException.class, () ->
                FileUtils.resolveSafeContentType("evil.png", "image/svg+xml"));
        assertThrows(InvalidRequestException.class, () ->
                FileUtils.resolveSafeContentType("evil.zip", "application/javascript"));
    }
}
