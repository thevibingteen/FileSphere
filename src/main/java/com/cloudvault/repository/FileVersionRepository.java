package com.cloudvault.repository;

import com.cloudvault.entity.FileVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface FileVersionRepository extends JpaRepository<FileVersion, Long> {

    // Newest version first -- used to render the "Version History" list
    List<FileVersion> findByFileIdOrderByVersionNumberDesc(Long fileId);
}
