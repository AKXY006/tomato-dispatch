package com.tomato.dispatch.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.tomato.dispatch.domain.Assignment;

public interface AssignmentRepository extends JpaRepository<Assignment, UUID> {

    Optional<Assignment> findByOrderIdAndActiveTrue(UUID orderId);

    boolean existsByOrderIdAndActiveTrue(UUID orderId);

    List<Assignment> findByRiderIdAndActiveTrue(UUID riderId);

    long countByActiveTrue();

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Assignment a
               set a.active = false, a.activeOrderId = null, a.releasedAt = :now
             where a.orderId = :orderId
               and a.active = true
            """)
    int deactivateByOrderId(@Param("orderId") UUID orderId, @Param("now") Instant now);
}
