package com.tomato.dispatch.repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.tomato.dispatch.domain.OfferStatus;
import com.tomato.dispatch.domain.Order;
import com.tomato.dispatch.domain.OrderStatus;

import jakarta.persistence.LockModeType;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    Optional<Order> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);

    Optional<Order> findTopByCustomerIdOrderByCreatedAtDesc(UUID customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") UUID id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Order o
               set o.riderId = :riderId, o.updatedAt = :now
             where o.id = :orderId
               and o.status = :ready
               and o.riderId is null
            """)
    int assignRider(@Param("orderId") UUID orderId,
                    @Param("riderId") UUID riderId,
                    @Param("ready") OrderStatus ready,
                    @Param("now") Instant now);

    @Query("""
            select o.id from Order o
             where o.status = :ready
               and o.riderId is null
               and o.readyAt is not null
               and o.readyAt <= :readyBefore
               and not exists (
                   select 1 from Offer f
                    where f.orderId = o.id
                      and f.status = :pending
               )
             order by o.readyAt asc
            """)
    List<UUID> findReadyOrderIdsAwaitingDispatch(@Param("ready") OrderStatus ready,
                                                 @Param("pending") OfferStatus pending,
                                                 @Param("readyBefore") Instant readyBefore);

    @Query("""
            select count(o) from Order o
             where o.status = :ready
               and o.riderId is null
            """)
    long countReadyUnassigned(@Param("ready") OrderStatus ready);

    @Query("""
            select o from Order o
             where o.riderId in :riderIds
               and o.status in :statuses
            """)
    List<Order> findActiveAssignedByRiderIds(@Param("riderIds") Collection<UUID> riderIds,
                                             @Param("statuses") Collection<OrderStatus> statuses);
}
