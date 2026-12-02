package com.filesphere.service;

import com.filesphere.config.IntegrityProperties;
import com.filesphere.dto.IntegrityVerificationReportResponse;
import com.filesphere.entity.*;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.IntegrityViolationException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.exception.StorageException;
import com.filesphere.exception.StoragePreconditionFailedException;
import com.filesphere.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.model.S3Exception;

import javax.crypto.AEADBadTagException;
import java.io.FileNotFoundException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Cryptographic SHA-256 verification and corruption incident tracking engine.
 *
 * <p>Uses bounded-buffer O(1) streaming digests across downloads, manual checks,
 * legacy baseline acceptance, and verify-before-restore recovery. All persistence
 * updates commit via independent REQUIRES_NEW transactions so large downloads
 * never hold database connections open and corruption telemetry survives
 * caller transaction rollbacks.</p>
 */
@Service
public class IntegrityVerificationService {

    private static final Logger log = LoggerFactory.getLogger(IntegrityVerificationService.class);
    private static final int STREAM_BUFFER_SIZE = 64 * 1024;
    private static final int MAX_MESSAGE_LENGTH = 480;
    private static final int MAX_DETAILS_LENGTH = 980;
    private static final HexFormat HEX = HexFormat.of();

    public record VerifyTarget(
            Long ownerId,
            Long fileId,
            Long fileVersionId,
            Long checkpointId,
            String originalName,
            String s3Key,
            Long expectedSizeBytes,
            String expectedChecksum,
            IntegrityStatus currentStatus
    ) {
    }

    public record StreamVerificationOutcome(
            boolean verified,
            boolean objectExists,
            IntegrityFailureReason failureReason,
            String computedChecksum,
            long actualSizeBytes,
            String message,
            String observedETag,
            String observedVersionId,
            String observedLocalIdentity
    ) {
        public StreamVerificationOutcome(
                boolean verified,
                boolean objectExists,
                IntegrityFailureReason failureReason,
                String computedChecksum,
                long actualSizeBytes,
                String message) {
            this(verified, objectExists, failureReason, computedChecksum, actualSizeBytes, message,
                    null, null, null);
        }
    }

    private final FileRepository fileRepository;
    private final FileVersionRepository fileVersionRepository;
    private final RecoveryCheckpointRepository checkpointRepository;
    private final IntegrityIncidentRepository incidentRepository;
    private final RecoveryAuditLogRepository auditLogRepository;
    private final UserRepository userRepository;
    private final ActivityLogService activityLogService;
    private final S3Service s3Service;
    private final IntegrityProperties properties;
    private final TransactionTemplate requiresNewTx;
    private final Clock clock;

    @Autowired
    public IntegrityVerificationService(FileRepository fileRepository,
                                        FileVersionRepository fileVersionRepository,
                                        RecoveryCheckpointRepository checkpointRepository,
                                        IntegrityIncidentRepository incidentRepository,
                                        RecoveryAuditLogRepository auditLogRepository,
                                        UserRepository userRepository,
                                        ActivityLogService activityLogService,
                                        S3Service s3Service,
                                        IntegrityProperties properties,
                                        PlatformTransactionManager transactionManager,
                                        Clock clock) {
        this.fileRepository = fileRepository;
        this.fileVersionRepository = fileVersionRepository;
        this.checkpointRepository = checkpointRepository;
        this.incidentRepository = incidentRepository;
        this.auditLogRepository = auditLogRepository;
        this.userRepository = userRepository;
        this.activityLogService = activityLogService;
        this.s3Service = s3Service;
        this.properties = properties;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public void assertReadableForDownload(File file, FileVersion versionOrNull) {
        if (file == null || !properties.isEnabled() || !properties.isEnforceFailClosedOnCorrupted()) {
            return;
        }
        if (versionOrNull != null) {
            if (versionOrNull.getIntegrityStatus() == IntegrityStatus.CORRUPTED) {
                throw IntegrityViolationException.corrupted(
                        "Version v" + versionOrNull.getVersionNumber() + " of \"" + file.getOriginalName()
                                + "\" is marked CORRUPTED and cannot be downloaded.",
                        IntegrityFailureReason.CHECKSUM_MISMATCH,
                        file.getId(),
                        null,
                        versionOrNull.getChecksum(),
                        null);
            }
            return;
        }
        if (file.getIntegrityStatus() == IntegrityStatus.CORRUPTED) {
            throw IntegrityViolationException.corrupted(
                    "File \"" + file.getOriginalName() + "\" is marked CORRUPTED due to a SHA-256 verification failure and cannot be downloaded.",
                    IntegrityFailureReason.CHECKSUM_MISMATCH,
                    file.getId(),
                    null,
                    file.getChecksum(),
                    null);
        }
    }

    /**
     * Wraps storage object download stream in an O(1)-memory verifying SHA-256 stream.
     *
     * <p>When {@code verifyBeforeDownloadServe} is enabled and the object does not have a
     * confirmed AWS S3 {@code FULL_OBJECT} SHA-256 checksum matching the trusted baseline,
     * FileSphere verifies the object before HTTP 200 bytes are sent:
     * <ul>
     *   <li>Objects up to {@code downloadStagingMaxBytes} use O(1)-memory verified temporary-file
     *       staging (1x storage GET, deleted automatically on close or failure).</li>
     *   <li>Larger objects use O(1)-memory preflight streaming verification (0 disk staging)
     *       followed by a verified delivery stream.</li>
     * </ul>
     */
    public InputStream openVerifyingDownloadStream(File file,
                                                   FileVersion versionOrNull,
                                                   Long actingUserId,
                                                   String operation) {
        if (file == null) {
            throw new ResourceNotFoundException("File not found");
        }
        assertReadableForDownload(file, versionOrNull);

        String s3Key = versionOrNull != null ? versionOrNull.getS3Key() : file.getS3Key();
        String expectedChecksum = versionOrNull != null ? versionOrNull.getChecksum() : file.getChecksum();
        Long expectedSize = versionOrNull != null ? versionOrNull.getSize() : file.getSize();
        Long fileId = file.getId();
        Long versionId = versionOrNull != null ? versionOrNull.getId() : null;
        Long ownerId = file.getOwner().getId();
        String originalName = file.getOriginalName();

        if (!properties.isEnabled()) {
            return openRawStreamOrRecordFailure(ownerId, actingUserId, fileId, versionId,
                    s3Key, originalName, expectedChecksum, expectedSize, operation);
        }

        String normalizedExpected = VerifyingDigestInputStream.isValidSha256Hex(expectedChecksum)
                ? expectedChecksum.trim().toLowerCase(Locale.ROOT)
                : null;

        VerifyingDigestInputStream.VerificationCallback callback = buildDownloadCallback(
                ownerId, actingUserId, fileId, versionId, s3Key, originalName, operation);

        if (normalizedExpected != null && properties.isVerifyBeforeDownloadServe()) {
            Optional<S3Service.ObjectInspectionResult> confirmedFullObject =
                    confirmFullObjectAwsChecksum(s3Key, normalizedExpected, expectedSize);
            if (confirmedFullObject.isPresent()) {
                S3Service.ObjectInspectionResult meta = confirmedFullObject.get();
                InputStream pinnedFastPath = openPinnedStreamOrRecordFailure(
                        ownerId, actingUserId, fileId, versionId,
                        s3Key, originalName, normalizedExpected, expectedSize, operation,
                        meta.versionId(), meta.eTag(), null, true);
                return new VerifyingDigestInputStream(
                        pinnedFastPath,
                        fileId,
                        null,
                        expectedChecksum,
                        expectedSize,
                        callback);
            }

            if (expectedSize != null && expectedSize >= 0 && expectedSize <= properties.getDownloadStagingMaxBytes()) {
                Path stagedTempFile = stageAndVerifyDownloadToTempFile(
                        ownerId, actingUserId, fileId, versionId, s3Key, originalName,
                        normalizedExpected, expectedSize, operation);
                try {
                    InputStream tempStream = new TempDeletingInputStream(stagedTempFile);
                    return new VerifyingDigestInputStream(
                            tempStream, fileId, null, normalizedExpected, expectedSize, callback);
                } catch (RuntimeException | IOException ex) {
                    deleteTempFileQuietly(stagedTempFile);
                    throw new StorageException("Could not open verified download staging stream.", ex);
                }
            }

            StreamVerificationOutcome preflight = streamAndDigestObjectWithIdentity(
                    s3Key, normalizedExpected, expectedSize, true);
            if (!preflight.verified()) {
                handlePreflightVerificationFailure(
                        ownerId, actingUserId, fileId, versionId, s3Key, originalName,
                        normalizedExpected, expectedSize, operation, preflight);
            }
            InputStream pinnedDelivery = openPinnedStreamOrRecordFailure(
                    ownerId, actingUserId, fileId, versionId,
                    s3Key, originalName, normalizedExpected, expectedSize, operation,
                    preflight.observedVersionId(), preflight.observedETag(), preflight.observedLocalIdentity(), false);
            return new VerifyingDigestInputStream(
                    pinnedDelivery,
                    fileId,
                    null,
                    expectedChecksum,
                    expectedSize,
                    callback);
        }

        InputStream rawStream = openRawStreamOrRecordFailure(ownerId, actingUserId, fileId, versionId,
                s3Key, originalName, expectedChecksum, expectedSize, operation);

        return new VerifyingDigestInputStream(
                rawStream,
                fileId,
                null,
                expectedChecksum,
                expectedSize,
                callback);
    }

    private VerifyingDigestInputStream.VerificationCallback buildDownloadCallback(Long ownerId,
                                                                                  Long actingUserId,
                                                                                  Long fileId,
                                                                                  Long versionId,
                                                                                  String s3Key,
                                                                                  String originalName,
                                                                                  String operation) {
        return new VerifyingDigestInputStream.VerificationCallback() {
            @Override
            public void onVerified(String computedChecksum, long bytesRead) {
                recordVerificationPassed(
                        ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                        computedChecksum, bytesRead, operation, false, false);
            }

            @Override
            public void onCorrupted(IntegrityFailureReason reason,
                                    String expChecksum,
                                    String computedChecksum,
                                    Long expSize,
                                    long actualBytesRead,
                                    String detail) {
                recordCorruptionDetected(
                        ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                        reason, expChecksum, computedChecksum, expSize, actualBytesRead, detail, operation);
            }

            @Override
            public void onIncompleteStream(long bytesRead, Long expSize) {
                log.debug("Download stream for file {} (key={}) closed cleanly before EOF at {} of {} byte(s); skipping VERIFIED stamp.",
                        fileId, s3Key, bytesRead, expSize);
            }

            @Override
            public void onStorageReadFailure(IntegrityFailureReason reason,
                                             long bytesRead,
                                             Long expSize,
                                             String detail) {
                recordVerificationFailureAudit(ownerId, actingUserId, fileId, versionId, null, reason, detail);
            }

            @Override
            public void onLegacyChecksumUnavailable(String computedChecksum, long bytesRead) {
                log.debug("File {} (key={}) has no valid 64-char SHA-256 baseline; leaving UNVERIFIED after {} byte(s).",
                        fileId, s3Key, bytesRead);
            }
        };
    }

    private Optional<S3Service.ObjectInspectionResult> confirmFullObjectAwsChecksum(String s3Key,
                                                                                  String normalizedExpected,
                                                                                  Long expectedSize) {
        if (!s3Service.isS3Mode() || normalizedExpected == null) {
            return Optional.empty();
        }
        Optional<S3Service.ObjectInspectionResult> metaOpt = inspectBestEffort(s3Key);
        if (metaOpt.isEmpty()) {
            return Optional.empty();
        }
        S3Service.ObjectInspectionResult meta = metaOpt.get();
        if (!"FULL_OBJECT".equalsIgnoreCase(meta.checksumType())) {
            return Optional.empty();
        }
        String nativeHex = decodeBase64ChecksumToHex(meta.checksumSha256());
        if (nativeHex == null || !nativeHex.equalsIgnoreCase(normalizedExpected)) {
            return Optional.empty();
        }
        if (expectedSize != null && expectedSize >= 0 && meta.sizeBytes() != expectedSize) {
            return Optional.empty();
        }
        boolean hasPinningValidator = normalizeRealS3VersionId(meta.versionId()) != null
                || normalizeBlankToNull(meta.eTag()) != null;
        if (!hasPinningValidator) {
            log.debug("Refusing FULL_OBJECT fast-path for {}: HeadObject returned neither VersionId nor ETag.", s3Key);
            return Optional.empty();
        }
        return Optional.of(meta);
    }

    private InputStream openPinnedStreamOrRecordFailure(Long ownerId,
                                                        Long actingUserId,
                                                        Long fileId,
                                                        Long versionId,
                                                        String s3Key,
                                                        String originalName,
                                                        String expectedChecksum,
                                                        Long expectedSize,
                                                        String operation,
                                                        String pinnedVersionId,
                                                        String pinnedETag,
                                                        String pinnedLocalIdentity,
                                                        boolean verifyFullObjectMetadataIfPresent) {
        S3Service.PinnedObjectStream pinned;
        try {
            pinned = s3Service.openPinnedObjectStream(s3Key, pinnedVersionId, pinnedETag, pinnedLocalIdentity);
        } catch (StoragePreconditionFailedException preEx) {
            String msg = "Storage object changed between integrity verification and download delivery for \""
                    + originalName + "\": " + preEx.getMessage();
            recordCorruptionDetected(
                    ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                    IntegrityFailureReason.CHECKSUM_MISMATCH, expectedChecksum, null, expectedSize, null,
                    msg, operation);
            throw IntegrityViolationException.corrupted(
                    msg, IntegrityFailureReason.CHECKSUM_MISMATCH, fileId, null, expectedChecksum, null);
        } catch (RuntimeException openEx) {
            if (isMissingObjectException(openEx)) {
                String msg = "Backing storage object is missing during pinned " + operation + " for \"" + originalName + "\".";
                recordCorruptionDetected(
                        ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                        IntegrityFailureReason.MISSING_OBJECT, expectedChecksum, null, expectedSize, null,
                        msg, operation);
                throw IntegrityViolationException.missingObject(msg, fileId, null);
            }
            if (isAeadMismatch(openEx)) {
                String msg = "Encrypted storage object failed authentication tag verification during pinned " + operation + ".";
                recordCorruptionDetected(
                        ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                        IntegrityFailureReason.CHECKSUM_MISMATCH, expectedChecksum, null, expectedSize, null,
                        msg, operation);
                throw IntegrityViolationException.corrupted(
                        msg, IntegrityFailureReason.CHECKSUM_MISMATCH, fileId, null, expectedChecksum, null);
            }
            recordVerificationFailureAudit(
                    ownerId, actingUserId, fileId, versionId, null,
                    IntegrityFailureReason.STORAGE_READ_FAILURE,
                    "Storage read failed opening pinned stream during " + operation + ": " + openEx.getMessage());
            throw openEx;
        }

        if (pinned == null || pinned.stream() == null) {
            String msg = "Pinned storage delivery stream is unavailable for \"" + originalName + "\".";
            recordVerificationFailureAudit(
                    ownerId, actingUserId, fileId, versionId, null,
                    IntegrityFailureReason.STORAGE_READ_FAILURE, msg);
            throw new StorageException(msg);
        }

        if (pinned.contentLength() >= 0 && expectedSize != null && expectedSize >= 0
                && pinned.contentLength() != expectedSize) {
            closeStreamQuietly(pinned.stream());
            String msg = "Size mismatch on pinned delivery: expected " + expectedSize
                    + " bytes but storage returned " + pinned.contentLength() + " bytes.";
            recordCorruptionDetected(
                    ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                    IntegrityFailureReason.SIZE_MISMATCH, expectedChecksum, null, expectedSize, pinned.contentLength(),
                    msg, operation);
            throw IntegrityViolationException.corrupted(
                    msg, IntegrityFailureReason.SIZE_MISMATCH, fileId, null, expectedChecksum, null);
        }

        if (verifyFullObjectMetadataIfPresent
                && (pinned.checksumType() != null || pinned.checksumSha256() != null)) {
            String deliveredHex = decodeBase64ChecksumToHex(pinned.checksumSha256());
            boolean typeOk = "FULL_OBJECT".equalsIgnoreCase(pinned.checksumType());
            boolean digestOk = expectedChecksum != null && deliveredHex != null
                    && expectedChecksum.equalsIgnoreCase(deliveredHex);
            if (!typeOk || !digestOk) {
                closeStreamQuietly(pinned.stream());
                String msg = "Pinned S3 GET response checksum contradicted confirmed FULL_OBJECT SHA-256 baseline for \""
                        + originalName + "\".";
                recordCorruptionDetected(
                        ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                        IntegrityFailureReason.CHECKSUM_MISMATCH, expectedChecksum, deliveredHex,
                        expectedSize, pinned.contentLength() >= 0 ? pinned.contentLength() : null,
                        msg, operation);
                throw IntegrityViolationException.corrupted(
                        msg, IntegrityFailureReason.CHECKSUM_MISMATCH, fileId, null, expectedChecksum, deliveredHex);
            }
        }

        return pinned.stream();
    }

    private InputStream openRawStreamOrRecordFailure(Long ownerId,
                                                     Long actingUserId,
                                                     Long fileId,
                                                     Long versionId,
                                                     String s3Key,
                                                     String originalName,
                                                     String expectedChecksum,
                                                     Long expectedSize,
                                                     String operation) {
        try {
            return s3Service.getObjectStream(s3Key);
        } catch (RuntimeException openEx) {
            if (isMissingObjectException(openEx)) {
                String msg = "Backing storage object is missing during " + operation + " for \"" + originalName + "\".";
                recordCorruptionDetected(
                        ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                        IntegrityFailureReason.MISSING_OBJECT, expectedChecksum, null, expectedSize, null,
                        msg, operation);
                throw IntegrityViolationException.missingObject(msg, fileId, null);
            }
            if (isAeadMismatch(openEx)) {
                String msg = "Encrypted storage object failed authentication tag verification during " + operation + ".";
                recordCorruptionDetected(
                        ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                        IntegrityFailureReason.CHECKSUM_MISMATCH, expectedChecksum, null, expectedSize, null,
                        msg, operation);
                throw IntegrityViolationException.corrupted(
                        msg, IntegrityFailureReason.CHECKSUM_MISMATCH, fileId, null, expectedChecksum, null);
            }
            recordVerificationFailureAudit(
                    ownerId, actingUserId, fileId, versionId, null,
                    IntegrityFailureReason.STORAGE_READ_FAILURE,
                    "Storage read failed opening stream during " + operation + ": " + openEx.getMessage());
            throw openEx;
        }
    }

    private Path stageAndVerifyDownloadToTempFile(Long ownerId,
                                                  Long actingUserId,
                                                  Long fileId,
                                                  Long versionId,
                                                  String s3Key,
                                                  String originalName,
                                                  String normalizedExpected,
                                                  Long expectedSize,
                                                  String operation) {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
        }

        Path tempFile = null;
        long totalBytes = 0L;
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        try {
            tempFile = Files.createTempFile("filesphere-dl-", ".tmp");
            applyRestrictiveTempPermissions(tempFile);
            try (InputStream raw = openRawStreamOrRecordFailure(ownerId, actingUserId, fileId, versionId,
                    s3Key, originalName, normalizedExpected, expectedSize, operation);
                 OutputStream out = Files.newOutputStream(tempFile)) {
                if (raw == null) {
                    throw new StorageException("Storage stream unavailable for key " + s3Key + ".");
                }
                int read;
                while ((read = raw.read(buffer)) != -1) {
                    if (read > 0) {
                        out.write(buffer, 0, read);
                        md.update(buffer, 0, read);
                        totalBytes += read;
                    }
                }
            }
        } catch (IntegrityViolationException ive) {
            deleteTempFileQuietly(tempFile);
            throw ive;
        } catch (IOException | RuntimeException ex) {
            deleteTempFileQuietly(tempFile);
            if (isMissingObjectException(ex)) {
                String msg = "Backing storage object was not found for key " + s3Key + ".";
                recordCorruptionDetected(ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                        IntegrityFailureReason.MISSING_OBJECT, normalizedExpected, null, expectedSize, totalBytes,
                        msg, operation);
                throw IntegrityViolationException.missingObject(msg, fileId, null);
            }
            if (isAeadMismatch(ex)) {
                String msg = "Encrypted storage authentication tag mismatch during download verification.";
                recordCorruptionDetected(ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                        IntegrityFailureReason.CHECKSUM_MISMATCH, normalizedExpected, null, expectedSize, totalBytes,
                        msg, operation);
                throw IntegrityViolationException.corrupted(
                        msg, IntegrityFailureReason.CHECKSUM_MISMATCH, fileId, null, normalizedExpected, null);
            }
            String detail = "Storage read failure during download staging after " + totalBytes + " byte(s): " + ex.getMessage();
            recordVerificationFailureAudit(ownerId, actingUserId, fileId, versionId, null,
                    IntegrityFailureReason.STORAGE_READ_FAILURE, detail);
            if (ex instanceof StorageException storageEx) {
                throw storageEx;
            }
            throw new StorageException(detail, ex);
        }

        String computedHex = HEX.formatHex(md.digest());
        if (expectedSize != null && expectedSize >= 0 && totalBytes != expectedSize) {
            deleteTempFileQuietly(tempFile);
            String msg = "Size mismatch: expected " + expectedSize + " bytes but storage holds " + totalBytes + " bytes.";
            recordCorruptionDetected(ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                    IntegrityFailureReason.SIZE_MISMATCH, normalizedExpected, computedHex, expectedSize, totalBytes,
                    msg, operation);
            throw IntegrityViolationException.corrupted(
                    msg, IntegrityFailureReason.SIZE_MISMATCH, fileId, null, normalizedExpected, computedHex);
        }
        if (!computedHex.equals(normalizedExpected)) {
            deleteTempFileQuietly(tempFile);
            String msg = "SHA-256 mismatch: expected " + normalizedExpected + ", got " + computedHex + ".";
            recordCorruptionDetected(ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                    IntegrityFailureReason.CHECKSUM_MISMATCH, normalizedExpected, computedHex, expectedSize, totalBytes,
                    msg, operation);
            throw IntegrityViolationException.corrupted(
                    msg, IntegrityFailureReason.CHECKSUM_MISMATCH, fileId, null, normalizedExpected, computedHex);
        }
        return tempFile;
    }

    private void handlePreflightVerificationFailure(Long ownerId,
                                                    Long actingUserId,
                                                    Long fileId,
                                                    Long versionId,
                                                    String s3Key,
                                                    String originalName,
                                                    String normalizedExpected,
                                                    Long expectedSize,
                                                    String operation,
                                                    StreamVerificationOutcome outcome) {
        if (outcome.failureReason() == IntegrityFailureReason.STORAGE_READ_FAILURE) {
            recordVerificationFailureAudit(ownerId, actingUserId, fileId, versionId, null,
                    IntegrityFailureReason.STORAGE_READ_FAILURE, outcome.message());
            throw new StorageException(outcome.message());
        }
        recordCorruptionDetected(ownerId, actingUserId, fileId, versionId, null, s3Key, originalName,
                outcome.failureReason(), normalizedExpected, outcome.computedChecksum(),
                expectedSize, outcome.actualSizeBytes(), outcome.message(), operation);
        if (!outcome.objectExists()) {
            throw IntegrityViolationException.missingObject(outcome.message(), fileId, null);
        }
        throw IntegrityViolationException.corrupted(
                outcome.message(), outcome.failureReason(), fileId, null,
                normalizedExpected, outcome.computedChecksum());
    }

    private static void applyRestrictiveTempPermissions(Path tempFile) {
        if (tempFile == null) {
            return;
        }
        try {
            Files.setPosixFilePermissions(
                    tempFile,
                    EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystems (e.g. Windows) do not support POSIX file attribute views
        }
    }

    private static void closeStreamQuietly(InputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void deleteTempFileQuietly(Path tempFile) {
        if (tempFile != null) {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException ignored) {
                // Best-effort cleanup of staging temp file
            }
        }
    }

    private static final class TempDeletingInputStream extends FilterInputStream {
        private final Path tempFile;
        private boolean closed = false;

        private TempDeletingInputStream(Path tempFile) throws IOException {
            super(Files.newInputStream(tempFile));
            this.tempFile = tempFile;
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                if (!closed) {
                    closed = true;
                    deleteTempFileQuietly(tempFile);
                }
            }
        }
    }

    public IntegrityVerificationReportResponse verifyFile(Long fileId, Long ownerId) {
        File file = fileRepository.findByIdAndOwnerId(fileId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
        FileVersion currentVersion = fileVersionRepository.findByFileIdAndS3Key(file.getId(), file.getS3Key())
                .stream().findFirst().orElse(null);

        VerifyTarget target = new VerifyTarget(
                ownerId,
                file.getId(),
                currentVersion != null ? currentVersion.getId() : null,
                null,
                file.getOriginalName(),
                file.getS3Key(),
                file.getSize(),
                file.getChecksum(),
                file.getIntegrityStatus()
        );
        return verifyTarget(target, ownerId, "MANUAL_FILE_VERIFY");
    }

    public IntegrityVerificationReportResponse verifyFileVersion(Long fileId, Long versionId, Long ownerId) {
        File file = fileRepository.findByIdAndOwnerId(fileId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
        FileVersion version = fileVersionRepository.findById(versionId)
                .orElseThrow(() -> new ResourceNotFoundException("Version not found"));
        if (!version.getFile().getId().equals(file.getId())) {
            throw new ResourceNotFoundException("Version not found");
        }

        VerifyTarget target = new VerifyTarget(
                ownerId,
                file.getId(),
                version.getId(),
                null,
                file.getOriginalName(),
                version.getS3Key(),
                version.getSize(),
                version.getChecksum(),
                version.getIntegrityStatus()
        );
        return verifyTarget(target, ownerId, "MANUAL_VERSION_VERIFY");
    }

    public IntegrityVerificationReportResponse verifyCheckpoint(Long checkpointId, Long ownerId) {
        RecoveryCheckpoint cp = checkpointRepository.findByIdAndOwnerId(checkpointId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("Recovery checkpoint not found"));
        VerifyTarget target = new VerifyTarget(
                ownerId,
                cp.getSourceFileId(),
                cp.getSourceFileVersionId(),
                cp.getId(),
                cp.getOriginalName(),
                cp.getS3Key(),
                cp.getSizeBytes(),
                cp.getExpectedChecksum(),
                cp.getIntegrityStatus()
        );
        return verifyTarget(target, ownerId, "MANUAL_CHECKPOINT_VERIFY");
    }

    /**
     * Streams actual backing bytes and strictly validates both expected byte size and
     * 64-character lowercase SHA-256 hex digest. Never trusts cached statuses or S3 ETags.
     */
    public IntegrityVerificationReportResponse verifyTarget(VerifyTarget target, Long actorId, String operation) {
        Instant now = currentTimestamp();
        Optional<S3Service.ObjectInspectionResult> inspectionOpt = inspectBestEffort(target.s3Key());
        String s3ETag = inspectionOpt.map(S3Service.ObjectInspectionResult::eTag).orElse(null);
        String s3NativeType = inspectionOpt.map(S3Service.ObjectInspectionResult::checksumType).orElse(null);
        String s3NativeHex = inspectionOpt
                .filter(meta -> "FULL_OBJECT".equalsIgnoreCase(meta.checksumType()))
                .map(meta -> decodeBase64ChecksumToHex(meta.checksumSha256()))
                .orElse(null);

        if (!VerifyingDigestInputStream.isValidSha256Hex(target.expectedChecksum())) {
            StreamVerificationOutcome legacyOutcome = streamAndDigestObject(
                    target.s3Key(), null, target.expectedSizeBytes());
            if (!legacyOutcome.objectExists()) {
                Long incId = recordCorruptionDetected(
                        target.ownerId(), actorId, target.fileId(), target.fileVersionId(), target.checkpointId(),
                        target.s3Key(), target.originalName(), IntegrityFailureReason.MISSING_OBJECT,
                        target.expectedChecksum(), null, target.expectedSizeBytes(), null,
                        legacyOutcome.message(), operation);
                return new IntegrityVerificationReportResponse(
                        target.checkpointId(), target.fileId(), target.fileVersionId(), target.originalName(),
                        false, IntegrityStatus.CORRUPTED, IntegrityFailureReason.MISSING_OBJECT,
                        "SHA-256", target.expectedChecksum(), null, target.expectedSizeBytes(), null,
                        false, s3NativeHex, s3NativeType, s3ETag, false, incId, now, legacyOutcome.message());
            }
            if (legacyOutcome.failureReason() == IntegrityFailureReason.CHECKSUM_MISMATCH) {
                Long incId = recordCorruptionDetected(
                        target.ownerId(), actorId, target.fileId(), target.fileVersionId(), target.checkpointId(),
                        target.s3Key(), target.originalName(), IntegrityFailureReason.CHECKSUM_MISMATCH,
                        target.expectedChecksum(), null, target.expectedSizeBytes(), null,
                        legacyOutcome.message(), operation);
                return new IntegrityVerificationReportResponse(
                        target.checkpointId(), target.fileId(), target.fileVersionId(), target.originalName(),
                        false, IntegrityStatus.CORRUPTED, IntegrityFailureReason.CHECKSUM_MISMATCH,
                        "SHA-256", target.expectedChecksum(), null, target.expectedSizeBytes(), null,
                        true, s3NativeHex, s3NativeType, s3ETag, false, incId, now, legacyOutcome.message());
            }
            if (legacyOutcome.failureReason() == IntegrityFailureReason.STORAGE_READ_FAILURE) {
                recordVerificationFailureAudit(target.ownerId(), actorId, target.fileId(),
                        target.fileVersionId(), target.checkpointId(),
                        IntegrityFailureReason.STORAGE_READ_FAILURE, legacyOutcome.message());
                return new IntegrityVerificationReportResponse(
                        target.checkpointId(), target.fileId(), target.fileVersionId(), target.originalName(),
                        false, target.currentStatus(), IntegrityFailureReason.STORAGE_READ_FAILURE,
                        "SHA-256", target.expectedChecksum(), null, target.expectedSizeBytes(), null,
                        true, s3NativeHex, s3NativeType, s3ETag, false, null, now, legacyOutcome.message());
            }

            String legacyMsg = "Legacy object has no trusted 64-character SHA-256 baseline. Review candidate digest and explicitly accept a baseline if trusted.";
            recordVerificationFailureAudit(target.ownerId(), actorId, target.fileId(),
                    target.fileVersionId(), target.checkpointId(),
                    IntegrityFailureReason.LEGACY_CHECKSUM_UNAVAILABLE, legacyMsg);
            return new IntegrityVerificationReportResponse(
                    target.checkpointId(), target.fileId(), target.fileVersionId(), target.originalName(),
                    false, IntegrityStatus.UNVERIFIED, IntegrityFailureReason.LEGACY_CHECKSUM_UNAVAILABLE,
                    "SHA-256", target.expectedChecksum(), legacyOutcome.computedChecksum(),
                    target.expectedSizeBytes(), legacyOutcome.actualSizeBytes(),
                    true, s3NativeHex, s3NativeType, s3ETag, true, null, now, legacyMsg);
        }

        String normalizedExpected = target.expectedChecksum().trim().toLowerCase(Locale.ROOT);
        StreamVerificationOutcome outcome = streamAndDigestObject(
                target.s3Key(), normalizedExpected, target.expectedSizeBytes());

        if (outcome.verified()) {
            recordVerificationPassed(
                    target.ownerId(), actorId, target.fileId(), target.fileVersionId(), target.checkpointId(),
                    target.s3Key(), target.originalName(), outcome.computedChecksum(),
                    outcome.actualSizeBytes(), operation, true, true);
            return new IntegrityVerificationReportResponse(
                    target.checkpointId(), target.fileId(), target.fileVersionId(), target.originalName(),
                    true, IntegrityStatus.VERIFIED, IntegrityFailureReason.NONE,
                    "SHA-256", normalizedExpected, outcome.computedChecksum(),
                    target.expectedSizeBytes(), outcome.actualSizeBytes(),
                    true, s3NativeHex, s3NativeType, s3ETag, false, null, now, outcome.message());
        }

        if (outcome.failureReason() == IntegrityFailureReason.STORAGE_READ_FAILURE) {
            recordVerificationFailureAudit(target.ownerId(), actorId, target.fileId(),
                    target.fileVersionId(), target.checkpointId(),
                    IntegrityFailureReason.STORAGE_READ_FAILURE, outcome.message());
            return new IntegrityVerificationReportResponse(
                    target.checkpointId(), target.fileId(), target.fileVersionId(), target.originalName(),
                    false, target.currentStatus(), IntegrityFailureReason.STORAGE_READ_FAILURE,
                    "SHA-256", normalizedExpected, outcome.computedChecksum(),
                    target.expectedSizeBytes(), outcome.actualSizeBytes(),
                    outcome.objectExists(), s3NativeHex, s3NativeType, s3ETag, false, null, now, outcome.message());
        }

        Long incidentId = recordCorruptionDetected(
                target.ownerId(), actorId, target.fileId(), target.fileVersionId(), target.checkpointId(),
                target.s3Key(), target.originalName(), outcome.failureReason(),
                normalizedExpected, outcome.computedChecksum(),
                target.expectedSizeBytes(), outcome.actualSizeBytes(),
                outcome.message(), operation);

        return new IntegrityVerificationReportResponse(
                target.checkpointId(), target.fileId(), target.fileVersionId(), target.originalName(),
                false, IntegrityStatus.CORRUPTED, outcome.failureReason(),
                "SHA-256", normalizedExpected, outcome.computedChecksum(),
                target.expectedSizeBytes(), outcome.actualSizeBytes(),
                outcome.objectExists(), s3NativeHex, s3NativeType, s3ETag, false, incidentId, now, outcome.message());
    }

    /**
     * Streams actual bytes BEFORE committing any recovery restore. Throws
     * {@link IntegrityViolationException} and records corruption persistently on failure.
     */
    public StreamVerificationOutcome verifyBeforeRestore(RecoveryCheckpoint cp, Long actorId) {
        if (cp.getIntegrityStatus() == IntegrityStatus.CORRUPTED) {
            throw IntegrityViolationException.corrupted(
                    "Checkpoint #" + cp.getId() + " (\"" + cp.getOriginalName() + "\") is marked CORRUPTED and cannot be restored.",
                    cp.getLastFailureReason() != null ? cp.getLastFailureReason() : IntegrityFailureReason.CHECKSUM_MISMATCH,
                    cp.getSourceFileId(),
                    cp.getId(),
                    cp.getExpectedChecksum(),
                    null);
        }
        if (!VerifyingDigestInputStream.isValidSha256Hex(cp.getExpectedChecksum())) {
            throw IntegrityViolationException.unverifiedBaseline(
                    "Checkpoint #" + cp.getId() + " has no valid SHA-256 baseline. Establish a verified baseline before restoring.",
                    cp.getSourceFileId(),
                    cp.getId());
        }

        String normalizedExpected = cp.getExpectedChecksum().trim().toLowerCase(Locale.ROOT);
        StreamVerificationOutcome outcome = streamAndDigestObject(
                cp.getS3Key(), normalizedExpected, cp.getSizeBytes());
        if (outcome.verified()) {
            return outcome;
        }

        if (outcome.failureReason() == IntegrityFailureReason.STORAGE_READ_FAILURE) {
            recordRestoreAbortedAudit(cp.getOwnerId(), actorId, cp, IntegrityFailureReason.STORAGE_READ_FAILURE, outcome.message());
            throw new StorageException(outcome.message());
        }

        recordCorruptionDetected(
                cp.getOwnerId(), actorId, cp.getSourceFileId(), cp.getSourceFileVersionId(), cp.getId(),
                cp.getS3Key(), cp.getOriginalName(), outcome.failureReason(),
                normalizedExpected, outcome.computedChecksum(), cp.getSizeBytes(), outcome.actualSizeBytes(),
                outcome.message(), "RECOVERY_RESTORE");
        recordRestoreAbortedAudit(cp.getOwnerId(), actorId, cp, outcome.failureReason(), outcome.message());

        if (!outcome.objectExists()) {
            throw IntegrityViolationException.missingObject(
                    "Restore aborted: backing storage object for checkpoint #" + cp.getId() + " is missing.",
                    cp.getSourceFileId(),
                    cp.getId());
        }
        throw IntegrityViolationException.corrupted(
                "Restore aborted before commit: " + outcome.message(),
                outcome.failureReason(),
                cp.getSourceFileId(),
                cp.getId(),
                normalizedExpected,
                outcome.computedChecksum());
    }

    /**
     * Streams actual bytes BEFORE committing a file version restore via FileVersionService.
     */
    public StreamVerificationOutcome verifyVersionBeforeRestore(File file, FileVersion target, Long actorId) {
        if (target.getIntegrityStatus() == IntegrityStatus.CORRUPTED) {
            throw IntegrityViolationException.corrupted(
                    "Version v" + target.getVersionNumber() + " of \"" + file.getOriginalName()
                            + "\" is marked CORRUPTED and cannot be restored.",
                    IntegrityFailureReason.CHECKSUM_MISMATCH,
                    file.getId(),
                    null,
                    target.getChecksum(),
                    null);
        }
        if (!VerifyingDigestInputStream.isValidSha256Hex(target.getChecksum())) {
            throw IntegrityViolationException.unverifiedBaseline(
                    "Version v" + target.getVersionNumber() + " of \"" + file.getOriginalName()
                            + "\" lacks a valid SHA-256 baseline. Establish a verified baseline before restoring.",
                    file.getId(),
                    null);
        }
        String normalizedExpected = target.getChecksum().trim().toLowerCase(Locale.ROOT);
        StreamVerificationOutcome outcome = streamAndDigestObject(
                target.getS3Key(), normalizedExpected, target.getSize());
        if (outcome.verified()) {
            return outcome;
        }
        if (outcome.failureReason() == IntegrityFailureReason.STORAGE_READ_FAILURE) {
            recordVerificationFailureAudit(file.getOwner().getId(), actorId, file.getId(),
                    target.getId(), null, IntegrityFailureReason.STORAGE_READ_FAILURE, outcome.message());
            throw new StorageException(outcome.message());
        }

        recordCorruptionDetected(
                file.getOwner().getId(), actorId, file.getId(), target.getId(), null,
                target.getS3Key(), file.getOriginalName(), outcome.failureReason(),
                normalizedExpected, outcome.computedChecksum(), target.getSize(), outcome.actualSizeBytes(),
                outcome.message(), "VERSION_RESTORE");

        if (!outcome.objectExists()) {
            throw IntegrityViolationException.missingObject(
                    "Version restore aborted: backing storage object is missing.",
                    file.getId(),
                    null);
        }
        throw IntegrityViolationException.corrupted(
                "Version restore aborted before commit: " + outcome.message(),
                outcome.failureReason(),
                file.getId(),
                null,
                normalizedExpected,
                outcome.computedChecksum());
    }

    /**
     * Explicit owner-accepted baseline for legacy UNVERIFIED items lacking a valid baseline.
     * Refuses items already known to be CORRUPTED.
     */
    public IntegrityVerificationReportResponse acceptFileBaseline(Long fileId, Long ownerId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new InvalidRequestException("Acceptance reason is required.");
        }
        File file = fileRepository.findByIdAndOwnerId(fileId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
        if (file.getIntegrityStatus() == IntegrityStatus.CORRUPTED) {
            throw IntegrityViolationException.corrupted(
                    "Cannot accept a new baseline on a file already marked CORRUPTED.",
                    IntegrityFailureReason.CHECKSUM_MISMATCH, fileId, null, file.getChecksum(), null);
        }

        StreamVerificationOutcome outcome = streamAndDigestObject(file.getS3Key(), null, null);
        if (!outcome.objectExists()) {
            throw IntegrityViolationException.missingObject(
                    "Cannot establish baseline: backing object is missing.", fileId, null);
        }
        if (outcome.failureReason() != IntegrityFailureReason.NONE && outcome.computedChecksum() == null) {
            throw new StorageException(outcome.message());
        }

        Instant now = currentTimestamp();
        String newSha = outcome.computedChecksum();
        long newSize = outcome.actualSizeBytes();
        String trimmedReason = truncate(reason.trim(), MAX_MESSAGE_LENGTH);

        requiresNewTx.executeWithoutResult(tx -> {
            File locked = fileRepository.findByIdAndOwnerId(fileId, ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("File not found"));
            if (locked.getIntegrityStatus() == IntegrityStatus.CORRUPTED) {
                throw IntegrityViolationException.corrupted(
                        "Cannot accept a new baseline on a file already marked CORRUPTED.",
                        IntegrityFailureReason.CHECKSUM_MISMATCH, fileId, null, locked.getChecksum(), null);
            }
            locked.setChecksum(newSha);
            locked.setSize(newSize);
            locked.setChecksumAlgorithm("SHA-256");
            locked.setIntegrityStatus(IntegrityStatus.VERIFIED);
            locked.setLastVerifiedAt(now);
            locked.setIntegrityMessage("Owner accepted SHA-256 baseline (proves future consistency, not prior provenance): " + trimmedReason);
            fileRepository.save(locked);

            List<FileVersion> versions = fileVersionRepository.findByS3Key(locked.getS3Key());
            for (FileVersion fv : versions) {
                fv.setChecksum(newSha);
                fv.setSize(newSize);
                fv.setChecksumAlgorithm("SHA-256");
                fv.setIntegrityStatus(IntegrityStatus.VERIFIED);
                fv.setLastVerifiedAt(now);
                fv.setIntegrityMessage("Owner accepted baseline: " + trimmedReason);
                fileVersionRepository.save(fv);
            }

            List<RecoveryCheckpoint> checkpoints = checkpointRepository.findByOwnerIdAndS3KeyAndRecoveryStatusNot(
                    ownerId, locked.getS3Key(), CheckpointRecoveryStatus.EXPIRED);
            for (RecoveryCheckpoint cp : checkpoints) {
                cp.setExpectedChecksum(newSha);
                cp.setSizeBytes(newSize);
                cp.setIntegrityStatus(IntegrityStatus.VERIFIED);
                cp.setLastFailureReason(IntegrityFailureReason.NONE);
                cp.setLastVerifiedAt(now);
                cp.setLastErrorMessage("Owner accepted baseline: " + trimmedReason);
                checkpointRepository.save(cp);
            }

            User actor = userRepository.findById(ownerId).orElse(null);
            if (actor != null) {
                activityLogService.log(actor, ActivityAction.BASELINE_ESTABLISHED,
                        "Established SHA-256 baseline for \"" + locked.getOriginalName() + "\"");
            }
            saveAudit(ownerId, ownerId, actor != null ? actor.getEmail() : null,
                    RecoveryAuditAction.BASELINE_ACCEPTED, null, fileId, null, null, null,
                    IntegrityStatus.VERIFIED, IntegrityFailureReason.NONE, newSha,
                    "Explicit owner baseline accepted for \"" + locked.getOriginalName() + "\": " + trimmedReason, now);
        });

        Optional<S3Service.ObjectInspectionResult> meta = inspectBestEffort(file.getS3Key());
        return new IntegrityVerificationReportResponse(
                null, fileId, null, file.getOriginalName(),
                true, IntegrityStatus.VERIFIED, IntegrityFailureReason.NONE,
                "SHA-256", newSha, newSha, newSize, newSize,
                true,
                meta.filter(m -> "FULL_OBJECT".equalsIgnoreCase(m.checksumType()))
                        .map(m -> decodeBase64ChecksumToHex(m.checksumSha256())).orElse(null),
                meta.map(S3Service.ObjectInspectionResult::checksumType).orElse(null),
                meta.map(S3Service.ObjectInspectionResult::eTag).orElse(null),
                false, null, now,
                "Baseline accepted (" + newSha + "). Establishes future consistency monitoring for this file.");
    }

    public IntegrityIncident resolveIncident(Long incidentId, Long ownerId, String notes) {
        return requiresNewTx.execute(tx -> {
            IntegrityIncident incident = incidentRepository.findByIdAndOwnerId(incidentId, ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Integrity incident not found"));
            if (incident.getStatus() == IntegrityIncidentStatus.RESOLVED) {
                return incident;
            }
            Instant now = currentTimestamp();
            incident.setStatus(IntegrityIncidentStatus.RESOLVED);
            incident.setDedupKey(null);
            incident.setResolvedAt(now);
            incident.setResolutionNotes(truncate(
                    notes != null && !notes.isBlank() ? notes.trim() : "Acknowledged and resolved by owner.",
                    MAX_MESSAGE_LENGTH));
            IntegrityIncident saved = incidentRepository.save(incident);

            User actor = userRepository.findById(ownerId).orElse(null);
            saveAudit(ownerId, ownerId, actor != null ? actor.getEmail() : null,
                    RecoveryAuditAction.INCIDENT_RESOLVED, saved.getCheckpointId(), saved.getFileId(),
                    saved.getFileVersionId(), null, null, null, saved.getFailureReason(),
                    saved.getExpectedChecksum(),
                    "Resolved integrity incident #" + saved.getId() + ": " + saved.getResolutionNotes(), now);
            return saved;
        });
    }

    public StreamVerificationOutcome streamAndDigestObject(String s3Key,
                                                           String normalizedExpectedChecksum,
                                                           Long expectedSizeBytes) {
        return streamAndDigestObjectWithIdentity(s3Key, normalizedExpectedChecksum, expectedSizeBytes, false);
    }

    private StreamVerificationOutcome streamAndDigestObjectWithIdentity(String s3Key,
                                                                        String normalizedExpectedChecksum,
                                                                        Long expectedSizeBytes,
                                                                        boolean requirePinningIdentity) {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
        }

        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        long totalBytes = 0L;
        String observedETag = null;
        String observedVersionId = null;
        String observedLocalIdentity = null;

        S3Service.PinnedObjectStream opened = null;
        InputStream stream = null;
        try {
            opened = s3Service.openObjectWithIdentity(s3Key);
            if (opened != null) {
                stream = opened.stream();
                observedETag = normalizeBlankToNull(opened.eTag());
                observedVersionId = normalizeRealS3VersionId(opened.versionId());
                observedLocalIdentity = normalizeBlankToNull(opened.localIdentityToken());
            } else if (!requirePinningIdentity) {
                stream = s3Service.getObjectStream(s3Key);
            }

            if (stream == null) {
                return new StreamVerificationOutcome(false, false, IntegrityFailureReason.STORAGE_READ_FAILURE,
                        null, 0L, "Storage stream unavailable for key " + s3Key + ".");
            }
            int read;
            while ((read = stream.read(buffer)) != -1) {
                if (read > 0) {
                    md.update(buffer, 0, read);
                    totalBytes += read;
                }
            }
        } catch (RuntimeException openOrReadEx) {
            if (isMissingObjectException(openOrReadEx)) {
                return new StreamVerificationOutcome(false, false, IntegrityFailureReason.MISSING_OBJECT,
                        null, 0L, "Backing storage object was not found for key " + s3Key + ".");
            }
            if (isAeadMismatch(openOrReadEx)) {
                return new StreamVerificationOutcome(false, true, IntegrityFailureReason.CHECKSUM_MISMATCH,
                        null, totalBytes, "Encrypted storage authentication tag mismatch (object tampering detected).");
            }
            return new StreamVerificationOutcome(false, true, IntegrityFailureReason.STORAGE_READ_FAILURE,
                    null, totalBytes, "Storage read failure after " + totalBytes + " byte(s): " + openOrReadEx.getMessage());
        } catch (IOException ioEx) {
            if (isAeadMismatch(ioEx)) {
                return new StreamVerificationOutcome(false, true, IntegrityFailureReason.CHECKSUM_MISMATCH,
                        null, totalBytes, "Encrypted storage authentication tag mismatch during decryption.");
            }
            return new StreamVerificationOutcome(false, true, IntegrityFailureReason.STORAGE_READ_FAILURE,
                    null, totalBytes, "I/O error streaming storage object after " + totalBytes + " byte(s): " + ioEx.getMessage());
        } finally {
            closeStreamQuietly(stream);
        }

        String computedHex = HEX.formatHex(md.digest());
        if (normalizedExpectedChecksum == null) {
            return new StreamVerificationOutcome(false, true, IntegrityFailureReason.NONE,
                    computedHex, totalBytes, "Computed SHA-256 digest without baseline comparison.",
                    observedETag, observedVersionId, observedLocalIdentity);
        }

        if (expectedSizeBytes != null && expectedSizeBytes >= 0 && totalBytes != expectedSizeBytes) {
            return new StreamVerificationOutcome(false, true, IntegrityFailureReason.SIZE_MISMATCH,
                    computedHex, totalBytes,
                    "Size mismatch: expected " + expectedSizeBytes + " bytes but storage holds " + totalBytes + " bytes.",
                    observedETag, observedVersionId, observedLocalIdentity);
        }

        if (!computedHex.equals(normalizedExpectedChecksum)) {
            return new StreamVerificationOutcome(false, true, IntegrityFailureReason.CHECKSUM_MISMATCH,
                    computedHex, totalBytes,
                    "SHA-256 mismatch: expected " + normalizedExpectedChecksum + ", got " + computedHex + ".",
                    observedETag, observedVersionId, observedLocalIdentity);
        }

        if (requirePinningIdentity) {
            boolean identityPresent = s3Service.isS3Mode()
                    ? (observedETag != null || observedVersionId != null)
                    : observedLocalIdentity != null;
            if (!identityPresent) {
                return new StreamVerificationOutcome(false, true, IntegrityFailureReason.CHECKSUM_MISMATCH,
                        computedHex, totalBytes,
                        "Refusing unpinned download delivery: storage did not supply VersionId, ETag, or local identity for key " + s3Key + ".",
                        observedETag, observedVersionId, observedLocalIdentity);
            }
        }

        return new StreamVerificationOutcome(true, true, IntegrityFailureReason.NONE,
                computedHex, totalBytes,
                "SHA-256 verified cleanly across " + totalBytes + " byte(s).",
                observedETag, observedVersionId, observedLocalIdentity);
    }

    private void recordVerificationPassed(Long ownerId,
                                          Long actorId,
                                          Long fileId,
                                          Long versionId,
                                          Long checkpointId,
                                          String s3Key,
                                          String originalName,
                                          String computedChecksum,
                                          long bytesRead,
                                          String operation,
                                          boolean logActivity,
                                          boolean autoResolveMatchingIncident) {
        Instant now = currentTimestamp();
        try {
            requiresNewTx.executeWithoutResult(tx -> {
                String msg = "Verified SHA-256 (" + bytesRead + " bytes) during " + operation;
                if (fileId != null) {
                    fileRepository.findByIdAndOwnerId(fileId, ownerId).ifPresent(f -> {
                        if (s3Key.equals(f.getS3Key())) {
                            f.setIntegrityStatus(IntegrityStatus.VERIFIED);
                            f.setLastVerifiedAt(now);
                            f.setIntegrityMessage(truncate(msg, MAX_MESSAGE_LENGTH));
                            fileRepository.save(f);
                        }
                    });
                }
                List<FileVersion> versions = fileVersionRepository.findByS3Key(s3Key);
                for (FileVersion fv : versions) {
                    if (fv.getFile().getOwner().getId().equals(ownerId)) {
                        fv.setIntegrityStatus(IntegrityStatus.VERIFIED);
                        fv.setLastVerifiedAt(now);
                        fv.setIntegrityMessage(truncate(msg, MAX_MESSAGE_LENGTH));
                        fileVersionRepository.save(fv);
                    }
                }
                List<RecoveryCheckpoint> checkpoints = checkpointRepository.findByOwnerIdAndS3KeyAndRecoveryStatusNot(
                        ownerId, s3Key, CheckpointRecoveryStatus.EXPIRED);
                for (RecoveryCheckpoint cp : checkpoints) {
                    cp.setIntegrityStatus(IntegrityStatus.VERIFIED);
                    cp.setLastFailureReason(IntegrityFailureReason.NONE);
                    cp.setLastErrorMessage(null);
                    cp.setLastVerifiedAt(now);
                    checkpointRepository.save(cp);
                }

                if (autoResolveMatchingIncident) {
                    List<IntegrityIncident> openIncidents = incidentRepository.findByOwnerIdAndS3KeyAndStatus(
                            ownerId, s3Key, IntegrityIncidentStatus.OPEN);
                    for (IntegrityIncident inc : openIncidents) {
                        inc.setStatus(IntegrityIncidentStatus.RESOLVED);
                        inc.setDedupKey(null);
                        inc.setResolvedAt(now);
                        inc.setResolutionNotes("Resolved automatically after full SHA-256 verification passed.");
                        incidentRepository.save(inc);
                    }
                }

                Long effectiveActorId = actorId != null ? actorId : ownerId;
                User actor = effectiveActorId != null ? userRepository.findById(effectiveActorId).orElse(null) : null;
                if (logActivity && actor != null) {
                    activityLogService.log(actor, ActivityAction.INTEGRITY_VERIFIED,
                            "Verified SHA-256 integrity of \"" + originalName + "\"");
                }
                saveAudit(ownerId, effectiveActorId != null ? effectiveActorId : ownerId,
                        actor != null ? actor.getEmail() : null,
                        RecoveryAuditAction.VERIFICATION_PASSED,
                        checkpointId, fileId, versionId, null, null,
                        IntegrityStatus.VERIFIED, IntegrityFailureReason.NONE, computedChecksum,
                        truncate("SHA-256 verification passed (" + operation + "): " + bytesRead + " byte(s).", MAX_DETAILS_LENGTH),
                        now);
            });
        } catch (RuntimeException ex) {
            log.warn("Could not persist verification success for key {}: {}", s3Key, ex.getMessage());
        }
    }

    public Long recordCorruptionDetected(Long ownerId,
                                         Long actorId,
                                         Long fileId,
                                         Long versionId,
                                         Long checkpointId,
                                         String s3Key,
                                         String originalName,
                                         IntegrityFailureReason reason,
                                         String expectedChecksum,
                                         String actualChecksum,
                                         Long expectedSize,
                                         Long actualSize,
                                         String detail,
                                         String operation) {
        Instant now = currentTimestamp();
        String safeDetail = truncate(detail, MAX_DETAILS_LENGTH);
        String shortMsg = truncate(detail, MAX_MESSAGE_LENGTH);

        return requiresNewTx.execute(tx -> {
            if (fileId != null) {
                fileRepository.findByIdAndOwnerId(fileId, ownerId).ifPresent(f -> {
                    if (s3Key.equals(f.getS3Key())) {
                        f.setIntegrityStatus(IntegrityStatus.CORRUPTED);
                        f.setLastVerifiedAt(now);
                        f.setIntegrityMessage(shortMsg);
                        fileRepository.save(f);
                    }
                });
            }
            List<FileVersion> versions = fileVersionRepository.findByS3Key(s3Key);
            for (FileVersion fv : versions) {
                if (fv.getFile().getOwner().getId().equals(ownerId)) {
                    fv.setIntegrityStatus(IntegrityStatus.CORRUPTED);
                    fv.setLastVerifiedAt(now);
                    fv.setIntegrityMessage(shortMsg);
                    fileVersionRepository.save(fv);
                }
            }
            List<RecoveryCheckpoint> checkpoints = checkpointRepository.findByOwnerIdAndS3KeyAndRecoveryStatusNot(
                    ownerId, s3Key, CheckpointRecoveryStatus.EXPIRED);
            for (RecoveryCheckpoint cp : checkpoints) {
                cp.setIntegrityStatus(IntegrityStatus.CORRUPTED);
                cp.setLastFailureReason(reason);
                cp.setLastErrorMessage(shortMsg);
                cp.setLastVerifiedAt(now);
                checkpointRepository.save(cp);
            }

            IntegrityIncident savedIncident = upsertOpenIncident(
                    ownerId, fileId, versionId, checkpointId, s3Key, originalName,
                    reason, expectedChecksum, actualChecksum, expectedSize, actualSize, safeDetail, operation, now);

            Long effectiveActorId = actorId != null ? actorId : ownerId;
            User actor = effectiveActorId != null ? userRepository.findById(effectiveActorId).orElse(null) : null;
            User owner = userRepository.findById(ownerId).orElse(actor);
            if (owner != null) {
                activityLogService.log(owner, ActivityAction.INTEGRITY_CORRUPTION_DETECTED,
                        "Integrity failure (" + reason + ") detected for \"" + originalName + "\"");
            }
            saveAudit(ownerId, effectiveActorId != null ? effectiveActorId : ownerId,
                    actor != null ? actor.getEmail() : null,
                    RecoveryAuditAction.CORRUPTION_DETECTED,
                    savedIncident.getCheckpointId(), savedIncident.getFileId(), savedIncident.getFileVersionId(),
                    null, null, IntegrityStatus.CORRUPTED, reason, actualChecksum,
                    safeDetail, now);
            return savedIncident.getId();
        });
    }

    private IntegrityIncident upsertOpenIncident(Long ownerId,
                                                   Long fileId,
                                                   Long versionId,
                                                   Long checkpointId,
                                                   String s3Key,
                                                   String originalName,
                                                   IntegrityFailureReason reason,
                                                   String expectedChecksum,
                                                   String actualChecksum,
                                                   Long expectedSize,
                                                   Long actualSize,
                                                   String detail,
                                                   String operation,
                                                   Instant now) {
        String dedupKey = buildIncidentDedupKey(ownerId, s3Key, reason);
        Optional<IntegrityIncident> existingOpt = incidentRepository.findFirstByDedupKey(dedupKey);
        if (existingOpt.isPresent()) {
            IntegrityIncident existing = existingOpt.get();
            existing.setOccurrenceCount(existing.getOccurrenceCount() + 1);
            existing.setLastDetectedAt(now);
            existing.setOperation(operation);
            if (actualChecksum != null) {
                existing.setActualChecksum(actualChecksum);
            }
            if (actualSize != null) {
                existing.setActualSizeBytes(actualSize);
            }
            if (fileId != null && existing.getFileId() == null) {
                existing.setFileId(fileId);
            }
            if (checkpointId != null && existing.getCheckpointId() == null) {
                existing.setCheckpointId(checkpointId);
            }
            existing.setDetails(detail);
            return incidentRepository.save(existing);
        }

        IntegrityIncident incident = new IntegrityIncident();
        incident.setOwnerId(ownerId);
        incident.setDedupKey(dedupKey);
        incident.setFileId(fileId);
        incident.setFileVersionId(versionId);
        incident.setCheckpointId(checkpointId);
        incident.setOriginalName(originalName != null ? originalName : "unknown");
        incident.setS3Key(s3Key);
        incident.setOperation(operation);
        incident.setFailureReason(reason);
        incident.setExpectedChecksum(expectedChecksum);
        incident.setActualChecksum(actualChecksum);
        incident.setExpectedSizeBytes(expectedSize);
        incident.setActualSizeBytes(actualSize);
        incident.setStatus(IntegrityIncidentStatus.OPEN);
        incident.setOccurrenceCount(1);
        incident.setDetails(detail);
        incident.setFirstDetectedAt(now);
        incident.setLastDetectedAt(now);
        try {
            return incidentRepository.saveAndFlush(incident);
        } catch (DataIntegrityViolationException raceEx) {
            return incidentRepository.findFirstByDedupKey(dedupKey)
                    .map(existing -> {
                        existing.setOccurrenceCount(existing.getOccurrenceCount() + 1);
                        existing.setLastDetectedAt(now);
                        existing.setDetails(detail);
                        return incidentRepository.save(existing);
                    })
                    .orElseThrow(() -> raceEx);
        }
    }

    private void recordVerificationFailureAudit(Long ownerId,
                                                Long actorId,
                                                Long fileId,
                                                Long versionId,
                                                Long checkpointId,
                                                IntegrityFailureReason reason,
                                                String detail) {
        if (ownerId == null) {
            return;
        }
        Instant now = currentTimestamp();
        try {
            requiresNewTx.executeWithoutResult(tx -> {
                Long effectiveActorId = actorId != null ? actorId : ownerId;
                User actor = userRepository.findById(effectiveActorId).orElse(null);
                saveAudit(ownerId, effectiveActorId, actor != null ? actor.getEmail() : null,
                        RecoveryAuditAction.VERIFICATION_FAILED, checkpointId, fileId, versionId,
                        null, null, null, reason, null, truncate(detail, MAX_DETAILS_LENGTH), now);
            });
        } catch (RuntimeException ex) {
            log.warn("Could not save verification failure audit: {}", ex.getMessage());
        }
    }

    private void recordRestoreAbortedAudit(Long ownerId,
                                           Long actorId,
                                           RecoveryCheckpoint cp,
                                           IntegrityFailureReason reason,
                                           String detail) {
        Instant now = currentTimestamp();
        try {
            requiresNewTx.executeWithoutResult(tx -> {
                Long effectiveActorId = actorId != null ? actorId : ownerId;
                User actor = userRepository.findById(effectiveActorId).orElse(null);
                saveAudit(ownerId, effectiveActorId, actor != null ? actor.getEmail() : null,
                        RecoveryAuditAction.RESTORE_ABORTED_INTEGRITY,
                        cp.getId(), cp.getSourceFileId(), cp.getSourceFileVersionId(), null, null,
                        IntegrityStatus.CORRUPTED, reason, null,
                        truncate("Aborted restore for checkpoint #" + cp.getId() + ": " + detail, MAX_DETAILS_LENGTH),
                        now);
            });
        } catch (RuntimeException ex) {
            log.warn("Could not save restore-aborted audit: {}", ex.getMessage());
        }
    }

    private void saveAudit(Long ownerId,
                           Long actorId,
                           String actorEmail,
                           RecoveryAuditAction action,
                           Long checkpointId,
                           Long fileId,
                           Long fileVersionId,
                           Long restoredFileId,
                           Integer restoredVersionNumber,
                           IntegrityStatus status,
                           IntegrityFailureReason reason,
                           String verifiedChecksum,
                           String details,
                           Instant now) {
        RecoveryAuditLog entry = new RecoveryAuditLog();
        entry.setOwnerId(ownerId);
        entry.setActorId(actorId);
        entry.setActorEmail(actorEmail);
        entry.setAction(action);
        entry.setCheckpointId(checkpointId);
        entry.setFileId(fileId);
        entry.setFileVersionId(fileVersionId);
        entry.setRestoredFileId(restoredFileId);
        entry.setRestoredVersionNumber(restoredVersionNumber);
        entry.setIntegrityStatus(status);
        entry.setFailureReason(reason);
        entry.setVerifiedChecksum(verifiedChecksum);
        entry.setDetails(truncate(details, MAX_DETAILS_LENGTH));
        entry.setOccurredAt(now);
        auditLogRepository.save(entry);
    }

    private Optional<S3Service.ObjectInspectionResult> inspectBestEffort(String s3Key) {
        try {
            return s3Service.inspectObjectMetadata(s3Key);
        } catch (RuntimeException ex) {
            log.debug("Metadata inspection unavailable for {}: {}", s3Key, ex.getMessage());
            return Optional.empty();
        }
    }

    static String decodeBase64ChecksumToHex(String base64) {
        if (base64 == null || base64.isBlank()) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(base64.trim());
            if (raw.length != 32) {
                return null;
            }
            return HEX.formatHex(raw);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private String buildIncidentDedupKey(Long ownerId, String s3Key, IntegrityFailureReason reason) {
        String keyPart = s3Key != null ? s3Key : "";
        String combined = ownerId + ":" + reason.name() + ":" + keyPart;
        if (combined.length() <= 180) {
            return combined;
        }
        String suffix = Integer.toHexString(keyPart.hashCode());
        return ownerId + ":" + reason.name() + ":" + keyPart.substring(0, 120) + ":" + suffix;
    }

    private boolean isMissingObjectException(Throwable t) {
        Throwable cursor = t;
        int depth = 0;
        while (cursor != null && depth < 12) {
            if (cursor instanceof NoSuchFileException || cursor instanceof FileNotFoundException) {
                return true;
            }
            if (cursor instanceof S3Exception s3Ex) {
                String code = s3Ex.awsErrorDetails() != null ? s3Ex.awsErrorDetails().errorCode() : "";
                if (s3Ex.statusCode() == 404 || "NoSuchKey".equalsIgnoreCase(code)) {
                    return true;
                }
            }
            String msg = cursor.getMessage();
            if (msg != null && (msg.contains("NoSuchKey") || msg.contains("was not found in AWS S3"))) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    private boolean isAeadMismatch(Throwable t) {
        Throwable cursor = t;
        int depth = 0;
        while (cursor != null && depth < 12) {
            if (cursor instanceof AEADBadTagException) {
                return true;
            }
            if (cursor.getMessage() != null && cursor.getMessage().toLowerCase(Locale.ROOT).contains("tag mismatch")) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    private Instant currentTimestamp() {
        return Instant.now(clock);
    }

    private String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private String normalizeBlankToNull(String s) {
        if (s == null) {
            return null;
        }
        String trimmed = s.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String normalizeRealS3VersionId(String s) {
        String clean = normalizeBlankToNull(s);
        if (clean == null || "null".equalsIgnoreCase(clean) || clean.startsWith("local-")) {
            return null;
        }
        return clean;
    }
}
