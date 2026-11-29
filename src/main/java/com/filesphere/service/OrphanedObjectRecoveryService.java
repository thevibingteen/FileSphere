package com.filesphere.service;

import com.filesphere.entity.MultipartUploadSession;
import com.filesphere.entity.MultipartUploadStatus;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.MultipartUploadSessionRepository;
import com.filesphere.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Inspects completed objects in storage that lack persisted FileSphere File records
 * and safely reconciles ONLY those backed by a trustworthy persisted upload session.
 * Unmatched objects (for example, surviving an in-memory DB restart) are never deleted
 * and never assigned to a guessed user; instead, a structured diagnostic report is returned.
 */
@Service
public class OrphanedObjectRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(OrphanedObjectRecoveryService.class);
    private static final Pattern MANAGED_KEY_PATTERN = Pattern.compile("^users/(\\d+)/folders/(root|\\d+)/[0-9a-fA-F-]+-(.+)$");

    public record UnmatchedObjectEntry(
            String s3Key,
            Long parsedOwnerId,
            String parsedFilename,
            long sizeBytes,
            String eTag,
            String contentType,
            boolean filesphereManaged,
            String serverSideEncryption,
            Instant lastModified,
            String reason) {
    }

    public record OrphanRecoveryReport(
            int totalManagedObjectsScanned,
            List<String> reconciledSessionIds,
            List<UnmatchedObjectEntry> unmatchedObjects) {
    }

    private final S3Service s3Service;
    private final FileRepository fileRepository;
    private final MultipartUploadSessionRepository sessionRepository;
    private final UserRepository userRepository;
    private final MultipartUploadService multipartUploadService;

    public OrphanedObjectRecoveryService(S3Service s3Service,
                                         FileRepository fileRepository,
                                         MultipartUploadSessionRepository sessionRepository,
                                         UserRepository userRepository,
                                         MultipartUploadService multipartUploadService) {
        this.s3Service = s3Service;
        this.fileRepository = fileRepository;
        this.sessionRepository = sessionRepository;
        this.userRepository = userRepository;
        this.multipartUploadService = multipartUploadService;
    }

    public OrphanRecoveryReport inspectAndReconcileOrphans() {
        List<S3Service.ObjectInspectionResult> objects = s3Service.listManagedObjects("users/");
        List<String> reconciled = new ArrayList<>();
        List<UnmatchedObjectEntry> unmatched = new ArrayList<>();

        for (S3Service.ObjectInspectionResult obj : objects) {
            if (!obj.filesphereManaged()) {
                continue;
            }
            if (fileRepository.findByS3Key(obj.key()).isPresent()) {
                continue;
            }

            Optional<MultipartUploadSession> sessionOpt = sessionRepository.findByS3Key(obj.key());
            if (sessionOpt.isPresent()) {
                MultipartUploadSession session = sessionOpt.get();
                if (session.getStatus() == MultipartUploadStatus.COMPLETING
                        || session.getStatus() == MultipartUploadStatus.FAILED_RETRYABLE
                        || session.getStatus() == MultipartUploadStatus.IN_PROGRESS
                        || session.getStatus() == MultipartUploadStatus.INITIATED
                        || session.getStatus() == MultipartUploadStatus.PAUSED) {
                    if (multipartUploadService.recoverSessionBySessionId(
                            session.getSessionId(), session.getOwner().getId())) {
                        reconciled.add(session.getSessionId());
                        continue;
                    }
                }
            }

            // No trustworthy session mapping exists: preserve object strictly and report metadata cleanly.
            Long parsedOwnerId = null;
            String parsedFilename = obj.key();
            Matcher m = MANAGED_KEY_PATTERN.matcher(obj.key());
            if (m.matches()) {
                try {
                    parsedOwnerId = Long.parseLong(m.group(1));
                } catch (NumberFormatException ignored) {}
                parsedFilename = m.group(3);
            }

            String reason;
            if (parsedOwnerId == null) {
                reason = "UNRECOGNIZED_KEY_FORMAT";
            } else if (userRepository.findById(parsedOwnerId).isEmpty()) {
                reason = "NO_MATCHING_SESSION_AND_OWNER_NOT_IN_DB";
            } else {
                reason = "NO_MATCHING_UPLOAD_SESSION";
            }

            log.warn("Preserving orphaned storage object without trusted upload session: key='{}', size={}, reason={}",
                    obj.key(), obj.sizeBytes(), reason);
            unmatched.add(new UnmatchedObjectEntry(
                    obj.key(),
                    parsedOwnerId,
                    parsedFilename,
                    obj.sizeBytes(),
                    obj.eTag(),
                    obj.contentType(),
                    obj.filesphereManaged(),
                    obj.serverSideEncryption(),
                    obj.lastModified(),
                    reason));
        }

        return new OrphanRecoveryReport(objects.size(), reconciled, unmatched);
    }
}
