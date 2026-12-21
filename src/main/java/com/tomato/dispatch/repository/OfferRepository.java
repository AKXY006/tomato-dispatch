package com.tomato.dispatch.repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.tomato.dispatch.domain.Offer;
import com.tomato.dispatch.domain.OfferStatus;

public interface OfferRepository extends JpaRepository<Offer, UUID> {

    List<Offer> findByRiderIdAndStatusAndExpiresAtAfterOrderByCreatedAtAsc(
            UUID riderId, OfferStatus status, Instant now);

    boolean existsByOrderIdAndStatus(UUID orderId, OfferStatus status);
}
