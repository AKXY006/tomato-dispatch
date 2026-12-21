package com.tomato.dispatch.repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.tomato.dispatch.domain.Offer;
import com.tomato.dispatch.domain.OfferStatus;

public interface OfferRepository extends JpaRepository<Offer, UUID> {

    List<Offer> findByRiderIdAndStatusAndExpiresAtAfterOrderByCreatedAtAsc(
            UUID riderId, OfferStatus status, Instant now);

    boolean existsByOrderIdAndStatus(UUID orderId, OfferStatus status);

    @Query("select distinct o.riderId from Offer o where o.orderId = :orderId")
    List<UUID> findOfferedRiderIdsByOrderId(@Param("orderId") UUID orderId);

    List<Offer> findByStatusAndExpiresAtLessThanEqual(OfferStatus status, Instant now);

    @Query("""
            select o.riderId, count(o) from Offer o
             where o.riderId in :riderIds
               and o.status = :pending
               and o.expiresAt > :now
             group by o.riderId
            """)
    List<Object[]> countActivePendingByRiderIds(@Param("riderIds") Collection<UUID> riderIds,
                                                @Param("pending") OfferStatus pending,
                                                @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Offer o
               set o.status = :accepted, o.pendingOrderId = null, o.respondedAt = :now
             where o.id = :offerId
               and o.riderId = :riderId
               and o.status = :pending
               and o.expiresAt > :now
            """)
    int claimOffer(@Param("offerId") UUID offerId,
                   @Param("riderId") UUID riderId,
                   @Param("pending") OfferStatus pending,
                   @Param("accepted") OfferStatus accepted,
                   @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Offer o
               set o.status = :expired, o.pendingOrderId = null, o.respondedAt = :now
             where o.id = :offerId
               and o.status = :pending
               and o.expiresAt <= :now
            """)
    int expireOffer(@Param("offerId") UUID offerId,
                    @Param("pending") OfferStatus pending,
                    @Param("expired") OfferStatus expired,
                    @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Offer o
               set o.status = :cancelled, o.pendingOrderId = null, o.respondedAt = :now
             where o.orderId = :orderId
               and o.status = :pending
               and o.id <> :exceptOfferId
            """)
    int cancelOtherPendingOffers(@Param("orderId") UUID orderId,
                                 @Param("exceptOfferId") UUID exceptOfferId,
                                 @Param("pending") OfferStatus pending,
                                 @Param("cancelled") OfferStatus cancelled,
                                 @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Offer o
               set o.status = :cancelled, o.pendingOrderId = null, o.respondedAt = :now
             where o.orderId = :orderId
               and o.status = :pending
            """)
    int cancelPendingOffersForOrder(@Param("orderId") UUID orderId,
                                    @Param("pending") OfferStatus pending,
                                    @Param("cancelled") OfferStatus cancelled,
                                    @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Offer o
               set o.status = :cancelled, o.pendingOrderId = null, o.respondedAt = :now
             where o.id = :offerId
               and o.riderId = :riderId
               and o.status = :pending
            """)
    int cancelPendingOffer(@Param("offerId") UUID offerId,
                           @Param("riderId") UUID riderId,
                           @Param("pending") OfferStatus pending,
                           @Param("cancelled") OfferStatus cancelled,
                           @Param("now") Instant now);
}
