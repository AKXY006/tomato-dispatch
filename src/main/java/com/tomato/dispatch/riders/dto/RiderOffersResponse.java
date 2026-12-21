package com.tomato.dispatch.riders.dto;

import java.util.List;

/**
 * Exact contract payload returned by {@code GET /api/riders/{id}/offers}:
 * {@code {"offers": [{"offer_id": "...", "order_id": "..."}]}}.
 */
public record RiderOffersResponse(List<RiderOfferItem> offers) {
}
