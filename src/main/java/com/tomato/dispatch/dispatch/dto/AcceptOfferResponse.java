package com.tomato.dispatch.dispatch.dto;

import java.time.Instant;
import java.util.UUID;

public record AcceptOfferResponse(
        UUID offerId,
        UUID orderId,
        UUID riderId,
        String status,
        Instant acceptedAt) {
}
