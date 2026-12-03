package com.filesphere.service;

import com.filesphere.config.S3Config;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.exception.StorageException;
import com.filesphere.exception.StoragePreconditionFailedException;
import com.filesphere.util.FileUtils;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class S3ServiceTest {

    private static final String TEST_AES_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Mock private S3Client s3Client;
    @Mock private S3Presigner s3Presigner;

    @TempDir
    Path tempDir;

    private S3Service createS3Service(String kmsKeyId) {
        return new S3Service(s3Client, s3Presigner, "s3", "filesphere-test-bucket", kmsKeyId, tempDir.toString(), null);
    }

    private S3Service createLocalService() {
        return new S3Service(null, null, "local", "", "", tempDir.toString(), TEST_AES_KEY);
    }

    @Test
    void constructor_validatesConfigurationAndRequiredBeans() {
        assertThrows(IllegalStateException.class, () ->
                new S3Service(s3Client, s3Presigner, "s3", "", "", tempDir.toString(), null));
        assertThrows(IllegalStateException.class, () ->
                new S3Service(null, s3Presigner, "s3", "bucket", "", tempDir.toString(), null));
        assertThrows(IllegalStateException.class, () ->
                new S3Service(null, null, "gcs", "", "", tempDir.toString(), null));
    }

    @Test
    void s3UploadObject_usesSseAes256MetadataAndReturnsVersionId() {
        S3Service service = createS3Service("");
        byte[] payload = "hello s3".getBytes(StandardCharsets.UTF_8);

        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().versionId("v-123").eTag("\"etag1\"").build());

        String result = service.uploadObject("users/1/folders/root/a.txt", payload, "text/plain");
        assertEquals("v-123", result);
        assertEquals("S3_PRESIGNED", service.getUploadMode());
        assertEquals("s3", service.getStorageProvider());

        ArgumentCaptor<PutObjectRequest> reqCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3Client).putObject(reqCaptor.capture(), any(RequestBody.class));
        PutObjectRequest req = reqCaptor.getValue();
        assertEquals("filesphere-test-bucket", req.bucket());
        assertEquals("users/1/folders/root/a.txt", req.key());
        assertEquals("text/plain", req.contentType());
        assertEquals(ServerSideEncryption.AES256, req.serverSideEncryption());
        assertEquals(ChecksumAlgorithm.SHA256, req.checksumAlgorithm());
        assertEquals("true", req.metadata().get("filesphere-managed"));
    }

    @Test
    void s3UploadObject_withKmsKeyUsesAwsKms_andSdkFailureMapsToStorageException() {
        S3Service service = createS3Service("arn:aws:kms:ap-south-1:111122223333:key/abc");
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().eTag("\"etag-no-version\"").build());

        String result = service.uploadObject("k.bin", new byte[]{1, 2, 3}, "application/octet-stream");
        assertEquals("etag-no-version", result);

        ArgumentCaptor<PutObjectRequest> reqCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3Client).putObject(reqCaptor.capture(), any(RequestBody.class));
        assertEquals(ServerSideEncryption.AWS_KMS, reqCaptor.getValue().serverSideEncryption());
        assertEquals("arn:aws:kms:ap-south-1:111122223333:key/abc", reqCaptor.getValue().ssekmsKeyId());

        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(SdkClientException.create("network down"));
        assertThrows(StorageException.class, () -> service.uploadObject("k2", new byte[]{1}, "text/plain"));
    }

    @Test
    void s3GetStreamDeleteAndPresignedUrlsWorkWithMockedSdk() throws Exception {
        S3Service service = createS3Service("");
        byte[] content = "video-stream-bytes".getBytes(StandardCharsets.UTF_8);

        ResponseInputStream<GetObjectResponse> s3Stream = new ResponseInputStream<>(
                GetObjectResponse.builder().build(),
                AbortableInputStream.create(new ByteArrayInputStream(content)));
        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(s3Stream);

        try (InputStream in = service.getObjectStream("users/1/movie.mkv")) {
            assertArrayEquals(content, in.readAllBytes());
        }

        PresignedGetObjectRequest presignedGet = mock(PresignedGetObjectRequest.class);
        when(presignedGet.url()).thenReturn(URI.create("https://filesphere-test-bucket.s3.amazonaws.com/k?X-Amz-Signature=ok").toURL());
        when(s3Presigner.presignGetObject(any(GetObjectPresignRequest.class))).thenReturn(presignedGet);

        String dlUrl = service.generatePresignedDownloadUrl("users/1/movie.mkv", Duration.ofMinutes(10), "my movie.mkv");
        assertTrue(dlUrl.startsWith("https://filesphere-test-bucket.s3.amazonaws.com/"));

        ArgumentCaptor<GetObjectPresignRequest> getPresignCaptor = ArgumentCaptor.forClass(GetObjectPresignRequest.class);
        verify(s3Presigner).presignGetObject(getPresignCaptor.capture());
        assertTrue(getPresignCaptor.getValue().getObjectRequest().responseContentDisposition().contains("attachment"));
        assertEquals(Duration.ofMinutes(10), getPresignCaptor.getValue().signatureDuration());

        service.deleteObject("users/1/movie.mkv");
        verify(s3Client).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void s3MultipartInitPartUrlCompleteAndAbortLifecycle() throws Exception {
        S3Service service = createS3Service("");
        byte[] fullPayload = "part-one-and-part-two-payload".getBytes(StandardCharsets.UTF_8);
        String expectedSha = FileUtils.sha256Hex(fullPayload);

        when(s3Client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
                .thenReturn(CreateMultipartUploadResponse.builder().uploadId("aws-up-42").build());
        String uploadId = service.initiateMultipartUpload("users/1/clip.mp4", "video/mp4");
        assertEquals("aws-up-42", uploadId);

        PresignedUploadPartRequest presignedPart = mock(PresignedUploadPartRequest.class);
        when(presignedPart.url()).thenReturn(URI.create("https://filesphere-test-bucket.s3.amazonaws.com/clip.mp4?partNumber=2").toURL());
        when(s3Presigner.presignUploadPart(any(UploadPartPresignRequest.class))).thenReturn(presignedPart);
        String partUrl = service.generatePresignedPartUploadUrl("users/1/clip.mp4", "aws-up-42", 2, Duration.ofMinutes(15));
        assertTrue(partUrl.contains("partNumber=2"));

        when(s3Client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class)))
                .thenReturn(CompleteMultipartUploadResponse.builder().versionId("s3-ver-99").eTag("\"final\"").build());
        when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength((long) fullPayload.length).versionId("s3-ver-99").build());
        when(s3Client.getObject(any(GetObjectRequest.class)))
                .thenReturn(new ResponseInputStream<>(
                        GetObjectResponse.builder().build(),
                        AbortableInputStream.create(new ByteArrayInputStream(fullPayload))));

        S3Service.CompletedMultipartResult completed = service.completeMultipartUpload(
                "users/1/clip.mp4",
                "aws-up-42",
                fullPayload.length,
                List.of(
                        new S3Service.CompletedPartInfo(2, "\"etag2\""),
                        new S3Service.CompletedPartInfo(1, "\"etag1\"")),
                expectedSha);

        assertEquals("s3-ver-99", completed.versionId());
        assertEquals(fullPayload.length, completed.sizeBytes());
        assertEquals(expectedSha, completed.checksum());

        ArgumentCaptor<CompleteMultipartUploadRequest> compCaptor = ArgumentCaptor.forClass(CompleteMultipartUploadRequest.class);
        verify(s3Client).completeMultipartUpload(compCaptor.capture());
        List<CompletedPart> sdkParts = compCaptor.getValue().multipartUpload().parts();
        assertEquals(1, sdkParts.get(0).partNumber());
        assertEquals(2, sdkParts.get(1).partNumber());

        // Abort handles 404 idempotently
        AwsServiceException notFound = S3Exception.builder().statusCode(404).message("NoSuchUpload").build();
        when(s3Client.abortMultipartUpload(any(AbortMultipartUploadRequest.class))).thenThrow(notFound);
        assertDoesNotThrow(() -> service.abortMultipartUpload("users/1/clip.mp4", "aws-up-42"));
    }

    @Test
    void s3CompleteMultipart_sizeOrChecksumMismatchDeletesObjectAndThrows() {
        S3Service service = createS3Service("");
        when(s3Client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class)))
                .thenReturn(CompleteMultipartUploadResponse.builder().versionId("v1").build());
        when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength(999L).build());

        assertThrows(InvalidRequestException.class, () -> service.completeMultipartUpload(
                "users/1/bad.mkv",
                "up-1",
                123L,
                List.of(new S3Service.CompletedPartInfo(1, "\"e1\"")),
                null));
        verify(s3Client).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void localMode_encryptedMultipartUploadStreamsAssembleVerifyAndDecryptCleanly() throws Exception {
        S3Service service = createLocalService();
        assertEquals("SERVER_CHUNKED", service.getUploadMode());
        assertThrows(UnsupportedOperationException.class, () ->
                service.generatePresignedDownloadUrl("k", Duration.ofMinutes(5), "f.mkv"));

        byte[] part1 = "FIRST-CHUNK-DATA-".getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "SECOND-CHUNK-DATA-".getBytes(StandardCharsets.UTF_8);
        byte[] part3 = "END".getBytes(StandardCharsets.UTF_8);
        byte[] combined = ("FIRST-CHUNK-DATA-SECOND-CHUNK-DATA-END").getBytes(StandardCharsets.UTF_8);

        String key = "users/9/folders/root/video-demo.mkv";
        String uploadId = service.initiateMultipartUpload(key, "video/x-matroska");

        var r1 = service.uploadLocalMultipartPart(uploadId, 1, new ByteArrayInputStream(part1));
        var r2 = service.uploadLocalMultipartPart(uploadId, 2, new ByteArrayInputStream(part2));
        var r3 = service.uploadLocalMultipartPart(uploadId, 3, new ByteArrayInputStream(part3));

        S3Service.CompletedMultipartResult completed = service.completeMultipartUpload(
                key,
                uploadId,
                combined.length,
                List.of(
                        new S3Service.CompletedPartInfo(1, r1.eTag()),
                        new S3Service.CompletedPartInfo(2, r2.eTag()),
                        new S3Service.CompletedPartInfo(3, r3.eTag())),
                FileUtils.sha256Hex(combined));

        assertEquals(combined.length, completed.sizeBytes());
        assertEquals(FileUtils.sha256Hex(combined), completed.checksum());
        assertFalse(Files.exists(tempDir.resolve(".multipart").resolve(uploadId)));

        byte[] onDisk = Files.readAllBytes(tempDir.resolve(key));
        assertTrue(onDisk.length > combined.length);
        assertEquals("CVLT1", new String(onDisk, 0, 5, StandardCharsets.US_ASCII));

        try (InputStream decrypted = service.getObjectStream(key)) {
            assertArrayEquals(combined, decrypted.readAllBytes());
        }

        // Tamper detection / wrong uploadId
        assertThrows(StorageException.class, () ->
                service.uploadLocalMultipartPart("../escape", 1, new ByteArrayInputStream(part1)));
    }

    @Test
    void s3ErrorTranslation_distinguishesCredentialsBucketRegionAndAccessDeniedWithoutSecrets() {
        S3Service service = createS3Service("");

        // 1. Wrong bucket (404 NoSuchBucket)
        AwsServiceException noBucket = S3Exception.builder()
                .statusCode(404)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("NoSuchBucket").errorMessage("bucket missing").build())
                .build();
        doThrow(noBucket).when(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        StorageException bucketEx = assertThrows(StorageException.class, () ->
                service.uploadObject("k.txt", new byte[]{1}, "text/plain"));
        assertTrue(bucketEx.getMessage().toLowerCase().contains("bucket"));

        // 2. Wrong region (301 PermanentRedirect)
        AwsServiceException wrongRegion = S3Exception.builder()
                .statusCode(301)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("PermanentRedirect").errorMessage("wrong endpoint").build())
                .build();
        doThrow(wrongRegion).when(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        StorageException regionEx = assertThrows(StorageException.class, () ->
                service.uploadObject("k.txt", new byte[]{1}, "text/plain"));
        assertTrue(regionEx.getMessage().toLowerCase().contains("region mismatch"));

        // 3. Permission denied (403 AccessDenied) must NOT leak sensitive internals/keys
        AwsServiceException accessDenied = S3Exception.builder()
                .statusCode(403)
                .awsErrorDetails(AwsErrorDetails.builder()
                        .errorCode("AccessDenied")
                        .errorMessage("Access Denied for AKIAIOSFODNN7EXAMPLE")
                        .build())
                .build();
        doThrow(accessDenied).when(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        StorageException deniedEx = assertThrows(StorageException.class, () ->
                service.uploadObject("k.txt", new byte[]{1}, "text/plain"));
        assertTrue(deniedEx.getMessage().toLowerCase().contains("access denied"));
        assertFalse(deniedEx.getMessage().contains("AKIA"));

        // 4. Missing/expired AWS credentials must return clear error without exposing raw cache/secrets
        doThrow(SdkClientException.create("Unable to load credentials from login_session cache supersecret999"))
                .when(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        StorageException credsEx = assertThrows(StorageException.class, () ->
                service.uploadObject("k.txt", new byte[]{1}, "text/plain"));
        assertTrue(credsEx.getMessage().toLowerCase().contains("credentials"));
        assertFalse(credsEx.getMessage().contains("supersecret999"));
    }

    @Test
    void s3Config_rejectsBlankOrMalformedAwsRegion() {
        S3Config badBlank = new S3Config();
        ReflectionTestUtils.setField(badBlank, "region", "   ");
        assertThrows(IllegalStateException.class, badBlank::s3Client);

        S3Config badSpaces = new S3Config();
        ReflectionTestUtils.setField(badSpaces, "region", "ap south 1");
        assertThrows(IllegalStateException.class, badSpaces::s3Presigner);
    }

    @Test
    void s3ListUploadedParts_paginatesAcrossPages_andMapsNoSuchUploadToNotFound() {
        S3Service service = createS3Service("");

        ListPartsResponse page1 = ListPartsResponse.builder()
                .isTruncated(true)
                .nextPartNumberMarker(2)
                .parts(
                        Part.builder().partNumber(1).eTag("\"e1\"").size(5_242_880L).build(),
                        Part.builder().partNumber(2).eTag("\"e2\"").size(5_242_880L).build())
                .build();
        ListPartsResponse page2 = ListPartsResponse.builder()
                .isTruncated(false)
                .parts(Part.builder().partNumber(3).eTag("e3").size(1024L).build())
                .build();

        when(s3Client.listParts(any(ListPartsRequest.class))).thenReturn(page1, page2);

        List<S3Service.UploadedPartInfo> listed = service.listUploadedParts("users/1/movie.mkv", "up-paginated");
        assertEquals(3, listed.size());
        assertEquals(1, listed.get(0).partNumber());
        assertEquals("\"e1\"", listed.get(0).eTag());
        assertEquals(3, listed.get(2).partNumber());
        assertEquals("\"e3\"", listed.get(2).eTag());
        assertEquals(1024L, listed.get(2).sizeBytes());

        ArgumentCaptor<ListPartsRequest> captor = ArgumentCaptor.forClass(ListPartsRequest.class);
        verify(s3Client, times(2)).listParts(captor.capture());
        assertNull(captor.getAllValues().get(0).partNumberMarker());
        assertEquals(2, captor.getAllValues().get(1).partNumberMarker());

        AwsServiceException gone = S3Exception.builder()
                .statusCode(404)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("NoSuchUpload").errorMessage("gone").build())
                .build();
        when(s3Client.listParts(any(ListPartsRequest.class))).thenThrow(gone);
        assertThrows(ResourceNotFoundException.class, () -> service.listUploadedParts("users/1/movie.mkv", "up-gone"));
    }

    @Test
    void localListUploadedParts_scansStagingDirectoryCleanly() throws Exception {
        S3Service service = createLocalService();
        String key = "users/5/folders/root/local-resume.mkv";
        String uploadId = service.initiateMultipartUpload(key, "video/x-matroska");

        byte[] p1 = "PART1-BYTES".getBytes(StandardCharsets.UTF_8);
        byte[] p2 = "PART2-BYTES".getBytes(StandardCharsets.UTF_8);
        var r1 = service.uploadLocalMultipartPart(uploadId, 1, new ByteArrayInputStream(p1));
        var r2 = service.uploadLocalMultipartPart(uploadId, 2, new ByteArrayInputStream(p2));

        List<S3Service.UploadedPartInfo> recovered = service.listUploadedParts(key, uploadId);
        assertEquals(2, recovered.size());
        assertEquals(1, recovered.get(0).partNumber());
        assertEquals(r1.eTag(), recovered.get(0).eTag());
        assertEquals(p1.length, recovered.get(0).sizeBytes());
        assertEquals(2, recovered.get(1).partNumber());
        assertEquals(r2.eTag(), recovered.get(1).eTag());
    }

    @Test
    void s3CompleteMultipart_noSuchUploadReconcilesExistingObject_andTransientStreamErrorRetainsS3Object() throws Exception {
        S3Service service = createS3Service("");
        byte[] payload = "RECOVERED-MOVIE-STREAM".getBytes(StandardCharsets.UTF_8);
        String expectedSha = FileUtils.sha256Hex(payload);

        AwsServiceException gone = S3Exception.builder()
                .statusCode(404)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("NoSuchUpload").errorMessage("gone").build())
                .build();
        when(s3Client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class))).thenThrow(gone);
        when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder()
                        .contentLength((long) payload.length)
                        .eTag("\"etag-done-1\"")
                        .versionId("ver-done-1")
                        .serverSideEncryption(ServerSideEncryption.AES256)
                        .metadata(java.util.Map.of("filesphere-managed", "true"))
                        .build());
        when(s3Client.getObject(any(GetObjectRequest.class)))
                .thenReturn(new ResponseInputStream<>(
                        GetObjectResponse.builder().build(),
                        AbortableInputStream.create(new ByteArrayInputStream(payload))));

        S3Service.CompletedMultipartResult reconciled = service.completeMultipartUpload(
                "users/1/recovered.mkv",
                "up-already-completed",
                payload.length,
                List.of(new S3Service.CompletedPartInfo(1, "\"e1\"")),
                expectedSha);
        assertEquals(expectedSha, reconciled.checksum());
        assertEquals(payload.length, reconciled.sizeBytes());
        verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));

        // Transient stream read failure MUST NOT delete completed S3 object!
        InputStream failingStream = new InputStream() {
            @Override
            public int read() throws java.io.IOException {
                throw new java.io.IOException("Simulated transient S3 stream reset");
            }
        };
        when(s3Client.getObject(any(GetObjectRequest.class)))
                .thenReturn(new ResponseInputStream<>(
                        GetObjectResponse.builder().build(),
                        AbortableInputStream.create(failingStream)));

        assertThrows(StorageException.class, () -> service.verifyCompletedMultipartObject(
                "users/1/recovered.mkv", payload.length, expectedSha, false));
        verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void s3OpenPinnedObjectStream_appliesVersionIdAndIfMatch_andFailsClosedOn412OrIdentityMismatch() throws Exception {
        S3Service service = createS3Service("");
        byte[] payload = "pinned-s3-payload".getBytes(StandardCharsets.UTF_8);
        String b64Sha = Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(payload));

        ResponseInputStream<GetObjectResponse> getWithIdentity = new ResponseInputStream<>(
                GetObjectResponse.builder()
                        .eTag("\"etag-pin-1\"")
                        .versionId("s3-ver-pin-1")
                        .contentLength((long) payload.length)
                        .checksumSHA256(b64Sha)
                        .checksumType(ChecksumType.FULL_OBJECT)
                        .build(),
                AbortableInputStream.create(new ByteArrayInputStream(payload)));
        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(getWithIdentity);

        S3Service.PinnedObjectStream initial = service.openObjectWithIdentity("users/1/pinned.mkv");
        assertEquals("\"etag-pin-1\"", initial.eTag());
        assertEquals("s3-ver-pin-1", initial.versionId());
        assertEquals(payload.length, initial.contentLength());
        assertEquals("FULL_OBJECT", initial.checksumType());
        assertEquals(b64Sha, initial.checksumSha256());
        try (InputStream s = initial.stream()) {
            assertArrayEquals(payload, s.readAllBytes());
        }

        // Valid pinned read sends BOTH versionId and ifMatch
        ResponseInputStream<GetObjectResponse> pinnedResp = new ResponseInputStream<>(
                GetObjectResponse.builder()
                        .eTag("\"etag-pin-1\"")
                        .versionId("s3-ver-pin-1")
                        .contentLength((long) payload.length)
                        .build(),
                AbortableInputStream.create(new ByteArrayInputStream(payload)));
        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(pinnedResp);

        S3Service.PinnedObjectStream pinned = service.openPinnedObjectStream(
                "users/1/pinned.mkv", "s3-ver-pin-1", "\"etag-pin-1\"", null);
        try (InputStream s = pinned.stream()) {
            assertArrayEquals(payload, s.readAllBytes());
        }

        ArgumentCaptor<GetObjectRequest> captor = ArgumentCaptor.forClass(GetObjectRequest.class);
        verify(s3Client, atLeast(2)).getObject(captor.capture());
        GetObjectRequest pinnedReq = captor.getAllValues().get(captor.getAllValues().size() - 1);
        assertEquals("s3-ver-pin-1", pinnedReq.versionId());
        assertEquals("\"etag-pin-1\"", pinnedReq.ifMatch());
        assertEquals(ChecksumMode.ENABLED, pinnedReq.checksumMode());

        // Unversioned bucket ("local-existing" or null) omits versionId and still enforces ifMatch
        ResponseInputStream<GetObjectResponse> unversionedResp = new ResponseInputStream<>(
                GetObjectResponse.builder().eTag("\"etag-only\"").contentLength((long) payload.length).build(),
                AbortableInputStream.create(new ByteArrayInputStream(payload)));
        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(unversionedResp);
        try (InputStream s = service.openPinnedObjectStream("users/1/pinned.mkv", null, "etag-only", null).stream()) {
            assertArrayEquals(payload, s.readAllBytes());
        }
        verify(s3Client, times(3)).getObject(captor.capture());
        GetObjectRequest unversionedReq = captor.getValue();
        assertNull(unversionedReq.versionId());
        assertEquals("\"etag-only\"", unversionedReq.ifMatch());

        // Missing both VersionId and ETag refuses unpinned delivery without touching S3
        assertThrows(StoragePreconditionFailedException.class,
                () -> service.openPinnedObjectStream("users/1/pinned.mkv", null, "  ", null));

        // 412 PreconditionFailed -> StoragePreconditionFailedException
        AwsServiceException precondition412 = S3Exception.builder()
                .statusCode(412)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("PreconditionFailed").errorMessage("changed").build())
                .build();
        when(s3Client.getObject(any(GetObjectRequest.class))).thenThrow(precondition412);
        assertThrows(StoragePreconditionFailedException.class,
                () -> service.openPinnedObjectStream("users/1/pinned.mkv", "s3-ver-pin-1", "\"etag-pin-1\"", null));

        // Returned GetObjectResponse ETag/VersionId mismatch -> fails closed before returning stream
        ResponseInputStream<GetObjectResponse> mismatchedResp = new ResponseInputStream<>(
                GetObjectResponse.builder().eTag("\"different-etag\"").versionId("s3-ver-pin-2").build(),
                AbortableInputStream.create(new ByteArrayInputStream(payload)));
        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(mismatchedResp);
        assertThrows(StoragePreconditionFailedException.class,
                () -> service.openPinnedObjectStream("users/1/pinned.mkv", "s3-ver-pin-1", "\"etag-pin-1\"", null));
    }

    @Test
    void localOpenPinnedObjectStream_detectsReplacementByCiphertextSizeMtimeAndNonce() throws Exception {
        S3Service service = createLocalService();
        String key = "users/9/folders/root/local-pinned.txt";
        byte[] v1 = "SAME-LEN-PAYLOAD-1".getBytes(StandardCharsets.UTF_8);
        byte[] v2 = "SAME-LEN-PAYLOAD-2".getBytes(StandardCharsets.UTF_8);

        service.uploadObject(key, v1, "text/plain");
        S3Service.PinnedObjectStream first = service.openObjectWithIdentity(key);
        assertNotNull(first.localIdentityToken());
        try (InputStream s = first.stream()) {
            assertArrayEquals(v1, s.readAllBytes());
        }

        // Same identity token succeeds
        S3Service.PinnedObjectStream pinnedOk = service.openPinnedObjectStream(
                key, null, null, first.localIdentityToken());
        try (InputStream s = pinnedOk.stream()) {
            assertArrayEquals(v1, s.readAllBytes());
        }

        // Overwrite with DIFFERENT content of exact same byte length -> AES-GCM random nonce changes!
        service.uploadObject(key, v2, "text/plain");
        assertThrows(StoragePreconditionFailedException.class,
                () -> service.openPinnedObjectStream(key, null, null, first.localIdentityToken()));
        assertThrows(StoragePreconditionFailedException.class,
                () -> service.openPinnedObjectStream(key, null, null, null));
    }
}
