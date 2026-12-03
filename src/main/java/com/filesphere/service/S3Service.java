package com.filesphere.service;

import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.exception.StorageException;
import com.filesphere.exception.StoragePreconditionFailedException;
import com.filesphere.util.FileUtils;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Storage abstraction supporting both AWS S3 ("s3" provider) via AWS SDK v2
 * and AES-256-GCM encrypted local storage ("local" provider for dev/testing).
 */
@Service
public class S3Service {

    public record CompletedPartInfo(int partNumber, String eTag) {
    }

    public record LocalPartUploadResult(String eTag, long sizeBytes) {
    }

    public record AssembledObjectResult(String versionId, String eTag, long sizeBytes) {
    }

    public record ObjectInspectionResult(
            String key,
            long sizeBytes,
            String eTag,
            String versionId,
            String contentType,
            boolean filesphereManaged,
            Instant lastModified,
            String serverSideEncryption,
            String checksumSha256,
            String checksumType) {
        public ObjectInspectionResult(
                String key,
                long sizeBytes,
                String eTag,
                String versionId,
                String contentType,
                boolean filesphereManaged,
                Instant lastModified,
                String serverSideEncryption) {
            this(key, sizeBytes, eTag, versionId, contentType, filesphereManaged,
                    lastModified, serverSideEncryption, null, null);
        }
    }

    /**
     * Opened storage stream along with observed object identity validators
     * used to pin follow-up delivery reads against TOCTOU object replacement.
     */
    public record PinnedObjectStream(
            InputStream stream,
            String eTag,
            String versionId,
            long contentLength,
            String checksumSha256,
            String checksumType,
            String localIdentityToken) {
    }

    public record CompletedMultipartResult(String versionId, String eTag, long sizeBytes, String checksum) {
        public CompletedMultipartResult(String versionId, long sizeBytes, String checksum) {
            this(versionId, null, sizeBytes, checksum);
        }
    }

    public record UploadedPartInfo(int partNumber, String eTag, long sizeBytes) {
    }

    private static final Logger log = LoggerFactory.getLogger(S3Service.class);

    // Retained "CVLT1" marker intentionally for local encrypted-file compatibility.
    private static final byte[] MAGIC = "CVLT1".getBytes(StandardCharsets.US_ASCII);
    private static final int NONCE_LENGTH = 12;
    private static final int TAG_LENGTH_BITS = 128;
    private static final int STREAM_BUFFER_SIZE = 64 * 1024;
    private static final String PROVIDER_S3 = "s3";

    private final S3Client s3Client;
    private final S3Presigner s3Presigner;
    private final String storageProvider;
    private final String bucketName;
    private final String kmsKeyId;
    private final Path storageRoot;
    private final String explicitEncryptionKey;
    private final SecureRandom secureRandom = new SecureRandom();

    public S3Service() {
        this(null, null, "local", "", "", "filesphere-storage", null);
    }

    public S3Service(
            S3Client s3Client,
            S3Presigner s3Presigner,
            String storageProvider,
            String bucketName,
            String kmsKeyId,
            String localDir) {
        this(s3Client, s3Presigner, storageProvider, bucketName, kmsKeyId, localDir, null);
    }

    @Autowired
    S3Service(
            @Autowired(required = false) S3Client s3Client,
            @Autowired(required = false) S3Presigner s3Presigner,
            @Value("${app.storage.provider:local}") String storageProvider,
            @Value("${aws.s3.bucket-name:}") String bucketName,
            @Value("${aws.s3.kms-key-id:}") String kmsKeyId,
            @Value("${app.storage.local-dir:filesphere-storage}") String localDir,
            @Value("${app.storage.local-encryption-key:}") String explicitEncryptionKey) {
        this.s3Client = s3Client;
        this.s3Presigner = s3Presigner;
        this.storageProvider = (storageProvider != null && !storageProvider.isBlank())
                ? storageProvider.trim().toLowerCase()
                : "local";
        this.bucketName = bucketName != null ? bucketName.trim() : "";
        this.kmsKeyId = kmsKeyId != null ? kmsKeyId.trim() : "";
        String rootDir = (localDir != null && !localDir.isBlank()) ? localDir.trim() : "filesphere-storage";
        this.storageRoot = Paths.get(rootDir).toAbsolutePath().normalize();
        this.explicitEncryptionKey = explicitEncryptionKey;
        initStorage();
    }

    @PostConstruct
    void initStorage() {
        if (isS3Mode()) {
            if (bucketName.isEmpty()) {
                throw new IllegalStateException("AWS_S3_BUCKET_NAME must be configured when STORAGE_PROVIDER=s3.");
            }
            if (s3Client == null || s3Presigner == null) {
                throw new IllegalStateException("S3Client and S3Presigner beans are required when STORAGE_PROVIDER=s3.");
            }
        } else if ("local".equals(storageProvider)) {
            try {
                Files.createDirectories(storageRoot);
            } catch (IOException e) {
                throw new StorageException("Could not create local storage folder.", e);
            }
        } else {
            throw new IllegalStateException("Unsupported app.storage.provider value: " + storageProvider);
        }
    }

    public boolean isS3Mode() {
        return PROVIDER_S3.equalsIgnoreCase(storageProvider);
    }

    public String getStorageProvider() {
        return storageProvider;
    }

    public String getUploadMode() {
        return isS3Mode() ? "S3_PRESIGNED" : "SERVER_CHUNKED";
    }

    public String uploadObject(String key, byte[] content, String contentType) {
        if (isS3Mode()) {
            return uploadToS3(key, content, contentType);
        }
        return uploadLocally(key, content);
    }

    public void deleteObject(String key) {
        if (isS3Mode()) {
            try {
                s3Client.deleteObject(DeleteObjectRequest.builder()
                        .bucket(bucketName)
                        .key(key)
                        .build());
            } catch (SdkException e) {
                throw translateS3Exception("delete object", e);
            }
            return;
        }
        try {
            Files.deleteIfExists(resolveKey(key));
        } catch (IOException e) {
            throw new StorageException("Could not delete the local file.", e);
        }
    }

    public InputStream getObjectStream(String key) {
        if (isS3Mode()) {
            try {
                ResponseInputStream<GetObjectResponse> response = s3Client.getObject(
                        GetObjectRequest.builder()
                                .bucket(bucketName)
                                .key(key)
                                .build());
                return response;
            } catch (SdkException e) {
                throw translateS3Exception("download object", e);
            }
        }
        return getLocalDecryptedStream(key);
    }

    /**
     * Opens an object stream while capturing storage-level identity metadata
     * (ETag, real S3 VersionId, native AWS checksum headers, or local encrypted
     * file size/mtime/GCM-nonce identity token).
     */
    public PinnedObjectStream openObjectWithIdentity(String key) {
        if (isS3Mode()) {
            try {
                ResponseInputStream<GetObjectResponse> response = s3Client.getObject(
                        GetObjectRequest.builder()
                                .bucket(bucketName)
                                .key(key)
                                .checksumMode(ChecksumMode.ENABLED)
                                .build());
                return toPinnedObjectStream(response);
            } catch (SdkException e) {
                throw translateS3Exception("download object", e);
            }
        }
        return openLocalDecryptedWithIdentity(key);
    }

    /**
     * Opens an object stream strictly pinned to a previously verified object identity.
     * In S3 mode, applies {@code VersionId} (real S3 version IDs only) and/or {@code If-Match}
     * ({@code ETag}) and validates returned response identity headers fail-closed.
     */
    public PinnedObjectStream openPinnedObjectStream(String key,
                                                     String pinnedVersionId,
                                                     String pinnedETag,
                                                     String pinnedLocalIdentity) {
        if (isS3Mode()) {
            String expectedVersionId = normalizeRealS3VersionId(pinnedVersionId);
            String expectedETag = normalizeQuotedEtag(pinnedETag);
            if (expectedVersionId == null && expectedETag == null) {
                throw new StoragePreconditionFailedException(
                        "Refusing unpinned S3 delivery: missing both ETag and VersionId for key " + key + ".");
            }

            GetObjectRequest.Builder builder = GetObjectRequest.builder()
                    .bucket(bucketName)
                    .key(key)
                    .checksumMode(ChecksumMode.ENABLED);
            if (expectedVersionId != null) {
                builder.versionId(expectedVersionId);
            }
            if (expectedETag != null) {
                builder.ifMatch(expectedETag);
            }

            ResponseInputStream<GetObjectResponse> response;
            try {
                response = s3Client.getObject(builder.build());
            } catch (S3Exception e) {
                int status = e.statusCode();
                String code = e.awsErrorDetails() != null && e.awsErrorDetails().errorCode() != null
                        ? e.awsErrorDetails().errorCode()
                        : "";
                if (status == 412
                        || "PreconditionFailed".equalsIgnoreCase(code)
                        || "NoSuchVersion".equalsIgnoreCase(code)) {
                    throw new StoragePreconditionFailedException(
                            "Backing S3 object identity changed before delivery (HTTP " + status + ").", e);
                }
                throw translateS3Exception("download pinned object", e);
            } catch (SdkException e) {
                throw translateS3Exception("download pinned object", e);
            }

            PinnedObjectStream opened = toPinnedObjectStream(response);
            boolean etagMismatch = expectedETag != null
                    && (opened.eTag() == null || !expectedETag.equals(opened.eTag()));
            boolean versionMismatch = expectedVersionId != null
                    && (opened.versionId() == null || !expectedVersionId.equals(opened.versionId()));
            if (etagMismatch || versionMismatch) {
                try {
                    response.close();
                } catch (IOException ignored) {
                }
                throw new StoragePreconditionFailedException(
                        "Returned S3 object metadata did not match pinned VersionId/ETag for key " + key + ".");
            }
            return opened;
        }

        String expectedLocal = normalizeBlankToNull(pinnedLocalIdentity);
        if (expectedLocal == null) {
            throw new StoragePreconditionFailedException(
                    "Refusing unpinned local delivery: missing local encrypted object identity for key " + key + ".");
        }
        PinnedObjectStream opened = openLocalDecryptedWithIdentity(key);
        if (!expectedLocal.equals(opened.localIdentityToken())) {
            try {
                opened.stream().close();
            } catch (IOException ignored) {
            }
            throw new StoragePreconditionFailedException(
                    "Local encrypted storage object identity changed between verification and delivery.");
        }
        return opened;
    }

    private PinnedObjectStream toPinnedObjectStream(ResponseInputStream<GetObjectResponse> response) {
        GetObjectResponse meta = response.response();
        String actualETag = meta != null ? normalizeQuotedEtag(meta.eTag()) : null;
        String actualVersionId = meta != null ? normalizeRealS3VersionId(meta.versionId()) : null;
        long length = (meta != null && meta.contentLength() != null) ? meta.contentLength() : -1L;
        String sha256 = meta != null ? normalizeBlankToNull(meta.checksumSHA256()) : null;
        String checksumType = meta != null ? normalizeBlankToNull(meta.checksumTypeAsString()) : null;
        return new PinnedObjectStream(response, actualETag, actualVersionId, length, sha256, checksumType, null);
    }

    public String generatePresignedDownloadUrl(String key, Duration validFor, String downloadFilename) {
        if (!isS3Mode()) {
            throw new UnsupportedOperationException("Presigned download links require AWS S3.");
        }
        try {
            GetObjectRequest.Builder getBuilder = GetObjectRequest.builder()
                    .bucket(bucketName)
                    .key(key);

            if (downloadFilename != null && !downloadFilename.isBlank()) {
                String disposition = ContentDisposition.attachment()
                        .filename(downloadFilename, StandardCharsets.UTF_8)
                        .build()
                        .toString();
                getBuilder.responseContentDisposition(disposition);
            }

            GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                    .signatureDuration(validFor)
                    .getObjectRequest(getBuilder.build())
                    .build();

            PresignedGetObjectRequest presigned = s3Presigner.presignGetObject(presignRequest);
            return presigned.url().toString();
        } catch (SdkException e) {
            throw translateS3Exception("generate presigned download URL", e);
        }
    }

    public String initiateMultipartUpload(String key, String contentType) {
        if (isS3Mode()) {
            try {
                CreateMultipartUploadRequest.Builder builder = CreateMultipartUploadRequest.builder()
                        .bucket(bucketName)
                        .key(key)
                        .metadata(Map.of("filesphere-managed", "true"));

                if (contentType != null && !contentType.isBlank()) {
                    builder.contentType(contentType);
                }
                applySse(builder);

                CreateMultipartUploadResponse resp = s3Client.createMultipartUpload(builder.build());
                return resp.uploadId();
            } catch (SdkException e) {
                throw translateS3Exception("initiate multipart upload", e);
            }
        }

        String uploadId = "local-mp-" + UUID.randomUUID();
        try {
            Files.createDirectories(resolveLocalMultipartDir(uploadId));
            return uploadId;
        } catch (IOException e) {
            throw new StorageException("Could not initialize local multipart upload workspace.", e);
        }
    }

    public String generatePresignedPartUploadUrl(String key, String uploadId, int partNumber, Duration validFor) {
        if (!isS3Mode()) {
            throw new UnsupportedOperationException("Presigned part upload URLs require AWS S3.");
        }
        try {
            UploadPartRequest partRequest = UploadPartRequest.builder()
                    .bucket(bucketName)
                    .key(key)
                    .uploadId(uploadId)
                    .partNumber(partNumber)
                    .build();

            UploadPartPresignRequest presignRequest = UploadPartPresignRequest.builder()
                    .signatureDuration(validFor)
                    .uploadPartRequest(partRequest)
                    .build();

            PresignedUploadPartRequest presigned = s3Presigner.presignUploadPart(presignRequest);
            return presigned.url().toString();
        } catch (SdkException e) {
            throw translateS3Exception("generate presigned part URL", e);
        }
    }

    public LocalPartUploadResult uploadLocalMultipartPart(String uploadId, int partNumber, InputStream stream) {
        if (isS3Mode()) {
            throw new UnsupportedOperationException("Direct browser-to-S3 uploads do not proxy parts through the app.");
        }
        Path partDir = resolveLocalMultipartDir(uploadId);
        Path partFile = partDir.resolve(partFilename(partNumber));
        try {
            Files.createDirectories(partDir);
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            long totalBytes = 0L;
            byte[] buffer = new byte[STREAM_BUFFER_SIZE];

            try (OutputStream out = Files.newOutputStream(partFile)) {
                int read;
                while ((read = stream.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    md5.update(buffer, 0, read);
                    totalBytes += read;
                }
            }

            if (totalBytes <= 0) {
                Files.deleteIfExists(partFile);
                throw new InvalidRequestException("Uploaded part " + partNumber + " cannot be empty.");
            }
            return new LocalPartUploadResult("\"" + hexLower(md5.digest()) + "\"", totalBytes);
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new StorageException("Could not write local multipart upload part.", e);
        }
    }

    public CompletedMultipartResult completeMultipartUpload(String key,
                                                            String uploadId,
                                                            long expectedSize,
                                                            List<CompletedPartInfo> parts,
                                                            String expectedChecksum) {
        if (isS3Mode()) {
            return completeS3MultipartUpload(key, uploadId, expectedSize, parts, expectedChecksum);
        }
        return completeLocalMultipartUpload(key, uploadId, expectedSize, parts, expectedChecksum);
    }

    public AssembledObjectResult assembleS3OrReconcileMultipartUpload(String key,
                                                                      String uploadId,
                                                                      List<CompletedPartInfo> parts) {
        if (!isS3Mode()) {
            Optional<ObjectInspectionResult> existing = inspectObjectMetadata(key);
            if (existing.isPresent()) {
                ObjectInspectionResult info = existing.get();
                return new AssembledObjectResult(info.versionId(), info.eTag(), info.sizeBytes());
            }
            throw new ResourceNotFoundException("Local multipart object has not been assembled yet.");
        }
        return assembleS3MultipartObject(key, uploadId, parts);
    }

    public CompletedMultipartResult verifyCompletedMultipartObject(String key,
                                                                     long expectedSize,
                                                                     String expectedChecksum,
                                                                     boolean deleteOnIntegrityMismatch) {
        if (!isS3Mode()) {
            ObjectInspectionResult meta = inspectObjectMetadata(key)
                    .orElseThrow(() -> new ResourceNotFoundException("Completed object not found in local storage."));
            if (meta.sizeBytes() != expectedSize) {
                if (deleteOnIntegrityMismatch) {
                    try { Files.deleteIfExists(resolveKey(key)); } catch (IOException ignored) {}
                }
                throw new InvalidRequestException(
                        "Uploaded size (" + meta.sizeBytes() + " bytes) does not match declared size (" + expectedSize + " bytes).");
            }
            String checksum;
            try (InputStream in = getObjectStream(key)) {
                checksum = FileUtils.sha256Hex(in);
            } catch (IOException e) {
                throw new StorageException("Could not read local stored file during verification.", e);
            }
            if (expectedChecksum != null && !expectedChecksum.isBlank()
                    && !checksum.equalsIgnoreCase(expectedChecksum.trim())) {
                if (deleteOnIntegrityMismatch) {
                    try { Files.deleteIfExists(resolveKey(key)); } catch (IOException ignored) {}
                }
                throw new InvalidRequestException("Uploaded SHA-256 checksum does not match expected checksum.");
            }
            return new CompletedMultipartResult(meta.versionId(), meta.eTag(), meta.sizeBytes(), checksum);
        }

        ObjectInspectionResult head = inspectObjectMetadata(key)
                .orElseThrow(() -> new ResourceNotFoundException("Completed object not found in AWS S3."));
        return verifyS3ObjectMetadataAndChecksum(key, expectedSize, expectedChecksum, head, deleteOnIntegrityMismatch);
    }

    public Optional<ObjectInspectionResult> inspectObjectMetadata(String key) {
        if (isS3Mode()) {
            try {
                HeadObjectResponse head = s3Client.headObject(HeadObjectRequest.builder()
                        .bucket(bucketName)
                        .key(key)
                        .checksumMode(ChecksumMode.ENABLED)
                        .build());
                long size = head.contentLength() != null ? head.contentLength() : -1L;
                String eTag = normalizeQuotedEtag(head.eTag());
                boolean managed = head.metadata() != null
                        && "true".equalsIgnoreCase(head.metadata().get("filesphere-managed"));
                return Optional.of(new ObjectInspectionResult(
                        key,
                        size,
                        eTag,
                        head.versionId(),
                        head.contentType(),
                        managed,
                        head.lastModified(),
                        head.serverSideEncryptionAsString(),
                        head.checksumSHA256(),
                        head.checksumTypeAsString()));
            } catch (S3Exception e) {
                if (e.statusCode() == 404) {
                    return Optional.empty();
                }
                throw translateS3Exception("inspect object metadata", e);
            } catch (SdkException e) {
                throw translateS3Exception("inspect object metadata", e);
            }
        }

        Path target = resolveKey(key);
        if (!Files.exists(target) || !Files.isRegularFile(target)) {
            return Optional.empty();
        }
        long plainBytes = 0L;
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        try (InputStream in = getLocalDecryptedStream(key)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                plainBytes += read;
            }
        } catch (IOException e) {
            throw new StorageException("Could not inspect encrypted local file.", e);
        }
        try {
            return Optional.of(new ObjectInspectionResult(
                    key,
                    plainBytes,
                    null,
                    "local-existing",
                    null,
                    true,
                    Files.getLastModifiedTime(target).toInstant(),
                    "AES-256-GCM"));
        } catch (IOException e) {
            throw new StorageException("Could not read local file timestamp.", e);
        }
    }

    public List<ObjectInspectionResult> listManagedObjects(String prefix) {
        if (!isS3Mode()) {
            return List.of();
        }
        List<ObjectInspectionResult> results = new ArrayList<>();
        String continuationToken = null;
        try {
            do {
                ListObjectsV2Request.Builder req = ListObjectsV2Request.builder().bucket(bucketName);
                if (prefix != null && !prefix.isBlank()) {
                    req.prefix(prefix);
                }
                if (continuationToken != null) {
                    req.continuationToken(continuationToken);
                }
                ListObjectsV2Response page = s3Client.listObjectsV2(req.build());
                if (page.contents() != null) {
                    for (S3Object obj : page.contents()) {
                        if (obj.key() == null || obj.key().endsWith("/")) {
                            continue;
                        }
                        inspectObjectMetadata(obj.key()).ifPresent(results::add);
                    }
                }
                continuationToken = Boolean.TRUE.equals(page.isTruncated()) ? page.nextContinuationToken() : null;
            } while (continuationToken != null);
            return results;
        } catch (SdkException e) {
            throw translateS3Exception("list bucket objects", e);
        }
    }

    public void abortMultipartUpload(String key, String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return;
        }
        if (isS3Mode()) {
            try {
                s3Client.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                        .bucket(bucketName)
                        .key(key)
                        .uploadId(uploadId)
                        .build());
            } catch (S3Exception e) {
                if (e.statusCode() == 404) {
                    log.debug("S3 multipart upload {} for key {} already absent during abort", uploadId, key);
                    return;
                }
                throw translateS3Exception("abort multipart upload", e);
            } catch (SdkException e) {
                throw translateS3Exception("abort multipart upload", e);
            }
            return;
        }
        deleteLocalMultipartDir(uploadId);
    }

    public List<UploadedPartInfo> listUploadedParts(String key, String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return List.of();
        }
        if (isS3Mode()) {
            List<UploadedPartInfo> collected = new ArrayList<>();
            Integer nextMarker = null;
            try {
                while (true) {
                    ListPartsRequest.Builder req = ListPartsRequest.builder()
                            .bucket(bucketName)
                            .key(key)
                            .uploadId(uploadId);
                    if (nextMarker != null) {
                        req.partNumberMarker(nextMarker);
                    }
                    ListPartsResponse resp = s3Client.listParts(req.build());
                    if (resp.parts() != null) {
                        for (Part p : resp.parts()) {
                            String rawEtag = sanitizeEtag(p.eTag());
                            String normalizedEtag = rawEtag.isEmpty() ? "" : "\"" + rawEtag + "\"";
                            collected.add(new UploadedPartInfo(
                                    p.partNumber(),
                                    normalizedEtag,
                                    p.size() != null ? p.size() : 0L));
                        }
                    }
                    if (!Boolean.TRUE.equals(resp.isTruncated()) || resp.nextPartNumberMarker() == null) {
                        break;
                    }
                    nextMarker = resp.nextPartNumberMarker();
                }
                collected.sort(Comparator.comparingInt(UploadedPartInfo::partNumber));
                return collected;
            } catch (S3Exception e) {
                if (e.statusCode() == 404 || "NoSuchUpload".equalsIgnoreCase(
                        e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : "")) {
                    throw new ResourceNotFoundException("Multipart upload session no longer exists in AWS S3.");
                }
                throw translateS3Exception("list multipart upload parts", e);
            } catch (SdkException e) {
                throw translateS3Exception("list multipart upload parts", e);
            }
        }

        Path dir = resolveLocalMultipartDir(uploadId);
        if (!Files.exists(dir)) {
            throw new ResourceNotFoundException("Local multipart upload staging workspace not found.");
        }
        List<UploadedPartInfo> localParts = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            List<Path> partFiles = stream.filter(Files::isRegularFile).toList();
            for (Path partFile : partFiles) {
                String name = partFile.getFileName().toString();
                if (!name.startsWith("part-")) {
                    continue;
                }
                int partNum = Integer.parseInt(name.substring("part-".length()));
                long size = Files.size(partFile);
                if (size <= 0) {
                    continue;
                }
                MessageDigest md5 = MessageDigest.getInstance("MD5");
                byte[] buf = new byte[STREAM_BUFFER_SIZE];
                try (InputStream in = Files.newInputStream(partFile)) {
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        md5.update(buf, 0, read);
                    }
                }
                localParts.add(new UploadedPartInfo(partNum, "\"" + hexLower(md5.digest()) + "\"", size));
            }
            localParts.sort(Comparator.comparingInt(UploadedPartInfo::partNumber));
            return localParts;
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new StorageException("Could not inspect local multipart staging parts.", e);
        }
    }

    // ---------------- AWS S3 Helpers ----------------

    private String uploadToS3(String key, byte[] content, String contentType) {
        try {
            PutObjectRequest.Builder builder = PutObjectRequest.builder()
                    .bucket(bucketName)
                    .key(key)
                    .contentLength((long) content.length)
                    .checksumAlgorithm(ChecksumAlgorithm.SHA256)
                    .metadata(Map.of("filesphere-managed", "true"));

            if (contentType != null && !contentType.isBlank()) {
                builder.contentType(contentType);
            }
            applySse(builder);

            PutObjectResponse response = s3Client.putObject(builder.build(), RequestBody.fromBytes(content));
            return response.versionId() != null ? response.versionId() : sanitizeEtag(response.eTag());
        } catch (SdkException e) {
            throw translateS3Exception("upload object", e);
        }
    }

    private AssembledObjectResult assembleS3MultipartObject(String key, String uploadId, List<CompletedPartInfo> parts) {
        List<CompletedPart> sdkParts = parts.stream()
                .sorted(Comparator.comparingInt(CompletedPartInfo::partNumber))
                .map(p -> CompletedPart.builder()
                        .partNumber(p.partNumber())
                        .eTag(sanitizeEtag(p.eTag()))
                        .build())
                .toList();

        CompleteMultipartUploadResponse completeResp = null;
        try {
            completeResp = s3Client.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                    .bucket(bucketName)
                    .key(key)
                    .uploadId(uploadId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(sdkParts).build())
                    .build());
        } catch (S3Exception e) {
            String code = e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : null;
            if (e.statusCode() == 404 && "NoSuchUpload".equalsIgnoreCase(code)) {
                Optional<ObjectInspectionResult> alreadyCompleted = inspectObjectMetadata(key);
                if (alreadyCompleted.isPresent()) {
                    ObjectInspectionResult info = alreadyCompleted.get();
                    return new AssembledObjectResult(info.versionId(), info.eTag(), info.sizeBytes());
                }
            }
            throw translateS3Exception("complete multipart upload", e);
        } catch (SdkException e) {
            throw translateS3Exception("complete multipart upload", e);
        }

        Optional<ObjectInspectionResult> head = inspectObjectMetadata(key);
        String eTag = completeResp.eTag() != null
                ? normalizeQuotedEtag(completeResp.eTag())
                : head.map(ObjectInspectionResult::eTag).orElse(null);
        String versionId = completeResp.versionId() != null
                ? completeResp.versionId()
                : head.map(ObjectInspectionResult::versionId)
                    .orElse(eTag != null ? sanitizeEtag(eTag) : null);
        long sizeBytes = head.map(ObjectInspectionResult::sizeBytes).orElse(-1L);
        return new AssembledObjectResult(versionId, eTag, sizeBytes);
    }

    private CompletedMultipartResult completeS3MultipartUpload(String key,
                                                               String uploadId,
                                                               long expectedSize,
                                                               List<CompletedPartInfo> parts,
                                                               String expectedChecksum) {
        AssembledObjectResult assembled = assembleS3MultipartObject(key, uploadId, parts);
        ObjectInspectionResult head = inspectObjectMetadata(key)
                .orElse(new ObjectInspectionResult(
                        key, assembled.sizeBytes(), assembled.eTag(), assembled.versionId(), null, true, null, null));
        return verifyS3ObjectMetadataAndChecksum(key, expectedSize, expectedChecksum, head, true);
    }

    private CompletedMultipartResult verifyS3ObjectMetadataAndChecksum(String key,
                                                                       long expectedSize,
                                                                       String expectedChecksum,
                                                                       ObjectInspectionResult head,
                                                                       boolean deleteOnIntegrityMismatch) {
        long actualSize = head.sizeBytes();
        if (actualSize != expectedSize) {
            if (deleteOnIntegrityMismatch) {
                safeDeleteS3Object(key);
            }
            throw new InvalidRequestException(
                    "Uploaded object size (" + actualSize + " bytes) does not match declared size (" + expectedSize + " bytes).");
        }

        String actualChecksum;
        try (InputStream s3Stream = s3Client.getObject(GetObjectRequest.builder().bucket(bucketName).key(key).build())) {
            actualChecksum = FileUtils.sha256Hex(s3Stream);
        } catch (SdkException e) {
            // Do NOT delete the completed S3 object on transient read failures; preserve for recovery.
            throw translateS3Exception("verify completed multipart object", e);
        } catch (IOException e) {
            // Do NOT delete the completed S3 object on stream interruption; preserve for recovery.
            throw new StorageException("Could not verify completed AWS S3 object integrity.", e);
        }

        if (expectedChecksum != null && !expectedChecksum.isBlank()
                && !actualChecksum.equalsIgnoreCase(expectedChecksum.trim())) {
            if (deleteOnIntegrityMismatch) {
                safeDeleteS3Object(key);
            }
            throw new InvalidRequestException("Uploaded object SHA-256 checksum does not match expected checksum.");
        }

        String versionId = head.versionId() != null
                ? head.versionId()
                : (head.eTag() != null ? sanitizeEtag(head.eTag()) : null);
        return new CompletedMultipartResult(versionId, head.eTag(), actualSize, actualChecksum);
    }

    private String normalizeQuotedEtag(String raw) {
        String clean = sanitizeEtag(raw);
        return clean.isEmpty() ? null : "\"" + clean + "\"";
    }

    private String normalizeBlankToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String normalizeRealS3VersionId(String raw) {
        String clean = normalizeBlankToNull(raw);
        if (clean == null || "null".equalsIgnoreCase(clean) || clean.startsWith("local-")) {
            return null;
        }
        return clean;
    }

    private StorageException translateS3Exception(String operation, SdkException e) {
        if (e instanceof S3Exception s3Ex) {
            int status = s3Ex.statusCode();
            String code = s3Ex.awsErrorDetails() != null && s3Ex.awsErrorDetails().errorCode() != null
                    ? s3Ex.awsErrorDetails().errorCode()
                    : "";

            if (status == 301 || "PermanentRedirect".equalsIgnoreCase(code)
                    || "AuthorizationHeaderMalformed".equalsIgnoreCase(code)) {
                return new StorageException(
                        "AWS S3 region mismatch during " + operation + ": verify AWS_REGION matches the bucket region.", e);
            }
            if (status == 404 && "NoSuchBucket".equalsIgnoreCase(code)) {
                return new StorageException(
                        "AWS S3 configuration error during " + operation + ": configured bucket was not found.", e);
            }
            if (status == 404 || "NoSuchKey".equalsIgnoreCase(code) || "NoSuchUpload".equalsIgnoreCase(code)) {
                return new StorageException(
                        "Requested object or upload session was not found in AWS S3 during " + operation + ".", e);
            }
            if ("ExpiredToken".equalsIgnoreCase(code) || "InvalidToken".equalsIgnoreCase(code)
                    || "InvalidAccessKeyId".equalsIgnoreCase(code)
                    || "SignatureDoesNotMatch".equalsIgnoreCase(code)
                    || "UnrecognizedClientException".equalsIgnoreCase(code)) {
                return new StorageException(
                        "AWS authentication failed during S3 " + operation + ": credentials are missing, invalid, or expired.", e);
            }
            if (status == 403 || "AccessDenied".equalsIgnoreCase(code) || "AllAccessDisabled".equalsIgnoreCase(code)) {
                return new StorageException(
                        "AWS S3 access denied during " + operation + ": insufficient IAM or bucket permissions.", e);
            }
            return new StorageException("Could not " + operation + " in AWS S3 (HTTP " + status + ").", e);
        }

        StringBuilder traceText = new StringBuilder();
        Throwable cur = e;
        while (cur != null) {
            traceText.append(cur.getClass().getName().toLowerCase(Locale.ROOT)).append(' ');
            if (cur.getMessage() != null) {
                traceText.append(cur.getMessage().toLowerCase(Locale.ROOT)).append(' ');
            }
            cur = cur.getCause();
        }
        String joined = traceText.toString();
        if (joined.contains("unable to load credentials")
                || joined.contains("login_session")
                || joined.contains("signin")
                || joined.contains("credential")
                || joined.contains("token")
                || joined.contains("unauthorized")) {
            return new StorageException(
                    "AWS credentials are missing, invalid, or expired during S3 " + operation
                            + " (sign in with AWS CLI or configure IAM credentials).", e);
        }
        if (joined.contains("unknownhost")
                || joined.contains("unable to execute http request")
                || joined.contains("region")
                || joined.contains("endpoint")) {
            return new StorageException(
                    "Could not reach AWS S3 during " + operation + " (verify AWS_REGION and network connectivity).", e);
        }
        return new StorageException("AWS S3 storage error during " + operation + ".", e);
    }

    private void safeDeleteS3Object(String key) {
        try {
            deleteObject(key);
        } catch (RuntimeException ex) {
            log.error("Failed to remove unverified S3 object '{}' after verification error", key, ex);
        }
    }

    private void applySse(PutObjectRequest.Builder builder) {
        if (!kmsKeyId.isEmpty()) {
            builder.serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(kmsKeyId);
        } else {
            builder.serverSideEncryption(ServerSideEncryption.AES256);
        }
    }

    private void applySse(CreateMultipartUploadRequest.Builder builder) {
        if (!kmsKeyId.isEmpty()) {
            builder.serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(kmsKeyId);
        } else {
            builder.serverSideEncryption(ServerSideEncryption.AES256);
        }
    }

    private String sanitizeEtag(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    // ---------------- Local Encrypted Storage Helpers ----------------

    private String uploadLocally(String key, byte[] content) {
        try {
            Path path = resolveKey(key);
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }

            byte[] encryptedContent = encrypt(content);
            Files.write(path, encryptedContent);
            return "local-" + UUID.randomUUID();
        } catch (IOException e) {
            throw new StorageException("Could not save the encrypted file locally.", e);
        }
    }

    private CompletedMultipartResult completeLocalMultipartUpload(String key,
                                                                  String uploadId,
                                                                  long expectedSize,
                                                                  List<CompletedPartInfo> parts,
                                                                  String expectedChecksum) {
        Path partDir = resolveLocalMultipartDir(uploadId);
        Path targetPath = resolveKey(key);
        try {
            if (targetPath.getParent() != null) {
                Files.createDirectories(targetPath.getParent());
            }

            List<CompletedPartInfo> sorted = parts.stream()
                    .sorted(Comparator.comparingInt(CompletedPartInfo::partNumber))
                    .toList();

            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] nonce = new byte[NONCE_LENGTH];
            secureRandom.nextBytes(nonce);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getEncryptionKey(), new GCMParameterSpec(TAG_LENGTH_BITS, nonce));

            long actualSize = 0L;
            byte[] buffer = new byte[STREAM_BUFFER_SIZE];

            try (OutputStream rawOut = Files.newOutputStream(targetPath)) {
                rawOut.write(MAGIC);
                rawOut.write(nonce);
                try (CipherOutputStream cipherOut = new CipherOutputStream(rawOut, cipher)) {
                    for (CompletedPartInfo part : sorted) {
                        Path partPath = partDir.resolve(partFilename(part.partNumber()));
                        if (!Files.exists(partPath)) {
                            throw new InvalidRequestException("Missing uploaded chunk for part " + part.partNumber() + ".");
                        }
                        try (InputStream in = Files.newInputStream(partPath)) {
                            int read;
                            while ((read = in.read(buffer)) != -1) {
                                cipherOut.write(buffer, 0, read);
                                sha256.update(buffer, 0, read);
                                actualSize += read;
                            }
                        }
                    }
                }
            }

            if (actualSize != expectedSize) {
                Files.deleteIfExists(targetPath);
                throw new InvalidRequestException(
                        "Uploaded size (" + actualSize + " bytes) does not match declared size (" + expectedSize + " bytes).");
            }

            String checksum = hexLower(sha256.digest());
            if (expectedChecksum != null && !expectedChecksum.isBlank()
                    && !checksum.equalsIgnoreCase(expectedChecksum.trim())) {
                Files.deleteIfExists(targetPath);
                throw new InvalidRequestException("Uploaded SHA-256 checksum does not match expected checksum.");
            }

            deleteLocalMultipartDir(uploadId);
            return new CompletedMultipartResult("local-" + UUID.randomUUID(), actualSize, checksum);
        } catch (InvalidRequestException e) {
            throw e;
        } catch (StorageException e) {
            try { Files.deleteIfExists(targetPath); } catch (IOException ignored) {}
            throw e;
        } catch (Exception e) {
            try { Files.deleteIfExists(targetPath); } catch (IOException ignored) {}
            throw new StorageException("Could not assemble encrypted local multipart upload.", e);
        }
    }

    private InputStream getLocalDecryptedStream(String key) {
        return openLocalDecryptedWithIdentity(key).stream();
    }

    private PinnedObjectStream openLocalDecryptedWithIdentity(String key) {
        InputStream rawIn = null;
        try {
            Path path = resolveKey(key);
            rawIn = new BufferedInputStream(Files.newInputStream(path));
            long cipherFileSize = Files.size(path);
            Instant mtime = Files.getLastModifiedTime(path).toInstant();
            byte[] header = rawIn.readNBytes(MAGIC.length + NONCE_LENGTH);
            if (header.length < MAGIC.length + NONCE_LENGTH
                    || !Arrays.equals(MAGIC, Arrays.copyOfRange(header, 0, MAGIC.length))) {
                rawIn.close();
                throw new StorageException("File is not in FileSphere encrypted format.");
            }
            byte[] nonce = Arrays.copyOfRange(header, MAGIC.length, MAGIC.length + NONCE_LENGTH);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getEncryptionKey(), new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            String identityToken = cipherFileSize + ":" + mtime.getEpochSecond() + "." + mtime.getNano() + ":" + hexLower(nonce);
            return new PinnedObjectStream(
                    new CipherInputStream(rawIn, cipher),
                    null,
                    "local-existing",
                    -1L,
                    null,
                    null,
                    identityToken);
        } catch (StorageException e) {
            throw e;
        } catch (Exception e) {
            if (rawIn != null) {
                try { rawIn.close(); } catch (IOException ignored) {}
            }
            throw new StorageException("Could not read and decrypt local stored file.", e);
        }
    }

    private Path resolveKey(String key) {
        if (key == null || key.isBlank()) {
            throw new StorageException("Invalid storage path.", new IllegalArgumentException("Empty key."));
        }
        Path path = storageRoot.resolve(key).normalize();
        if (!path.startsWith(storageRoot)) {
            throw new StorageException(
                    "Invalid storage path.",
                    new IllegalArgumentException("Storage path is outside the allowed folder."));
        }
        return path;
    }

    private Path resolveLocalMultipartDir(String uploadId) {
        if (uploadId == null || uploadId.isBlank() || uploadId.contains("..") || uploadId.contains("/") || uploadId.contains("\\")) {
            throw new StorageException("Invalid multipart upload identifier.");
        }
        Path dir = storageRoot.resolve(".multipart").resolve(uploadId).normalize();
        if (!dir.startsWith(storageRoot.resolve(".multipart"))) {
            throw new StorageException("Invalid multipart staging folder.");
        }
        return dir;
    }

    private String partFilename(int partNumber) {
        return String.format("part-%06d", partNumber);
    }

    private void deleteLocalMultipartDir(String uploadId) {
        try {
            Path dir = resolveLocalMultipartDir(uploadId);
            if (!Files.exists(dir)) {
                return;
            }
            try (var paths = Files.walk(dir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        } catch (RuntimeException | IOException ex) {
            log.warn("Could not fully remove local multipart staging dir '{}'", uploadId, ex);
        }
    }

    private SecretKeySpec getEncryptionKey() {
        String encodedKey = (explicitEncryptionKey != null && !explicitEncryptionKey.trim().isEmpty())
                ? explicitEncryptionKey
                : System.getenv("FILESPHERE_ENCRYPTION_KEY");
        if (encodedKey == null || encodedKey.trim().isEmpty()) {
            throw new StorageException(
                    "FILESPHERE_ENCRYPTION_KEY is not configured.",
                    new IllegalStateException("Encryption key is missing."));
        }
        try {
            byte[] key = Base64.getDecoder().decode(encodedKey);
            if (key.length != 32) {
                throw new IllegalArgumentException("Encryption key must be 32 bytes.");
            }
            return new SecretKeySpec(key, "AES");
        } catch (IllegalArgumentException e) {
            throw new StorageException("Encryption key must be valid Base64 encoding of 32 bytes.", e);
        }
    }

    private byte[] encrypt(byte[] original) {
        try {
            byte[] nonce = new byte[NONCE_LENGTH];
            secureRandom.nextBytes(nonce);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getEncryptionKey(), new GCMParameterSpec(TAG_LENGTH_BITS, nonce));

            byte[] encrypted = cipher.doFinal(original);
            byte[] stored = new byte[MAGIC.length + nonce.length + encrypted.length];
            System.arraycopy(MAGIC, 0, stored, 0, MAGIC.length);
            System.arraycopy(nonce, 0, stored, MAGIC.length, nonce.length);
            System.arraycopy(encrypted, 0, stored, MAGIC.length + nonce.length, encrypted.length);
            return stored;
        } catch (Exception e) {
            throw new StorageException("Could not encrypt file.", e);
        }
    }

    private String hexLower(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
