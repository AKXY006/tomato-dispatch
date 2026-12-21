package com.tomato.dispatch.repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.tomato.dispatch.domain.RiderProfile;

public interface RiderProfileRepository extends JpaRepository<RiderProfile, UUID> {

    Optional<RiderProfile> findByUserId(UUID userId);

    List<RiderProfile> findByUserIdIn(Collection<UUID> userIds);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update RiderProfile r
               set r.activeOrders = r.activeOrders + 1, r.updatedAt = :now
             where r.userId = :userId
               and r.activeOrders < r.capacity
            """)
    int reserveCapacity(@Param("userId") UUID userId, @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update RiderProfile r
               set r.activeOrders = case when r.activeOrders > 0 then r.activeOrders - 1 else 0 end,
                   r.updatedAt = :now
             where r.userId = :userId
            """)
    int releaseCapacity(@Param("userId") UUID userId, @Param("now") Instant now);
}
