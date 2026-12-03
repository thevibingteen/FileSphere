package com.filesphere.repository;

import com.filesphere.entity.MultipartUploadSession;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface MultipartUploadSessionRepository extends JpaRepository<MultipartUploadSession, Long> {

    Optional<MultipartUploadSession> findBySessionIdAndOwnerId(String sessionId, Long ownerId);

    Optional<MultipartUploadSession> findByS3Key(String s3Key);

    @Query("select s from MultipartUploadSession s where s.owner.id = :ownerId and s.clientUploadId = :clientUploadId " +
           "and ((s.status in (com.filesphere.entity.MultipartUploadStatus.INITIATED, " +
           "com.filesphere.entity.MultipartUploadStatus.IN_PROGRESS, " +
           "com.filesphere.entity.MultipartUploadStatus.PAUSED) and s.expiresAt > :now) " +
           "or s.status in (com.filesphere.entity.MultipartUploadStatus.COMPLETING, " +
           "com.filesphere.entity.MultipartUploadStatus.FAILED_RETRYABLE)) " +
           "order by s.createdAt desc")
    List<MultipartUploadSession> findActiveByOwnerAndClientUploadId(@Param("ownerId") Long ownerId,
                                                                    @Param("clientUploadId") String clientUploadId,
                                                                    @Param("now") LocalDateTime now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from MultipartUploadSession s where s.id = :id")
    Optional<MultipartUploadSession> findByIdForUpdate(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from MultipartUploadSession s where s.sessionId = :sessionId and s.owner.id = :ownerId")
    Optional<MultipartUploadSession> findBySessionIdAndOwnerIdForUpdate(@Param("sessionId") String sessionId,
                                                                        @Param("ownerId") Long ownerId);

    @Query("select coalesce(sum(s.declaredSize), 0L) from MultipartUploadSession s " +
           "where s.quotaOwner.id = :ownerId and s.reservedBytesActive = true " +
           "and ((s.status in (com.filesphere.entity.MultipartUploadStatus.INITIATED, " +
           "com.filesphere.entity.MultipartUploadStatus.IN_PROGRESS, " +
           "com.filesphere.entity.MultipartUploadStatus.PAUSED) and s.expiresAt > :now) " +
           "or s.status in (com.filesphere.entity.MultipartUploadStatus.COMPLETING, " +
           "com.filesphere.entity.MultipartUploadStatus.FAILED_RETRYABLE))")
    long sumActiveReservedBytesByOwner(@Param("ownerId") Long ownerId, @Param("now") LocalDateTime now);

    @Query("select s from MultipartUploadSession s where s.owner.id = :ownerId and s.reservedBytesActive = true " +
           "and ((s.status in (com.filesphere.entity.MultipartUploadStatus.INITIATED, " +
           "com.filesphere.entity.MultipartUploadStatus.IN_PROGRESS, " +
           "com.filesphere.entity.MultipartUploadStatus.PAUSED) and s.expiresAt > :now) " +
           "or s.status in (com.filesphere.entity.MultipartUploadStatus.COMPLETING, " +
           "com.filesphere.entity.MultipartUploadStatus.FAILED_RETRYABLE)) " +
           "order by coalesce(s.lastActivityAt, s.createdAt) desc")
    List<MultipartUploadSession> findActiveSessionsByOwner(@Param("ownerId") Long ownerId,
                                                           @Param("now") LocalDateTime now);

    @Query("select s from MultipartUploadSession s where s.quotaOwner.id = :ownerId " +
           "and s.reservedBytesActive = true " +
           "and s.status in (com.filesphere.entity.MultipartUploadStatus.INITIATED, " +
           "com.filesphere.entity.MultipartUploadStatus.IN_PROGRESS, " +
           "com.filesphere.entity.MultipartUploadStatus.PAUSED) " +
           "and s.expiresAt <= :now")
    List<MultipartUploadSession> findExpiredActiveSessionsForOwner(@Param("ownerId") Long ownerId,
                                                                   @Param("now") LocalDateTime now);

    @Query("select s from MultipartUploadSession s where s.reservedBytesActive = true " +
           "and s.status in (com.filesphere.entity.MultipartUploadStatus.INITIATED, " +
           "com.filesphere.entity.MultipartUploadStatus.IN_PROGRESS, " +
           "com.filesphere.entity.MultipartUploadStatus.PAUSED) " +
           "and s.expiresAt <= :now")
    List<MultipartUploadSession> findExpiredActiveSessions(@Param("now") LocalDateTime now);

    @Query("select s from MultipartUploadSession s " +
           "where s.status = com.filesphere.entity.MultipartUploadStatus.FAILED_RETRYABLE " +
           "or (s.status = com.filesphere.entity.MultipartUploadStatus.COMPLETING " +
           "and (s.finalizationStartedAt is null or s.finalizationStartedAt <= :staleCutoff)) " +
           "order by coalesce(s.finalizationStartedAt, s.lastActivityAt, s.createdAt) asc")
    List<MultipartUploadSession> findSessionsNeedingFinalizationRecovery(@Param("staleCutoff") LocalDateTime staleCutoff);

    List<MultipartUploadSession> findByTargetFileId(Long targetFileId);
}
