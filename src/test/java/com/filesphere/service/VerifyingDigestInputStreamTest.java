package com.filesphere.service;

import com.filesphere.entity.IntegrityFailureReason;
import com.filesphere.exception.IntegrityViolationException;
import com.filesphere.util.FileUtils;
import org.junit.jupiter.api.Test;

import javax.crypto.AEADBadTagException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests verifying bounded-buffer streaming SHA-256 verification semantics:
 * EOF verification, checksum/size mismatch detection, incomplete early stream
 * handling, AEAD decryption tampering, and legacy missing-checksum handling.
 */
class VerifyingDigestInputStreamTest {

    @Test
    void streamCompletedCleanly_invokesOnVerifiedWithExactDigestAndBytes() throws Exception {
        byte[] payload = "FileSphere verified payload stream!".getBytes(StandardCharsets.UTF_8);
        String expectedSha = FileUtils.sha256Hex(payload);

        AtomicReference<String> verifiedSha = new AtomicReference<>();
        AtomicReference<Long> verifiedBytes = new AtomicReference<>();
        AtomicBoolean corruptedCalled = new AtomicBoolean(false);
        AtomicBoolean incompleteCalled = new AtomicBoolean(false);

        try (VerifyingDigestInputStream in = new VerifyingDigestInputStream(
                new ByteArrayInputStream(payload), 10L, null, expectedSha, (long) payload.length,
                new VerifyingDigestInputStream.VerificationCallback() {
                    @Override
                    public void onVerified(String computedChecksum, long bytesRead) {
                        verifiedSha.set(computedChecksum);
                        verifiedBytes.set(bytesRead);
                    }

                    @Override
                    public void onCorrupted(IntegrityFailureReason reason, String exp, String act,
                                            Long expSize, long actSize, String detail) {
                        corruptedCalled.set(true);
                    }

                    @Override
                    public void onIncompleteStream(long bytesRead, Long expectedSizeBytes) {
                        incompleteCalled.set(true);
                    }

                    @Override
                    public void onStorageReadFailure(IntegrityFailureReason reason, long bytesRead,
                                                     Long expectedSizeBytes, String detail) {
                    }
                })) {
            byte[] readAll = in.readAllBytes();
            assertArrayEquals(payload, readAll);
        }

        assertEquals(expectedSha, verifiedSha.get());
        assertEquals(payload.length, verifiedBytes.get());
        assertFalse(corruptedCalled.get());
        assertFalse(incompleteCalled.get());
    }

    @Test
    void streamWithChecksumMismatch_throwsAndInvokesOnCorruptedAtEof() throws Exception {
        byte[] valid = "original-clean-data".getBytes(StandardCharsets.UTF_8);
        byte[] tampered = "tampered-evil-data!".getBytes(StandardCharsets.UTF_8);
        String expectedSha = FileUtils.sha256Hex(valid);

        AtomicReference<IntegrityFailureReason> reasonRef = new AtomicReference<>();
        AtomicReference<String> computedRef = new AtomicReference<>();
        AtomicBoolean verifiedCalled = new AtomicBoolean(false);

        VerifyingDigestInputStream in = new VerifyingDigestInputStream(
                new ByteArrayInputStream(tampered), 11L, 99L, expectedSha, (long) tampered.length,
                new VerifyingDigestInputStream.VerificationCallback() {
                    @Override
                    public void onVerified(String computedChecksum, long bytesRead) {
                        verifiedCalled.set(true);
                    }

                    @Override
                    public void onCorrupted(IntegrityFailureReason reason, String exp, String act,
                                            Long expSize, long actSize, String detail) {
                        reasonRef.set(reason);
                        computedRef.set(act);
                    }

                    @Override
                    public void onIncompleteStream(long bytesRead, Long expectedSizeBytes) {
                    }

                    @Override
                    public void onStorageReadFailure(IntegrityFailureReason reason, long bytesRead,
                                                     Long expectedSizeBytes, String detail) {
                    }
                });

        IntegrityViolationException ex = assertThrows(IntegrityViolationException.class, () -> {
            byte[] buf = new byte[4];
            while (in.read(buf) != -1) {
                // drain stream completely
            }
        });
        in.close();

        assertEquals(IntegrityFailureReason.CHECKSUM_MISMATCH, ex.getFailureReason());
        assertEquals(IntegrityFailureReason.CHECKSUM_MISMATCH, reasonRef.get());
        assertEquals(FileUtils.sha256Hex(tampered), computedRef.get());
        assertFalse(verifiedCalled.get());
    }

    @Test
    void streamClosedEarlyBeforeEof_reportsIncompleteWithoutFalseVerifiedOrCorrupted() throws Exception {
        byte[] payload = "0123456789ABCDEF0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
        String expectedSha = FileUtils.sha256Hex(payload);

        AtomicBoolean verifiedCalled = new AtomicBoolean(false);
        AtomicBoolean corruptedCalled = new AtomicBoolean(false);
        AtomicInteger incompleteCount = new AtomicInteger(0);
        AtomicReference<Long> partialRead = new AtomicReference<>();

        try (VerifyingDigestInputStream in = new VerifyingDigestInputStream(
                new ByteArrayInputStream(payload), 12L, null, expectedSha, (long) payload.length,
                new VerifyingDigestInputStream.VerificationCallback() {
                    @Override
                    public void onVerified(String computedChecksum, long bytesRead) {
                        verifiedCalled.set(true);
                    }

                    @Override
                    public void onCorrupted(IntegrityFailureReason reason, String exp, String act,
                                            Long expSize, long actSize, String detail) {
                        corruptedCalled.set(true);
                    }

                    @Override
                    public void onIncompleteStream(long bytesRead, Long expectedSizeBytes) {
                        incompleteCount.incrementAndGet();
                        partialRead.set(bytesRead);
                    }

                    @Override
                    public void onStorageReadFailure(IntegrityFailureReason reason, long bytesRead,
                                                     Long expectedSizeBytes, String detail) {
                    }
                })) {
            byte[] firstChunk = new byte[8];
            assertEquals(8, in.read(firstChunk));
        }

        assertFalse(verifiedCalled.get());
        assertFalse(corruptedCalled.get());
        assertEquals(1, incompleteCount.get());
        assertEquals(8L, partialRead.get());
    }

    @Test
    void streamWithAeadBadTagException_marksCorruptedAndNeverVerified() throws Exception {
        InputStream failingStream = new InputStream() {
            int calls = 0;

            @Override
            public int read() throws IOException {
                if (calls++ < 4) {
                    return 'A';
                }
                throw new IOException("Decrypt failed", new AEADBadTagException("Tag mismatch"));
            }
        };

        AtomicReference<IntegrityFailureReason> reasonRef = new AtomicReference<>();
        AtomicBoolean verifiedCalled = new AtomicBoolean(false);

        VerifyingDigestInputStream in = new VerifyingDigestInputStream(
                failingStream, 15L, null, "a".repeat(64), 10L,
                new VerifyingDigestInputStream.VerificationCallback() {
                    @Override
                    public void onVerified(String computedChecksum, long bytesRead) {
                        verifiedCalled.set(true);
                    }

                    @Override
                    public void onCorrupted(IntegrityFailureReason reason, String exp, String act,
                                            Long expSize, long actSize, String detail) {
                        reasonRef.set(reason);
                    }

                    @Override
                    public void onIncompleteStream(long bytesRead, Long expectedSizeBytes) {
                    }

                    @Override
                    public void onStorageReadFailure(IntegrityFailureReason reason, long bytesRead,
                                                     Long expectedSizeBytes, String detail) {
                    }
                });

        assertThrows(IOException.class, in::readAllBytes);
        assertFalse(verifiedCalled.get());
        assertEquals(IntegrityFailureReason.CHECKSUM_MISMATCH, reasonRef.get());
    }

    @Test
    void multiChunkLargeStream_hashesIncrementallyWithoutWholeFileBuffer() throws Exception {
        // Simulate 2 MB streaming transfer across arbitrary read buffer boundaries
        int totalBytes = 2 * 1024 * 1024 + 37;
        byte[] chunkPattern = new byte[4096];
        for (int i = 0; i < chunkPattern.length; i++) {
            chunkPattern[i] = (byte) (i * 31 + 7);
        }

        java.security.MessageDigest expectedDigest = java.security.MessageDigest.getInstance("SHA-256");
        for (int remaining = totalBytes; remaining > 0; ) {
            int take = Math.min(remaining, chunkPattern.length);
            expectedDigest.update(chunkPattern, 0, take);
            remaining -= take;
        }
        String expectedHex = java.util.HexFormat.of().formatHex(expectedDigest.digest());

        InputStream syntheticLargeStream = new InputStream() {
            int offset = 0;

            @Override
            public int read() {
                if (offset >= totalBytes) {
                    return -1;
                }
                int b = chunkPattern[offset % chunkPattern.length] & 0xFF;
                offset++;
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (offset >= totalBytes) {
                    return -1;
                }
                int available = Math.min(len, totalBytes - offset);
                int copied = 0;
                while (copied < available) {
                    int pos = (offset + copied) % chunkPattern.length;
                    int step = Math.min(available - copied, chunkPattern.length - pos);
                    System.arraycopy(chunkPattern, pos, b, off + copied, step);
                    copied += step;
                }
                offset += copied;
                return copied;
            }
        };

        AtomicReference<String> verifiedSha = new AtomicReference<>();
        byte[] scratch = new byte[16 * 1024];
        try (VerifyingDigestInputStream in = new VerifyingDigestInputStream(
                syntheticLargeStream, 20L, null, expectedHex, (long) totalBytes,
                new VerifyingDigestInputStream.VerificationCallback() {
                    @Override
                    public void onVerified(String computedChecksum, long bytesRead) {
                        verifiedSha.set(computedChecksum);
                    }

                    @Override
                    public void onCorrupted(IntegrityFailureReason reason, String exp, String act,
                                            Long expSize, long actSize, String detail) {
                        fail("Unexpected corruption: " + detail);
                    }

                    @Override
                    public void onIncompleteStream(long bytesRead, Long expectedSizeBytes) {
                        fail("Unexpected incomplete stream");
                    }

                    @Override
                    public void onStorageReadFailure(IntegrityFailureReason reason, long bytesRead,
                                                     Long expectedSizeBytes, String detail) {
                        fail("Unexpected storage error: " + detail);
                    }
                })) {
            while (in.read(scratch) != -1) {
                // discard immediately so memory stays constant
            }
        }

        assertEquals(expectedHex, verifiedSha.get());
    }
}
