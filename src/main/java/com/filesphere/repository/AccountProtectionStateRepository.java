package com.filesphere.repository;

import com.filesphere.entity.AccountProtectionState;
import com.filesphere.entity.ProtectionStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AccountProtectionStateRepository extends JpaRepository<AccountProtectionState, Long> {

    Optional<AccountProtectionState> findFirstByActiveSlotKey(String activeSlotKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from AccountProtectionState s where s.activeSlotKey = :activeSlotKey")
    Optional<AccountProtectionState> findFirstByActiveSlotKeyForUpdate(@Param("activeSlotKey") String activeSlotKey);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update AccountProtectionState s
            set s.blockedOperationsCount = s.blockedOperationsCount + 1,
                s.lastStateUpdatedAt = :now,
                s.updatedAt = :now
            where s.activeSlotKey = :slotKey
              and s.status = com.filesphere.entity.ProtectionStatus.ACTIVE
            """)
    int incrementBlockedOperationsCount(@Param("slotKey") String slotKey, @Param("now") Instant now);

    Optional<AccountProtectionState> findTopByUserIdOrderByActivatedAtDescIdDesc(Long userId);

    Optional<AccountProtectionState> findTopByUserIdAndStatusOrderByReleasedAtDescIdDesc(
            Long userId, ProtectionStatus status);

    boolean existsByUserIdAndStatus(Long userId, ProtectionStatus status);

    List<AccountProtectionState> findByUserIdOrderByActivatedAtDescIdDesc(Long userId);
}
