package com.tomato.dispatch.riders.dto;

import java.time.Instant;
import java.util.UUID;

public record RiderStatusResponse(
        UUID id,
        int capacity,
        int activeOrders,
        boolean online,
        Double lat,
        Double lng,
        Instant lastSeenAt) {
}
