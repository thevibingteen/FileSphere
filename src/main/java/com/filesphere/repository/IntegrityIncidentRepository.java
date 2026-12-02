package com.filesphere.repository;

import com.filesphere.entity.IntegrityIncident;
import com.filesphere.entity.IntegrityIncidentStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface IntegrityIncidentRepository extends JpaRepository<IntegrityIncident, Long> {

    Optional<IntegrityIncident> findByIdAndOwnerId(Long id, Long ownerId);

    Optional<IntegrityIncident> findFirstByDedupKey(String dedupKey);

    List<IntegrityIncident> findByOwnerIdAndS3KeyAndStatus(Long ownerId, String s3Key, IntegrityIncidentStatus status);

    Page<IntegrityIncident> findByOwnerIdOrderByLastDetectedAtDescIdDesc(Long ownerId, Pageable pageable);

    Page<IntegrityIncident> findByOwnerIdAndStatusOrderByLastDetectedAtDescIdDesc(
            Long ownerId, IntegrityIncidentStatus status, Pageable pageable);

    long countByOwnerIdAndStatus(Long ownerId, IntegrityIncidentStatus status);
}
