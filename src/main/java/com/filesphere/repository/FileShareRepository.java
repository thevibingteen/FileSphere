package com.filesphere.repository;

import com.filesphere.entity.FileShare;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface FileShareRepository extends JpaRepository<FileShare, Long> {

    // "Shared with me" page: active shares where I am the recipient
    List<FileShare> findBySharedWithIdAndRevokedFalse(Long sharedWithId);

    // All shares the owner created for one specific file (to list/manage them)
    List<FileShare> findByFileId(Long fileId);

    List<FileShare> findByFileIdAndRevokedFalse(Long fileId);

    // Look up a public share link by its token (used when someone opens
    // a shared link URL)
    Optional<FileShare> findByShareTokenAndRevokedFalse(String shareToken);

    long countBySharedByIdAndRevokedFalse(Long sharedById);
}
