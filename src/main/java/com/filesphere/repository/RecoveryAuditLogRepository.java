package com.filesphere.repository;

import com.filesphere.entity.RecoveryAuditLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RecoveryAuditLogRepository extends JpaRepository<RecoveryAuditLog, Long> {

    Page<RecoveryAuditLog> findByOwnerIdOrderByOccurredAtDescIdDesc(Long ownerId, Pageable pageable);
}
