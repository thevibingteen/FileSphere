package com.filesphere.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Tracks individual uploaded parts for an active multipart upload session.
 */
@Entity
@Table(name = "multipart_upload_parts",
        uniqueConstraints = @UniqueConstraint(name = "uk_mp_session_part", columnNames = {"session_pk", "part_number"}),
        indexes = {
                @Index(name = "idx_mp_part_session", columnList = "session_pk")
        })
public class MultipartUploadPart {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "session_pk", nullable = false)
    private MultipartUploadSession session;

    @Column(name = "part_number", nullable = false)
    private int partNumber;

    @Column(name = "e_tag", nullable = false, length = 128)
    private String eTag;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public MultipartUploadSession getSession() {
        return session;
    }

    public void setSession(MultipartUploadSession session) {
        this.session = session;
    }

    public int getPartNumber() {
        return partNumber;
    }

    public void setPartNumber(int partNumber) {
        this.partNumber = partNumber;
    }

    public String getETag() {
        return eTag;
    }

    public void setETag(String eTag) {
        this.eTag = eTag;
    }

    public Long getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(Long sizeBytes) {
        this.sizeBytes = sizeBytes;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
