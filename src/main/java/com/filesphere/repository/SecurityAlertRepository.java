package com.filesphere.repository;

import com.filesphere.entity.AlertStatus;
import com.filesphere.entity.SecurityAlert;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface SecurityAlertRepository extends JpaRepository<SecurityAlert, Long> {

    Page<SecurityAlert> findByUserIdOrderByLastDetectedAtDescIdDesc(Long userId, Pageable pageable);

    Page<SecurityAlert> findByUserIdAndStatusOrderByLastDetectedAtDescIdDesc(
            Long userId, AlertStatus status, Pageable pageable);

    Optional<SecurityAlert> findByIdAndUserId(Long id, Long userId);

    Optional<SecurityAlert> findFirstByActiveDeduplicationKey(String activeDeduplicationKey);

    Optional<SecurityAlert> findTopByUserIdAndStatusOrderByResolvedAtDescIdDesc(Long userId, AlertStatus status);

    long countByUserIdAndStatus(Long userId, AlertStatus status);

    @Query("select coalesce(max(a.riskScore), 0) from SecurityAlert a where a.user.id = :userId and a.status = :status")
    int findMaxRiskScoreByUserIdAndStatus(@Param("userId") Long userId, @Param("status") AlertStatus status);
}
