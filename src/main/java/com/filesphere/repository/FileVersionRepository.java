package com.filesphere.repository;

import com.filesphere.entity.FileVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface FileVersionRepository extends JpaRepository<FileVersion, Long> {

    // Newest version first -- used to render the "Version History" list
    List<FileVersion> findByFileIdOrderByVersionNumberDesc(Long fileId);

    Optional<FileVersion> findByFileIdAndS3Key(Long fileId, String s3Key);

    List<FileVersion> findByS3Key(String s3Key);

    boolean existsByS3Key(String s3Key);
}
