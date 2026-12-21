package com.tomato.dispatch.riders.dto;

import java.time.Instant;
import java.util.UUID;

public record NearbyRiderResponse(
        UUID riderId,
        double lat,
        double lng,
        double distanceKm,
        Instant lastSeenAt,
        int capacity,
        int activeOrders,
        boolean available) {
}
