package com.tomato.dispatch.riders;

import java.time.Instant;
import java.util.UUID;

public record RiderLocation(UUID riderId, double lat, double lng, Instant lastSeenAt) {
}
