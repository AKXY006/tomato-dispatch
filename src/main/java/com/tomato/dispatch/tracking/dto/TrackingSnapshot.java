package com.tomato.dispatch.tracking.dto;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.dispatch.domain.OrderStatus;

public record TrackingSnapshot(
        @JsonProperty("order_id") UUID orderId,
        OrderStatus status,
        @JsonProperty("rider_id") UUID riderId,
        @JsonProperty("rider_location") RiderCoordinates riderLocation,
        @JsonProperty("distance_km") Double distanceKm,
        @JsonProperty("eta_seconds") Long etaSeconds,
        Instant timestamp) {

    public record RiderCoordinates(
            double lat,
            double lng,
            @JsonProperty("last_seen_at") Instant lastSeenAt) {
    }
}
