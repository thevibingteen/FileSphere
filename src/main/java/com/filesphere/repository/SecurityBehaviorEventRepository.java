package com.filesphere.repository;

import com.filesphere.entity.SecurityBehaviorEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface SecurityBehaviorEventRepository extends JpaRepository<SecurityBehaviorEvent, Long> {

    boolean existsByEventKey(String eventKey);

    @Query("select coalesce(max(e.id), 0L) from SecurityBehaviorEvent e where e.actorUserId = :actorUserId")
    long findMaxIdByActorUserId(@Param("actorUserId") Long actorUserId);

    /**
     * Indexed user-scoped rolling-window aggregation grouped by event category.
     * Bounds strictly by {@code actorUserId}, rolling window {@code occurredAt},
     * and optional post-resolution watermark {@code minEventId}.
     */
    @Query("""
            select e.category,
                   count(distinct e.resourceId),
                   count(e),
                   coalesce(sum(e.sizeBytes), 0L)
            from SecurityBehaviorEvent e
            where e.actorUserId = :actorUserId
              and e.occurredAt >= :windowStart
              and e.occurredAt <= :windowEnd
              and e.id > :minEventId
            group by e.category
            """)
    List<Object[]> summarizeWindowByActorAfterWatermark(
            @Param("actorUserId") Long actorUserId,
            @Param("windowStart") Instant windowStart,
            @Param("windowEnd") Instant windowEnd,
            @Param("minEventId") long minEventId);
}
