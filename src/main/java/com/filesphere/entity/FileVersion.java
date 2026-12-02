package com.filesphere.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Maps to the "file_versions" table.
 * Every time a file's content is replaced (re-uploaded with the same
 * name/slot), we insert a NEW row here representing the previous
 * version, instead of overwriting anything. Combined with S3 Versioning
 * (Phase 10), this lets a user open "Version History" and restore an
 * older copy.
 */
@Entity
@Table(name = "file_versions",
        uniqueConstraints = @UniqueConstraint(name = "uk_file_version_number", columnNames = {"file_id", "version_number"}),
        indexes = {
                @Index(name = "idx_version_file", columnList = "file_id")
        })
public class FileVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "file_id", nullable = false)
    private File file;

    @Column(name = "version_number", nullable = false)
    private int versionNumber;

    @Column(name = "s3_key", nullable = false, length = 512)
    private String s3Key;

    // AWS S3's own internal version identifier for this object version.
    // We store it so we can ask S3 directly for "give me exactly this
    // version" instead of guessing.
    @Column(name = "s3_version_id", length = 255)
    private String s3VersionId;

    @Column(nullable = false)
    private Long size;

    @Column(name = "content_type", length = 150)
    private String contentType;

    @Column(nullable = false, length = 64)
    private String checksum;

    @Column(name = "checksum_algorithm", length = 24)
    private String checksumAlgorithm = "SHA-256";

    @Enumerated(EnumType.STRING)
    @Column(name = "integrity_status", length = 24)
    private IntegrityStatus integrityStatus = IntegrityStatus.UNVERIFIED;

    @Column(name = "last_verified_at")
    private java.time.Instant lastVerifiedAt;

    @Column(name = "integrity_message", length = 500)
    private String integrityMessage;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    public FileVersion() {
    }

    // ----- Getters and setters -----

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public File getFile() {
        return file;
    }

    public void setFile(File file) {
        this.file = file;
    }

    public int getVersionNumber() {
        return versionNumber;
    }

    public void setVersionNumber(int versionNumber) {
        this.versionNumber = versionNumber;
    }

    public String getS3Key() {
        return s3Key;
    }

    public void setS3Key(String s3Key) {
        this.s3Key = s3Key;
    }

    public String getS3VersionId() {
        return s3VersionId;
    }

    public void setS3VersionId(String s3VersionId) {
        this.s3VersionId = s3VersionId;
    }

    public Long getSize() {
        return size;
    }

    public void setSize(Long size) {
        this.size = size;
    }

    public String getContentType() {
        return contentType;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    public String getChecksum() {
        return checksum;
    }

    public void setChecksum(String checksum) {
        this.checksum = checksum;
    }

    public String getChecksumAlgorithm() {
        return (checksumAlgorithm != null && !checksumAlgorithm.isBlank()) ? checksumAlgorithm : "SHA-256";
    }

    public void setChecksumAlgorithm(String checksumAlgorithm) {
        this.checksumAlgorithm = checksumAlgorithm;
    }

    public IntegrityStatus getIntegrityStatus() {
        return integrityStatus != null ? integrityStatus : IntegrityStatus.UNVERIFIED;
    }

    public void setIntegrityStatus(IntegrityStatus integrityStatus) {
        this.integrityStatus = integrityStatus;
    }

    public java.time.Instant getLastVerifiedAt() {
        return lastVerifiedAt;
    }

    public void setLastVerifiedAt(java.time.Instant lastVerifiedAt) {
        this.lastVerifiedAt = lastVerifiedAt;
    }

    public String getIntegrityMessage() {
        return integrityMessage;
    }

    public void setIntegrityMessage(String integrityMessage) {
        this.integrityMessage = integrityMessage;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
