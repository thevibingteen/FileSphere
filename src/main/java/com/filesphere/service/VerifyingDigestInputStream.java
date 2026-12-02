package com.filesphere.service;

import com.filesphere.entity.IntegrityFailureReason;
import com.filesphere.exception.IntegrityViolationException;

import javax.crypto.AEADBadTagException;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Streaming SHA-256 verification wrapper that hashes bytes in O(1) memory while
 * transferring directly from storage without loading whole objects into memory.
 *
 * <p>Lifecycle guarantees:
 * <ul>
 *   <li>Only clean completion at EOF ({@code -1}) triggers {@link VerificationCallback#onVerified}.</li>
 *   <li>Checksum or byte-count mismatch at EOF triggers {@link VerificationCallback#onCorrupted}
 *       and raises {@link IntegrityViolationException}.</li>
 *   <li>Early stream closure before EOF triggers {@link VerificationCallback#onIncompleteStream}
 *       so aborted transfers never record false {@code VERIFIED} or false {@code CORRUPTED} states.</li>
 *   <li>Storage read / AEAD decryption failures trigger {@link VerificationCallback#onStorageReadFailure}.</li>
 * </ul>
 */
public class VerifyingDigestInputStream extends InputStream {

    public interface VerificationCallback {
        void onVerified(String computedChecksum, long bytesRead);

        void onCorrupted(IntegrityFailureReason reason,
                         String expectedChecksum,
                         String computedChecksum,
                         Long expectedSizeBytes,
                         long actualBytesRead,
                         String detail);

        void onIncompleteStream(long bytesRead, Long expectedSizeBytes);

        void onStorageReadFailure(IntegrityFailureReason reason,
                                  long bytesRead,
                                  Long expectedSizeBytes,
                                  String detail);

        default void onLegacyChecksumUnavailable(String computedChecksum, long bytesRead) {
        }
    }

    private static final HexFormat HEX = HexFormat.of();

    private final InputStream delegate;
    private final Long fileId;
    private final Long checkpointId;
    private final String expectedChecksum;
    private final Long expectedSizeBytes;
    private final VerificationCallback callback;
    private final MessageDigest digest;

    private long bytesRead = 0L;
    private boolean finalized = false;
    private boolean closed = false;

    public VerifyingDigestInputStream(InputStream delegate,
                                      Long fileId,
                                      Long checkpointId,
                                      String expectedChecksum,
                                      Long expectedSizeBytes,
                                      VerificationCallback callback) {
        if (delegate == null) {
            throw new IllegalArgumentException("delegate stream must not be null");
        }
        this.delegate = delegate;
        this.fileId = fileId;
        this.checkpointId = checkpointId;
        this.expectedChecksum = normalizeSha256(expectedChecksum);
        this.expectedSizeBytes = expectedSizeBytes;
        this.callback = callback;
        try {
            this.digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
        }
    }

    public static boolean isValidSha256Hex(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        if (trimmed.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char c = trimmed.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeSha256(String value) {
        return isValidSha256Hex(value) ? value.trim().toLowerCase(Locale.ROOT) : null;
    }

    @Override
    public int read() throws IOException {
        try {
            int b = delegate.read();
            if (b >= 0) {
                digest.update((byte) b);
                bytesRead++;
            } else {
                handleEof();
            }
            return b;
        } catch (IOException ex) {
            handleReadFailure(ex);
            throw ex;
        }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        try {
            int count = delegate.read(b, off, len);
            if (count > 0) {
                digest.update(b, off, count);
                bytesRead += count;
            } else if (count < 0) {
                handleEof();
            }
            return count;
        } catch (IOException ex) {
            handleReadFailure(ex);
            throw ex;
        }
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            try {
                delegate.close();
            } catch (IOException closeEx) {
                handleReadFailure(closeEx);
                throw closeEx;
            } finally {
                if (!finalized) {
                    finalized = true;
                    if (callback != null) {
                        callback.onIncompleteStream(bytesRead, expectedSizeBytes);
                    }
                }
            }
        }
    }

    private void handleEof() {
        if (finalized) {
            return;
        }
        finalized = true;
        String computed = HEX.formatHex(digest.digest());

        if (expectedChecksum == null) {
            if (callback != null) {
                callback.onLegacyChecksumUnavailable(computed, bytesRead);
            }
            return;
        }

        if (expectedSizeBytes != null && expectedSizeBytes >= 0 && bytesRead != expectedSizeBytes) {
            String detail = "Size mismatch during streaming verification: expected "
                    + expectedSizeBytes + " bytes, read " + bytesRead + " bytes.";
            if (callback != null) {
                callback.onCorrupted(IntegrityFailureReason.SIZE_MISMATCH, expectedChecksum,
                        computed, expectedSizeBytes, bytesRead, detail);
            }
            throw IntegrityViolationException.corrupted(
                    detail,
                    IntegrityFailureReason.SIZE_MISMATCH,
                    fileId,
                    checkpointId,
                    expectedChecksum,
                    computed);
        }

        if (!computed.equals(expectedChecksum)) {
            String detail = "SHA-256 checksum mismatch detected during streaming verification.";
            if (callback != null) {
                callback.onCorrupted(IntegrityFailureReason.CHECKSUM_MISMATCH, expectedChecksum,
                        computed, expectedSizeBytes, bytesRead, detail);
            }
            throw IntegrityViolationException.corrupted(
                    detail,
                    IntegrityFailureReason.CHECKSUM_MISMATCH,
                    fileId,
                    checkpointId,
                    expectedChecksum,
                    computed);
        }

        if (callback != null) {
            callback.onVerified(computed, bytesRead);
        }
    }

    private void handleReadFailure(Throwable ex) {
        if (finalized) {
            return;
        }
        finalized = true;
        boolean aeadMismatch = hasCause(ex, AEADBadTagException.class);
        IntegrityFailureReason reason = aeadMismatch
                ? IntegrityFailureReason.CHECKSUM_MISMATCH
                : IntegrityFailureReason.STORAGE_READ_FAILURE;
        String detail = aeadMismatch
                ? "Encrypted storage authentication tag mismatch (object tampering or corruption detected)."
                : "Storage read error after " + bytesRead + " byte(s): " + ex.getMessage();
        if (callback != null) {
            if (aeadMismatch) {
                callback.onCorrupted(reason, expectedChecksum, null, expectedSizeBytes, bytesRead, detail);
            } else {
                callback.onStorageReadFailure(reason, bytesRead, expectedSizeBytes, detail);
            }
        }
    }

    private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
        Throwable cursor = t;
        int depth = 0;
        while (cursor != null && depth < 12) {
            if (type.isInstance(cursor)) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    public long getBytesRead() {
        return bytesRead;
    }
}
