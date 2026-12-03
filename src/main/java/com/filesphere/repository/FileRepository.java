package com.filesphere.repository;

import com.filesphere.entity.File;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface FileRepository extends JpaRepository<File, Long> {

    // Same security pattern as FolderRepository: never trust a bare file
    // ID from the client -- always confirm it also belongs to this owner.
    Optional<File> findByIdAndOwnerId(Long id, Long ownerId);

    Optional<File> findByS3Key(String s3Key);

    boolean existsByS3Key(String s3Key);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from File f where f.id = :id")
    Optional<File> findByIdForUpdate(@Param("id") Long id);

    // Files sitting at the root of "My Drive" (no folder)
    List<File> findByOwnerIdAndFolderIsNullAndDeletedFalse(Long ownerId);

    // Files inside a specific folder
    List<File> findByOwnerIdAndFolderIdAndDeletedFalse(Long ownerId, Long folderId);

    // All non-deleted files for a user (used for search/dashboard)
    List<File> findByOwnerIdAndDeletedFalse(Long ownerId);

    // Trash: soft-deleted files for a user
    List<File> findByOwnerIdAndDeletedTrue(Long ownerId);

    // Duplicate detection: does this user already have a file with this
    // exact SHA-256 checksum? (See Phase 11 for how this is used.)
    Optional<File> findFirstByOwnerIdAndChecksumAndDeletedFalse(Long ownerId, String checksum);

    // Basic search by filename (case-insensitive, partial match)
    List<File> findByOwnerIdAndDeletedFalseAndOriginalNameContainingIgnoreCase(
            Long ownerId, String namePart);

    long countByOwnerIdAndDeletedFalse(Long ownerId);

    long countByOwnerIdAndDeletedTrue(Long ownerId);

    // System-wide numbers, used only by the admin statistics endpoint.
    long countByDeletedFalse();

    long countByDeletedTrue();

    @Query("select coalesce(sum(f.size), 0L) from File f where f.deleted = false")
    long sumActiveSize();

    @Query("select coalesce(sum(f.size), 0L) from File f where f.owner.id = :ownerId and f.deleted = false")
    long sumActiveSizeByOwner(@Param("ownerId") Long ownerId);

    List<File> findTop5ByOwnerIdAndDeletedFalseOrderByCreatedAtDesc(Long ownerId);

    @Query("select coalesce(sum(fv.size), 0L) from FileVersion fv where fv.id in (" +
           "select min(fv2.id) from FileVersion fv2 where fv2.file.owner.id = :ownerId group by fv2.s3Key)")
    long sumDistinctVersionBytesByOwner(@Param("ownerId") Long ownerId);

    @Query("select coalesce(sum(f.size), 0L) from File f where f.owner.id = :ownerId " +
           "and not exists (select 1 from FileVersion fv where fv.file = f and fv.s3Key = f.s3Key)")
    long sumUnversionedFileBytesByOwner(@Param("ownerId") Long ownerId);

    default long sumRetainedBytesByOwner(Long ownerId) {
        return sumDistinctVersionBytesByOwner(ownerId) + sumUnversionedFileBytesByOwner(ownerId);
    }
}
