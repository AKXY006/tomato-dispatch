package com.tomato.dispatch.riders.dto;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Exact contract item returned by {@code GET /api/riders/{id}/offers}:
 * {@code {"offer_id": "...", "order_id": "..."}}.
 */
public record RiderOfferItem(
        @JsonProperty("offer_id") UUID offerId,
        @JsonProperty("order_id") UUID orderId) {
}
