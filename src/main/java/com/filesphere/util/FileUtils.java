package com.filesphere.util;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

public final class FileUtils {

    private FileUtils() {
    }

    /**
     * Removes anything that isn't a letter, digit, dot, dash, or underscore.
     * This stops a malicious filename like "../../etc/passwd" or
     * "myfile\"; DROP TABLE" from ever reaching S3 as a raw object key.
     * We NEVER trust a client-supplied filename directly as an S3 key.
     */
    public static String sanitizeFilename(String originalName) {
        if (originalName == null || originalName.isBlank()) {
            return "file";
        }
        String cleaned = originalName.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        // Keep it a reasonable length so combined with the folder path
        // structure we still stay well under S3's 1024-byte key limit.
        if (cleaned.length() > 150) {
            cleaned = cleaned.substring(cleaned.length() - 150);
        }
        return cleaned;
    }

    /**
     * Builds the S3 object key, e.g.:
     *   users/14/folders/root/9f8c1b2a-4b7a-4e3d-Resume.pdf
     * The random UUID prefix guarantees uniqueness even if two files have
     * the exact same sanitized name.
     */
    public static String buildS3Key(Long ownerId, Long folderId, String safeFileName) {
        String folderPart = (folderId != null) ? String.valueOf(folderId) : "root";
        return "users/" + ownerId + "/folders/" + folderPart + "/" + UUID.randomUUID() + "-" + safeFileName;
    }

    public static String extractExtension(String filename) {
        if (filename == null || !filename.contains(".")) {
            return "";
        }
        return filename.substring(filename.lastIndexOf('.') + 1).toLowerCase();
    }

    /** Computes a SHA-256 hash of the given bytes, returned as a 64-character hex string. */
    public static String sha256Hex(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(content);
            StringBuilder sb = new StringBuilder();
            for (byte b : hashBytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is always available on any standard JVM, so this
            // branch should never actually run.
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    /**
     * The name a user SEES for a file. Browsers sometimes send a full path
     * ("C:\fakepath\resume.pdf"), and a name may contain control characters,
     * so we keep only the last path segment and strip control characters.
     */
    public static String cleanDisplayName(String originalName) {
        if (originalName == null) {
            return "file";
        }
        String name = originalName;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("\\p{Cntrl}", "").trim();
        if (name.isEmpty()) {
            return "file";
        }
        if (name.length() > 255) {
            name = name.substring(name.length() - 255);
        }
        return name;
    }

    /** Trims a MIME content type to fit the database column and maps blanks to null. */
    public static String normalizeContentType(String contentType) {
        if (contentType == null) {
            return null;
        }
        String trimmed = contentType.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > 150 ? trimmed.substring(0, 150) : trimmed;
    }

    /** Generates a long, random, URL-safe token for public share links. */
    public static String generateShareToken() {
        return UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
    }
}
