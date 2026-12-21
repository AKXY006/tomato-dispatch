package com.tomato.dispatch.riders.dto;

import java.time.Instant;
import java.util.UUID;

public record RiderLocationResponse(
        UUID riderId,
        double lat,
        double lng,
        boolean online,
        Instant lastSeenAt) {
}
