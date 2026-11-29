package com.filesphere.repository;

import com.filesphere.entity.MultipartUploadPart;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface MultipartUploadPartRepository extends JpaRepository<MultipartUploadPart, Long> {

    List<MultipartUploadPart> findBySessionIdOrderByPartNumberAsc(Long sessionPk);

    Optional<MultipartUploadPart> findBySessionIdAndPartNumber(Long sessionPk, int partNumber);

    void deleteBySessionId(Long sessionPk);
}
