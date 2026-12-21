package com.tomato.dispatch.riders;

import java.time.Instant;
import java.util.UUID;

public record NearbyRider(UUID riderId, double lat, double lng, double distanceKm, Instant lastSeenAt) {
}
