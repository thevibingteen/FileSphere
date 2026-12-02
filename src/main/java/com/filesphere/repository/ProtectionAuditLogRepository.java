package com.filesphere.repository;

import com.filesphere.entity.ProtectionAuditEventType;
import com.filesphere.entity.ProtectionAuditLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProtectionAuditLogRepository extends JpaRepository<ProtectionAuditLog, Long> {

    Page<ProtectionAuditLog> findByAccountIdOrderByOccurredAtDescIdDesc(Long accountId, Pageable pageable);

    Page<ProtectionAuditLog> findByAccountIdAndEventTypeOrderByOccurredAtDescIdDesc(
            Long accountId, ProtectionAuditEventType eventType, Pageable pageable);

    long countByAccountIdAndEventType(Long accountId, ProtectionAuditEventType eventType);
}
