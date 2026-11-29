package com.filesphere.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically aborts expired incomplete multipart uploads in storage and
 * releases their reserved quota bytes in the database.
 */
@Component
public class MultipartCleanupScheduler {

    private static final Logger log = LoggerFactory.getLogger(MultipartCleanupScheduler.class);

    private final MultipartUploadService multipartUploadService;

    public MultipartCleanupScheduler(MultipartUploadService multipartUploadService) {
        this.multipartUploadService = multipartUploadService;
    }

    @Scheduled(fixedDelayString = "${aws.s3.multipart-cleanup-interval-ms:900000}")
    public void cleanupAbandonedUploads() {
        int cleaned = multipartUploadService.cleanupExpiredSessions();
        if (cleaned > 0) {
            log.info("Cleaned up {} expired multipart upload session(s).", cleaned);
        }
    }
}
