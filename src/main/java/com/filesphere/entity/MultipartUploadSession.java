package com.filesphere.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Maps to "multipart_upload_sessions". Tracks direct browser-to-S3 or local chunked
 * upload sessions, enforcing ownership and quota reservations until completion, abort,
 * failure, or expiration.
 */
@Entity
@Table(name = "multipart_upload_sessions", indexes = {
        @Index(name = "idx_mp_session_id", columnList = "session_id", unique = true),
        @Index(name = "idx_mp_owner_status", columnList = "owner_id, status"),
        @Index(name = "idx_mp_quota_status", columnList = "quota_owner_id, status"),
        @Index(name = "idx_mp_expires_at", columnList = "expires_at"),
        @Index(name = "idx_mp_s3_key", columnList = "s3_key", unique = true)
})
public class MultipartUploadSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false, unique = true, length = 64)
    private String sessionId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "owner_id", nullable = false)
    private User owner;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "quota_owner_id", nullable = false)
    private User quotaOwner;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "target_file_id")
    private File targetFile;

    @Column(name = "folder_id")
    private Long folderId;

    @Column(name = "s3_key", nullable = false, unique = true, length = 512)
    private String s3Key;

    @Column(name = "s3_upload_id", nullable = false, length = 255)
    private String s3UploadId;

    @Column(name = "original_name", nullable = false, length = 255)
    private String originalName;

    @Column(name = "content_type", length = 150)
    private String contentType;

    @Column(name = "declared_size", nullable = false)
    private Long declaredSize;

    @Column(name = "expected_checksum", length = 64)
    private String expectedChecksum;

    @Column(name = "part_size_bytes", nullable = false)
    private Long partSizeBytes;

    @Column(name = "total_parts", nullable = false)
    private Integer totalParts;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private MultipartUploadStatus status = MultipartUploadStatus.INITIATED;

    @Column(name = "reserved_bytes_active", nullable = false)
    private boolean reservedBytesActive = true;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "file_last_modified")
    private Long fileLastModified;

    @Column(name = "last_activity_at")
    private LocalDateTime lastActivityAt;

    @Column(name = "completed_file_id")
    private Long completedFileId;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public User getOwner() {
        return owner;
    }

    public void setOwner(User owner) {
        this.owner = owner;
    }

    public User getQuotaOwner() {
        return quotaOwner;
    }

    public void setQuotaOwner(User quotaOwner) {
        this.quotaOwner = quotaOwner;
    }

    public File getTargetFile() {
        return targetFile;
    }

    public void setTargetFile(File targetFile) {
        this.targetFile = targetFile;
    }

    public Long getFolderId() {
        return folderId;
    }

    public void setFolderId(Long folderId) {
        this.folderId = folderId;
    }

    public String getS3Key() {
        return s3Key;
    }

    public void setS3Key(String s3Key) {
        this.s3Key = s3Key;
    }

    public String getS3UploadId() {
        return s3UploadId;
    }

    public void setS3UploadId(String s3UploadId) {
        this.s3UploadId = s3UploadId;
    }

    public String getOriginalName() {
        return originalName;
    }

    public void setOriginalName(String originalName) {
        this.originalName = originalName;
    }

    public String getContentType() {
        return contentType;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    public Long getDeclaredSize() {
        return declaredSize;
    }

    public void setDeclaredSize(Long declaredSize) {
        this.declaredSize = declaredSize;
    }

    public String getExpectedChecksum() {
        return expectedChecksum;
    }

    public void setExpectedChecksum(String expectedChecksum) {
        this.expectedChecksum = expectedChecksum;
    }

    public Long getPartSizeBytes() {
        return partSizeBytes;
    }

    public void setPartSizeBytes(Long partSizeBytes) {
        this.partSizeBytes = partSizeBytes;
    }

    public Integer getTotalParts() {
        return totalParts;
    }

    public void setTotalParts(Integer totalParts) {
        this.totalParts = totalParts;
    }

    public MultipartUploadStatus getStatus() {
        return status;
    }

    public void setStatus(MultipartUploadStatus status) {
        this.status = status;
    }

    public boolean isReservedBytesActive() {
        return reservedBytesActive;
    }

    public void setReservedBytesActive(boolean reservedBytesActive) {
        this.reservedBytesActive = reservedBytesActive;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(LocalDateTime expiresAt) {
        this.expiresAt = expiresAt;
    }

    public LocalDateTime getCompletedAt() {
        return completedAt;
    }

    public void setCompletedAt(LocalDateTime completedAt) {
        this.completedAt = completedAt;
    }

    public Long getFileLastModified() {
        return fileLastModified;
    }

    public void setFileLastModified(Long fileLastModified) {
        this.fileLastModified = fileLastModified;
    }

    public LocalDateTime getLastActivityAt() {
        return lastActivityAt;
    }

    public void setLastActivityAt(LocalDateTime lastActivityAt) {
        this.lastActivityAt = lastActivityAt;
    }

    public Long getCompletedFileId() {
        return completedFileId;
    }

    public void setCompletedFileId(Long completedFileId) {
        this.completedFileId = completedFileId;
    }
}
