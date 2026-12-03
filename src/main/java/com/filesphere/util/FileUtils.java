package com.filesphere.util;

import com.filesphere.exception.InvalidRequestException;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class FileUtils {

    private static final int STREAM_BUFFER_SIZE = 64 * 1024;

    private static final Set<String> DANGEROUS_CONTENT_TYPES = Set.of(
            "text/html",
            "application/xhtml+xml",
            "image/svg+xml",
            "application/javascript",
            "text/javascript",
            "application/x-javascript",
            "application/x-msdownload",
            "application/x-dosexec",
            "application/x-executable",
            "application/x-sh",
            "application/x-shellscript",
            "application/x-bat"
    );

    private static final Map<String, String> CANONICAL_MIME_BY_EXT = Map.ofEntries(
            Map.entry("pdf", "application/pdf"),
            Map.entry("doc", "application/msword"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("txt", "text/plain"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("png", "image/png"),
            Map.entry("zip", "application/zip"),
            Map.entry("mkv", "video/x-matroska"),
            Map.entry("mp4", "video/mp4"),
            Map.entry("mov", "video/quicktime"),
            Map.entry("avi", "video/x-msvideo"),
            Map.entry("webm", "video/webm")
    );

    private static final Map<String, Set<String>> ALLOWED_DECLARED_MIMES = Map.ofEntries(
            Map.entry("pdf", Set.of("application/pdf")),
            Map.entry("doc", Set.of("application/msword")),
            Map.entry("docx", Set.of("application/vnd.openxmlformats-officedocument.wordprocessingml.document")),
            Map.entry("txt", Set.of("text/plain")),
            Map.entry("jpg", Set.of("image/jpeg", "image/jpg")),
            Map.entry("jpeg", Set.of("image/jpeg", "image/jpg")),
            Map.entry("png", Set.of("image/png")),
            Map.entry("zip", Set.of("application/zip", "application/x-zip-compressed", "multipart/x-zip")),
            Map.entry("mkv", Set.of("video/x-matroska", "video/matroska", "application/x-matroska")),
            Map.entry("mp4", Set.of("video/mp4", "application/mp4")),
            Map.entry("mov", Set.of("video/quicktime")),
            Map.entry("avi", Set.of("video/x-msvideo", "video/avi", "video/msvideo")),
            Map.entry("webm", Set.of("video/webm"))
    );

    private FileUtils() {
    }

    /**
     * Removes anything that isn't a letter, digit, dot, dash, or underscore
     * so client-supplied filenames cannot traverse paths in storage keys.
     */
    public static String sanitizeFilename(String originalName) {
        if (originalName == null || originalName.isBlank()) {
            return "file";
        }
        String cleaned = originalName.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        if (cleaned.length() > 150) {
            cleaned = cleaned.substring(cleaned.length() - 150);
        }
        return cleaned;
    }

    /**
     * Builds a unique immutable storage key:
     *   users/{ownerId}/folders/{folderId|root}/{uuid}-{safeFileName}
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

    /** Computes a SHA-256 hex digest of an in-memory byte array. */
    public static String sha256Hex(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(content);
            return toHex(hashBytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    /** Computes a SHA-256 hex digest incrementally using a fixed 64 KB buffer. */
    public static String sha256Hex(InputStream stream) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[STREAM_BUFFER_SIZE];
            int read;
            while ((read = stream.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return toHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    private static String toHex(byte[] hashBytes) {
        StringBuilder sb = new StringBuilder(hashBytes.length * 2);
        for (byte b : hashBytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** Cleans a user-facing filename by stripping paths and control characters. */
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

    /**
     * Validates and derives a safe MIME content type from both the filename extension
     * and the client-supplied Content-Type header instead of trusting the browser blindly.
     */
    public static String resolveSafeContentType(String originalFilename, String declaredContentType) {
        String ext = extractExtension(originalFilename);
        String normalized = normalizeContentType(declaredContentType);
        String baseMime = null;
        if (normalized != null) {
            int semi = normalized.indexOf(';');
            baseMime = (semi >= 0 ? normalized.substring(0, semi) : normalized).trim().toLowerCase();
            if (DANGEROUS_CONTENT_TYPES.contains(baseMime)) {
                throw new InvalidRequestException("Content type '" + baseMime + "' is not allowed.");
            }
        }

        String canonical = CANONICAL_MIME_BY_EXT.get(ext);
        if (baseMime == null || baseMime.isEmpty() || "application/octet-stream".equals(baseMime)) {
            return canonical != null ? canonical : "application/octet-stream";
        }

        Set<String> expectedForExt = ALLOWED_DECLARED_MIMES.get(ext);
        if (expectedForExt != null && expectedForExt.contains(baseMime)) {
            return normalizeContentType(baseMime);
        }

        // Do not persist spoofed or mismatched MIME labels (e.g. image/png on a .pdf).
        if (canonical != null) {
            return canonical;
        }
        return normalizeContentType(baseMime);
    }

    /** Generates a long, random, URL-safe token for public share links. */
    public static String generateShareToken() {
        return UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
    }
}
