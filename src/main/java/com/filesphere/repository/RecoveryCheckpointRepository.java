package com.filesphere.repository;

import com.filesphere.entity.CheckpointRecoveryStatus;
import com.filesphere.entity.IntegrityStatus;
import com.filesphere.entity.RecoveryCheckpoint;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface RecoveryCheckpointRepository extends JpaRepository<RecoveryCheckpoint, Long> {

    Optional<RecoveryCheckpoint> findByIdAndOwnerId(Long id, Long ownerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from RecoveryCheckpoint c where c.id = :id")
    Optional<RecoveryCheckpoint> findByIdForUpdate(@Param("id") Long id);

    Optional<RecoveryCheckpoint> findFirstByOwnerIdAndSourceFileIdAndS3KeyAndRecoveryStatusNotOrderByVersionNumberDescIdDesc(
            Long ownerId, Long sourceFileId, String s3Key, CheckpointRecoveryStatus excludedStatus);

    List<RecoveryCheckpoint> findByOwnerIdAndS3KeyAndRecoveryStatusNot(
            Long ownerId, String s3Key, CheckpointRecoveryStatus excludedStatus);

    List<RecoveryCheckpoint> findByOwnerIdAndSourceFileIdAndRecoveryStatusNotOrderByVersionNumberDescIdDesc(
            Long ownerId, Long sourceFileId, CheckpointRecoveryStatus excludedStatus);

    Page<RecoveryCheckpoint> findByOwnerIdOrderByCreatedAtDescIdDesc(Long ownerId, Pageable pageable);

    Page<RecoveryCheckpoint> findByOwnerIdAndIntegrityStatusOrderByCreatedAtDescIdDesc(
            Long ownerId, IntegrityStatus integrityStatus, Pageable pageable);

    Page<RecoveryCheckpoint> findByOwnerIdAndRecoveryStatusOrderByCreatedAtDescIdDesc(
            Long ownerId, CheckpointRecoveryStatus recoveryStatus, Pageable pageable);

    Page<RecoveryCheckpoint> findByOwnerIdAndIntegrityStatusAndRecoveryStatusOrderByCreatedAtDescIdDesc(
            Long ownerId, IntegrityStatus integrityStatus, CheckpointRecoveryStatus recoveryStatus, Pageable pageable);

    long countByOwnerIdAndRecoveryStatusNot(Long ownerId, CheckpointRecoveryStatus excludedStatus);

    long countByOwnerIdAndIntegrityStatusAndRecoveryStatusNot(
            Long ownerId, IntegrityStatus integrityStatus, CheckpointRecoveryStatus excludedStatus);

    long countByOwnerIdAndRecoveryStatus(Long ownerId, CheckpointRecoveryStatus recoveryStatus);

    long countByOwnerIdAndSourceFileDeletedTrueAndRecoveryStatusNot(
            Long ownerId, CheckpointRecoveryStatus excludedStatus);

    @Query("""
            select distinct c.s3Key from RecoveryCheckpoint c
            where c.s3Key in :s3Keys
              and c.recoveryStatus <> :expiredStatus
              and (c.expiresAt is null or c.expiresAt > :now)
            """)
    List<String> findRetainedS3Keys(@Param("s3Keys") Collection<String> s3Keys,
                                    @Param("expiredStatus") CheckpointRecoveryStatus expiredStatus,
                                    @Param("now") Instant now);

    @Query("""
            select case when count(c) > 0 then true else false end
            from RecoveryCheckpoint c
            where c.s3Key = :s3Key
              and (:excludeId is null or c.id <> :excludeId)
              and c.recoveryStatus <> :expiredStatus
              and (c.expiresAt is null or c.expiresAt > :now)
            """)
    boolean existsRetainedByS3KeyExcluding(@Param("s3Key") String s3Key,
                                           @Param("excludeId") Long excludeId,
                                           @Param("expiredStatus") CheckpointRecoveryStatus expiredStatus,
                                           @Param("now") Instant now);

    @Modifying
    @Query("""
            update RecoveryCheckpoint c
            set c.sourceFileDeleted = :deleted,
                c.sourceFileDeletedAt = :deletedAt,
                c.updatedAt = :updatedAt
            where c.ownerId = :ownerId
              and c.sourceFileId = :fileId
              and c.recoveryStatus <> :expiredStatus
            """)
    int updateSourceFileDeletedState(@Param("ownerId") Long ownerId,
                                     @Param("fileId") Long fileId,
                                     @Param("deleted") boolean deleted,
                                     @Param("deletedAt") Instant deletedAt,
                                     @Param("updatedAt") Instant updatedAt,
                                     @Param("expiredStatus") CheckpointRecoveryStatus expiredStatus);
}
