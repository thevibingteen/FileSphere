package com.cloudvault.repository;

import com.cloudvault.entity.ActivityLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ActivityLogRepository extends JpaRepository<ActivityLog, Long> {

    // Pageable lets us request "page 0, 20 items per page" instead of
    // loading a user's ENTIRE activity history into memory at once --
    // important once a user has thousands of log entries.
    Page<ActivityLog> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);
}
