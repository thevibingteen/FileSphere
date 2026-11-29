package com.filesphere.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically reconciles multipart upload sessions stuck in COMPLETING or FAILED_RETRYABLE,
 * and triggers startup recovery across restarts for persistent databases.
 */
@Component
public class FinalizationRecoveryScheduler {

    private static final Logger log = LoggerFactory.getLogger(FinalizationRecoveryScheduler.class);

    private final MultipartUploadService multipartUploadService;
    private final OrphanedObjectRecoveryService orphanedObjectRecoveryService;
    private final S3Service s3Service;

    public FinalizationRecoveryScheduler(MultipartUploadService multipartUploadService,
                                       OrphanedObjectRecoveryService orphanedObjectRecoveryService,
                                       S3Service s3Service) {
        this.multipartUploadService = multipartUploadService;
        this.orphanedObjectRecoveryService = orphanedObjectRecoveryService;
        this.s3Service = s3Service;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        try {
            int recovered = multipartUploadService.recoverInterruptedFinalizations();
            if (recovered > 0) {
                log.info("Startup finalization recovery completed {} interrupted upload session(s).", recovered);
            }
            if (s3Service.isS3Mode()) {
                OrphanedObjectRecoveryService.OrphanRecoveryReport report =
                        orphanedObjectRecoveryService.inspectAndReconcileOrphans();
                if (!report.reconciledSessionIds().isEmpty()) {
                    log.info("Startup orphan reconciler recovered {} session(s).",
                            report.reconciledSessionIds().size());
                }
                if (!report.unmatchedObjects().isEmpty()) {
                    log.warn("Detected {} unmatched FileSphere-managed S3 object(s) without active DB session; preserved safely.",
                            report.unmatchedObjects().size());
                }
            }
        } catch (RuntimeException ex) {
            log.warn("Startup finalization recovery skipped/deferred cleanly: {}", ex.getMessage());
        }
    }

    @Scheduled(
            initialDelayString = "${aws.s3.multipart-recovery-initial-delay-ms:15000}",
            fixedDelayString = "${aws.s3.multipart-recovery-interval-ms:30000}"
    )
    public void recoverInterruptedFinalizations() {
        try {
            int recovered = multipartUploadService.recoverInterruptedFinalizations();
            if (recovered > 0) {
                log.info("Recovered {} interrupted multipart upload finalization(s).", recovered);
            }
        } catch (RuntimeException ex) {
            log.warn("Scheduled finalization recovery encountered an error: {}", ex.getMessage());
        }
    }
}
