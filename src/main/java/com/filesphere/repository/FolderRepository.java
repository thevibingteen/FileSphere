package com.filesphere.repository;

import com.filesphere.entity.Folder;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface FolderRepository extends JpaRepository<Folder, Long> {

    // Root-level folders for a user (parentFolder is null)
    List<Folder> findByOwnerIdAndParentFolderIsNullAndDeletedFalse(Long ownerId);

    // Sub-folders inside a specific parent folder
    List<Folder> findByOwnerIdAndParentFolderIdAndDeletedFalse(Long ownerId, Long parentFolderId);

    // IMPORTANT for security: always filter by ownerId as well as id,
    // so a user can never fetch a folder that belongs to someone else
    // just by guessing/incrementing an ID in a URL like /api/folders/17.
    Optional<Folder> findByIdAndOwnerId(Long id, Long ownerId);

    Optional<Folder> findByIdAndOwnerIdAndDeletedFalse(Long id, Long ownerId);

    // Used by the dashboard.
    long countByOwnerIdAndDeletedFalse(Long ownerId);

    // Used by the admin statistics endpoint.
    long countByDeletedFalse();

    // Every folder a user owns (used by the "Move to..." dialog).
    List<Folder> findByOwnerIdAndDeletedFalse(Long ownerId);
}
